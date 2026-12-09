// SPDX-License-Identifier: BSD-3-Clause
// A single wallet, operated by one Kotlin executor. No RPC server or background sync.
#include <jni.h>
#include "secure_jni.h"
#include "closing_owner.h"
#include <memory>
#include <openssl/sha.h>
#include "wallet/api/wallet2_api.h"
#include "wallet/mobile_ring_policy.h"
#include "net/mobile_tls.h"
#include "misc_log_ex.h"
#include <algorithm>
#include <atomic>
#include <limits>
#include <mutex>
#include <stdexcept>
#include <string>
#include <sstream>
#include "net/mobile_rpc_profile.h"
#include <vector>
#include <cctype>
#include <thread>
#include <chrono>
#include <sys/resource.h>
#include <sys/prctl.h>
#include <csignal>
#include <boost/locale/encoding.hpp>

namespace {
std::mutex operations, lifetime;
std::unique_ptr<Monero::Wallet> wallet;
std::atomic<uint64_t> session_epoch{0};
Monero::PendingTransaction* pending = nullptr;
uint64_t pending_epoch=0,pending_serial=0;
int active_network=-1;
std::string pending_description;
bool refreshed = false;
std::string scan_status = "0";
bool awaiting_journal = false;
uint64_t scan_serial=0; // Guarded by operations; never reused across wallets or endpoint changes.
#if OPACRA_MOBILE_TESTS
bool regtest = false;
bool failNextIdentityRead=false;
uint64_t releasedAtCommit=0;
#endif
std::atomic<bool> stopped{true};
std::string node;
std::string ring_path;
const char* storage_message="Ring storage is unavailable. Balance, history and receive addresses are read-only. Sending is disabled. Fix storage, then lock and unlock the wallet.";
#if OPACRA_MOBILE_TESTS
uint64_t prepare_calls=0,commit_calls=0;
std::atomic<uint64_t> pause_height{0},paused_height{0};
struct RefreshProbe final:Monero::WalletListener {
    void moneySpent(const std::string&,uint64_t) override {}
    void moneyReceived(const std::string&,uint64_t) override {}
    void unconfirmedMoneyReceived(const std::string&,uint64_t) override {}
    void updated() override {}
    void refreshed() override {}
    void newBlock(uint64_t height) override {
        if(OPACRA_ALLOW_REGTEST && regtest && pause_height && height>=pause_height) {
            paused_height=height;
            while(pause_height && !stopped)std::this_thread::sleep_for(std::chrono::milliseconds(10));
        }
    }
} refresh_probe;
#endif
std::string value(JNIEnv* e, jstring s) {
    return mobile::UtfChars(e,s).copy();
}
jstring str(JNIEnv* e,const std::string& s) { return e->NewStringUTF(s.c_str()); }
void wipe(std::string& s) { mobile::erase(s); }
struct AppError : std::runtime_error { using std::runtime_error::runtime_error; };
void fail(const char* s) { throw AppError(s); }
void need() { if(!wallet)fail("Wallet is locked."); }
void active() { need();if(stopped)fail("Wallet session ended. Unlock again deliberately."); }
void cancel_session() {
    std::lock_guard<std::mutex> guard(lifetime);
    ++session_epoch;stopped=true;
    if(wallet)wallet->shutdown(); // No operations lock, I/O wait or join here.
}
void require_storage(bool probe=true);
void dispose() { if(pending){wallet->disposeTransaction(pending);pending=nullptr;}wipe(pending_description);pending_description.clear(); }
std::string intent_digest(const std::string& text) {
    unsigned char digest[SHA256_DIGEST_LENGTH];SHA256(reinterpret_cast<const unsigned char*>(text.data()),text.size(),digest);
    const char* digits="0123456789abcdef";std::string result;result.reserve(64);
    for(auto c:digest){result+=digits[c>>4];result+=digits[c&15];}return result;
}
void require_pending() {
    need();require_storage();
    if(!pending || stopped || pending_epoch!=session_epoch){dispose();fail("No confirmed transaction is ready. Prepare it again deliberately.");}
}
void require_storage(bool probe) {
    if(!tools::mobile_ring::healthy(ring_path)){dispose();fail(storage_message);}
    try {tools::mobile_ring::check(ring_path,probe);}catch(...){dispose();fail(storage_message);}
}
void checked(bool ok,const std::string& message={}) {
    if(ok)return;
    // A wallet trailing its node is a sync problem, not a missing index: never send the user to a full rescan for it.
    if(message.find("Fund output classification behind node")!=std::string::npos)
        fail("The wallet is behind the node. Let it finish syncing, then prepare the send again.");
    if(message.find("Fund output classification behind candidate")!=std::string::npos)
        fail("The node sent inconsistent data. Choose another node, then prepare the send again.");
    if(message.find("Fund output classification")!=std::string::npos || message.find("fund output index")!=std::string::npos)
        fail("Fund index incomplete. Run a full rescan before sending.");
    // Too few decoys is not a balance problem. The send stops; the ring is never made smaller.
    if(message.find("not enough outputs")!=std::string::npos)
        fail("The node couldn't supply enough outputs to keep this payment private. Try again shortly or choose another node.");
    if(message.find("not enough")!=std::string::npos || message.find("insufficient")!=std::string::npos)
        fail("Not enough unlocked OPCA for this amount and fee.");
    // Never forward arbitrary core errors. Invalid recovery input can appear in them.
    fail("Wallet operation failed. Check the node and sync before trying again.");
}
void exception(JNIEnv* e,const std::exception& x) {e->ThrowNew(e->FindClass("java/lang/IllegalStateException"),x.what());}
uint64_t amount(const std::string& s) {
    if(s.empty()||s.size()>20)fail("Enter a valid OPCA amount.");
    uint64_t n=0;
    for(char c:s){if(c<'0'||c>'9'||n>(std::numeric_limits<uint64_t>::max()-(c-'0'))/10)fail("Enter a valid OPCA amount.");n=n*10+c-'0';}
    if(!n)fail("Enter an amount above zero."); return n;
}
void connect() {
    if(node.empty())fail("Choose a node in Settings.");
    if(!wallet->init(node,0,"","",node.rfind("https://",0)==0,false))
        fail("Can't reach node. Check its address and your connection.");
    wallet->setAutoRefreshInterval(0);wallet->pauseRefresh();wallet->setTrustedDaemon(false);
    if(!wallet->connectToDaemon() || wallet->connected()!=Monero::Wallet::ConnectionStatus_Connected)
        fail("Can't reach node. Check its address and your connection.");
}
}

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM*,void*) {
    rlimit lim{0,0};
    if(setrlimit(RLIMIT_CORE,&lim)!=0 || prctl(PR_SET_DUMPABLE,0)!=0)return JNI_ERR;
    el::Configurations quiet;quiet.setToDefault();
    quiet.setGlobally(el::ConfigurationType::Enabled,"false");
    quiet.setGlobally(el::ConfigurationType::ToFile,"false");
    quiet.setGlobally(el::ConfigurationType::ToStandardOutput,"false");
    el::Loggers::setDefaultConfigurations(quiet,true);el::Loggers::reconfigureAllLoggers(quiet);
    return JNI_VERSION_1_6;
}
#if OPACRA_MOBILE_TESTS
extern "C" JNIEXPORT jstring JNICALL Java_org_opacra_wallet_NativeWallet_rpcProfile(JNIEnv* e,jobject,jboolean begin) {
    return str(e,mobile_profile::collect(begin));
}
extern "C" JNIEXPORT void JNICALL Java_org_opacra_wallet_NativeWallet_crashProbe(JNIEnv* e,jobject,jstring synthetic) {
    // Debug-only positive crash control, in a separate process with no wallet.
    std::lock_guard<std::mutex> lock(operations);
    if(!OPACRA_ALLOW_REGTEST || wallet)return;
    auto canary=value(e,synthetic);
    if(canary.size()!=64)return;
    std::raise(SIGABRT);
    wipe(canary);
}
#endif
#define METHOD(name) extern "C" JNIEXPORT jstring JNICALL Java_org_opacra_wallet_NativeWallet_##name
#define BEGIN std::lock_guard<std::mutex> lock(operations);try {
#define END } catch(const AppError& x){exception(e,x);return nullptr;}catch(...){e->ThrowNew(e->FindClass("java/lang/IllegalStateException"),wallet && !tools::mobile_ring::healthy(ring_path) ? storage_message : "Wallet operation failed.");return nullptr;}

extern "C" JNIEXPORT jlong JNICALL Java_org_opacra_wallet_NativeWallet_generation(JNIEnv*,jobject) {return session_epoch.load();}
METHOD(openNative)(JNIEnv* e,jobject,jstring path,jstring password,jint network,jint mode,jstring words,jlong height,jlong epoch) {
    BEGIN
    if(wallet)fail("Close the current wallet first.");
    const auto opening_epoch=uint64_t(epoch);
    if(opening_epoch!=session_epoch)fail("Wallet opening cancelled. Unlock again deliberately.");
    if(network!=0 && network!=1
#if OPACRA_MOBILE_TESTS
       && !(OPACRA_ALLOW_REGTEST && network==2)
#endif
    )fail("Unsupported wallet network.");
    if(mode<0||mode>2||height<0)fail("Invalid wallet setup.");
    #if OPACRA_MOBILE_TESTS
    regtest=network==2;failNextIdentityRead=false;
#endif
    auto net=network==1?Monero::TESTNET:Monero::MAINNET;
    auto p=value(e,path);mobile::SecretText pw(value(e,password)),mnemonic(value(e,words));
    ring_path=p+".rings";
    auto w=Monero::Wallet::openOwned(p,pw.text,net,mode,mnemonic.text,uint64_t(height));
    if(!w || w->status()!=Monero::Wallet::Status_Ok)fail("Could not open wallet. Check your PIN or recovery words.");
    // In this supplied API, this flag suppresses only the new-wallet heuristic
    // that otherwise moves the scan start to the daemon height on first init.
    // Preserve the app's explicit height, including payments before first sync.
    w->setRecoveringFromSeed(true);
    w->setRefreshFromBlockHeight(uint64_t(height));
    w->setAutoRefreshInterval(0);w->pauseRefresh();
    #if OPACRA_MOBILE_TESTS
    if(OPACRA_ALLOW_REGTEST)w->setListener(&refresh_probe);
#endif
    auto address=w->address();
    {std::lock_guard<std::mutex> guard(lifetime);
        if(session_epoch!=opening_epoch)fail("Wallet opening cancelled. Unlock again deliberately.");
        wallet=std::move(w);stopped=false;
    }
    active_network=network;refreshed=false;awaiting_journal=false;scan_status="0";node.clear();
    return str(e,address);
    END
}
METHOD(closeNative)(JNIEnv* e,jobject) {
    cancel_session(); // Wake an RPC before waiting for its operation lock.
    BEGIN
    dispose();
    std::unique_ptr<Monero::Wallet> closing;
    {std::lock_guard<std::mutex> guard(lifetime);closing=std::move(wallet);}
    const bool saved=mobile::close_owned(std::move(closing),tools::mobile_ring::healthy(ring_path));
    refreshed=false;node.clear();
    return str(e,saved?"":"Wallet locked. Recent changes could not be saved. Unlock and sync before sending.");
    END
}
// Display only. Takes no operations lock (a scan holds it); only the short lifetime lock that guards the wallet pointer.
extern "C" JNIEXPORT jstring JNICALL Java_org_opacra_wallet_NativeWallet_scanProgress(JNIEnv* e,jobject) {
    std::string result;
    try {std::lock_guard<std::mutex> guard(lifetime);if(wallet && !stopped)result=wallet->scanProgress();}catch(...){result.clear();}
    return str(e,result);
}
extern "C" JNIEXPORT void JNICALL Java_org_opacra_wallet_NativeWallet_stopNative(JNIEnv*,jobject) {
    cancel_session();
}
METHOD(configureNative)(JNIEnv* e,jobject,jstring endpoint) {
    BEGIN
    need();dispose();refreshed=false;awaiting_journal=false;scan_status="0";node.clear();
    const auto proposed=value(e,endpoint);
    epee::net_utils::mobile_tls::validate_endpoint(proposed);
#if OPACRA_MOBILE_TESTS
    if(regtest && proposed!="http://10.0.2.2:38881" && proposed!="https://10.0.2.2:38881" &&
       proposed!="http://127.0.0.1:38881" && proposed!="https://127.0.0.1:38881")fail("Regtest uses the fixed local test node.");
#endif
    node=proposed;
    return str(e,"");
    END
}
METHOD(refreshNative)(JNIEnv* e,jobject,jboolean rescan,jstring tracked) {
    BEGIN
    active();dispose();refreshed=false;awaiting_journal=false;scan_status="0";require_storage();connect();
    std::istringstream input(value(e,tracked));
    std::set<std::string> ids;
    std::string id;
    while(std::getline(input,id)) {
        if(id.size()!=64 || id.find_first_not_of("0123456789abcdef")!=std::string::npos)
            fail("Payment identity unavailable.");
        ids.insert(id);
    }
    const auto evidence=wallet->scanSelectedNode(rescan,ids);
    if(stopped)fail("Sync stopped. Keep the wallet open to sync.");
    if(evidence=="unverified" || evidence.compare(0,9,"catching|")==0) {scan_status=evidence;return str(e,evidence);}
    wallet->history()->refresh();checked(wallet->store(""));
    if(scan_serial>=uint64_t(std::numeric_limits<jlong>::max()))fail("Sync identity exhausted.");
    ++scan_serial;awaiting_journal=true;
    return str(e,std::to_string(scan_serial)+"\n"+evidence);
    END
}
METHOD(completeRefresh)(JNIEnv* e,jobject,jlong ticket) {
    BEGIN
    active();if(!awaiting_journal || uint64_t(ticket)!=scan_serial)fail("Sync incomplete.");
    awaiting_journal=false;refreshed=true;return str(e,"");
    END
}
METHOD(effectiveMaxReorgDepth)(JNIEnv* e,jobject,jlong ticket) {
    BEGIN
    active();if(!awaiting_journal || uint64_t(ticket)!=scan_serial)fail("Sync incomplete. Payment safety records were kept.");
    return str(e,std::to_string(wallet->effectiveMaxReorgDepth()));
    END
}
METHOD(snapshot)(JNIEnv* e,jobject) {
    BEGIN
    need();
    std::string result=wallet->address()+"\n"+std::to_string(wallet->balance())+"\n"+std::to_string(wallet->unlockedBalance())+"\n"+std::to_string(wallet->blockChainHeight())+"\n"+(refreshed?"1":scan_status);
    wallet->history()->refresh();
    for(const auto* t:wallet->history()->getAll()){
        result+="\n"+t->hash()+"|"+std::to_string(t->direction())+"|"+std::to_string(t->amount())+"|"+std::to_string(t->fee())+"|"+std::to_string(t->confirmations())+"|"+std::to_string(t->timestamp())+"|"+(t->isFailed()?"failed":t->isPending()?"pending":"confirmed");
    }
    return str(e,result);
    END
}
METHOD(seed)(JNIEnv* e,jobject) {
    BEGIN
    active();mobile::SecretText words(wallet->seed());if(stopped)fail("Wallet session ended.");return str(e,words.text);
    END
}
METHOD(address)(JNIEnv* e,jobject,jboolean next) {
    BEGIN
    need();if(next){require_storage();wallet->addSubaddress(0,"");checked(wallet->store(""));}
    return str(e,wallet->address(0,uint32_t(wallet->numSubaddresses(0)-1)));
    END
}
METHOD(sendPreflight)(JNIEnv* e,jobject) {
    BEGIN
    active();require_storage();
    if(!refreshed) return str(e,scan_status);
    refreshed=false;scan_status="unverified";
    const auto state=wallet->selectedSendStatus();
    if(!state.empty()) {scan_status=state;return str(e,state);}
    active();refreshed=true;scan_status="0";
    return str(e,"");
    END
}
METHOD(commitPreflight)(JNIEnv* e,jobject) {
    BEGIN
    active();require_storage();
    if(!refreshed) return str(e,scan_status);
    refreshed=false;scan_status="unverified";
    const auto state=wallet->selectedCommitStatus();
    if(!state.empty()) {scan_status=state;return str(e,state);}
    active();refreshed=true;scan_status="0";
    return str(e,"");
    END
}
METHOD(binding)(JNIEnv* e,jobject) {
    BEGIN
    active();return str(e,std::to_string(active_network)+"\n"+wallet->address());
    END
}
METHOD(prepareNative)(JNIEnv* e,jobject,jstring destination,jstring atomicAmount,jboolean all) {
    BEGIN
    need();dispose();
    struct PendingGuard {bool keep=false;~PendingGuard(){if(!keep)dispose();}} guard;
    require_storage();tools::mobile_ring::SigningScope storage_scope;
    if(!refreshed || stopped)fail("Fund index incomplete. Sync fully before preparing a send.");
    auto dst=value(e,destination);
    if(!Monero::Wallet::addressValid(dst,wallet->nettype()))fail("Address does not match this network.");
    Monero::optional<uint64_t> a;
    if(!all)a=amount(value(e,atomicAmount));
    // The selected connection was checked against the processed tip by sendPreflight.
    // wallet2's v2 completeness and final member checks run before signing here.
    #if OPACRA_MOBILE_TESTS
    ++prepare_calls;
#endif
    pending=wallet->createTransaction(dst,"",a,15,Monero::PendingTransaction::Priority_Low,0,{});
    require_storage();
    if(!pending)fail("Could not prepare transaction.");
    if(pending->status()!=Monero::PendingTransaction::Status_Ok){auto error=pending->errorString();dispose();checked(false,error);}
    if(stopped){dispose();fail("Preparation cancelled because the app left the foreground.");}
    if(pending->txCount()!=1){dispose();fail("This transfer needs more than one transaction. Send a smaller amount.");}
    pending_epoch=session_epoch.load();++pending_serial;
    // dst was decoded as an address above; only base58 is admitted to this JSON envelope.
    if(dst.size()>200 || !std::all_of(dst.begin(),dst.end(),[](char c){return (c>='1' && c<='9') || (c>='A' && c<='Z') || (c>='a' && c<='z');})){dispose();fail("Invalid recipient.");}
    pending_description="{\"schema\":1,\"network\":"+std::to_string(active_network)+",\"wallet\":\""+wallet->address()+"\",\"epoch\":\""+std::to_string(pending_epoch)+"\",\"serial\":\""+std::to_string(pending_serial)+"\",\"recipient\":\""+dst+"\",\"transaction\":"+pending->intentDescription()+"}";
    if(pending_description.size()>65536){dispose();fail("Payment intent exceeds the safe storage limit.");}
    auto ids=pending->txid();
    auto display=str(e,std::to_string(pending->amount())+"\n"+std::to_string(pending->fee())+"\n"+(ids.empty()?"":ids[0]));
    guard.keep=display!=nullptr && !e->ExceptionCheck();
    return display;
    END
}
METHOD(discardNative)(JNIEnv* e,jobject) {
    BEGIN
    if(wallet)dispose();return str(e,"");
    END
}
METHOD(describePending)(JNIEnv* e,jobject) {
    BEGIN
    require_pending();return str(e,pending_description);
    END
}
METHOD(commitAuthorized)(JNIEnv* e,jobject,jstring description,jstring digest) {
    BEGIN
    require_pending();tools::mobile_ring::SigningScope storage_scope;
    auto recorded=value(e,description),recorded_digest=value(e,digest);
    if(recorded!=pending_description || recorded_digest!=intent_digest(pending_description)){dispose();fail("Payment confirmation changed. Prepare again deliberately.");}
    auto disposeTx=[](Monero::PendingTransaction* p){
        wallet->disposeTransaction(p);
#if OPACRA_MOBILE_TESTS
        ++releasedAtCommit;
#endif
    };
    std::unique_ptr<Monero::PendingTransaction,decltype(disposeTx)> tx(pending,disposeTx);
    pending=nullptr;refreshed=false;wipe(pending_description);pending_description.clear();
#if OPACRA_MOBILE_TESTS
    if (failNextIdentityRead) {failNextIdentityRead=false;throw std::bad_alloc();}
#endif
    const auto ids=tx->txid();
    if(stopped || pending_epoch!=session_epoch) return str(e,"unknown");
    bool ok=false;
    try{
#if OPACRA_MOBILE_TESTS
    ++commit_calls;
#endif
    ok=tx->commit();}catch(...){return str(e,"unknown");}
    tx.reset();
    // A positive relay and a durable cache are separate facts. The armed journal
    // already exists if either this store or the later journal update fails.
    bool saved=false;try{saved=wallet->store("");}catch(...){saved=false;}
    if(ok && saved && ids.size()==1 && !stopped) {
        try { if(wallet->observePool({ids.front()}).count(ids.front())) return str(e,"submitted"); }
        catch(...) {} // The armed intent stays uncertain if the independent check fails.
    }
    return str(e,"unknown");
    END
}
METHOD(flush)(JNIEnv* e,jobject) {
    BEGIN
    need();require_storage();checked(wallet->store(""));return str(e,"");
    END
}
METHOD(storageStatus)(JNIEnv* e,jobject) {
    BEGIN
    need();return str(e,tools::mobile_ring::healthy(ring_path)?"":storage_message);
    END
}
#if OPACRA_MOBILE_TESTS
extern "C" JNIEXPORT jlong JNICALL Java_org_opacra_wallet_NativeWallet_identityFault(JNIEnv* e,jobject,jboolean arm) {
    std::lock_guard<std::mutex> lock(operations);
    if (!regtest || !OPACRA_ALLOW_REGTEST) {e->ThrowNew(e->FindClass("java/lang/IllegalStateException"),"Regtest required.");return -1;}
    failNextIdentityRead=arm;return static_cast<jlong>(releasedAtCommit);
}
METHOD(legacyScanProbe)(JNIEnv* e,jobject,jboolean rescan) {
    BEGIN
    active();if (!regtest || !OPACRA_ALLOW_REGTEST) fail("Regtest required.");
    connect();
    const bool ok=rescan ? wallet->rescanBlockchain() : wallet->refresh();
    return str(e,std::string(ok?"1|":"0|")+(wallet->synchronized()?"1":"0"));
    END
}
METHOD(iconvProbe)(JNIEnv* e,jobject) {
    BEGIN
    if(!OPACRA_ALLOW_REGTEST)fail("Test diagnostics are disabled.");
    const std::string input=u8"Opacra OPCA, café, 世界, 😀";
    unsigned tests=0;
    for(const char* encoding:{"UTF-8","UTF-16LE","UTF-16BE","UTF-32LE","UTF-32BE"}) {
        auto converted=boost::locale::conv::between(input,encoding,"UTF-8",boost::locale::conv::stop);
        if(boost::locale::conv::between(converted,"UTF-8",encoding,boost::locale::conv::stop)!=input)fail("Platform conversion test failed.");
        ++tests;
    }
    if(boost::locale::conv::between("Opacra OPCA","ASCII","UTF-8",boost::locale::conv::stop)!="Opacra OPCA")fail("Platform conversion test failed.");
    bool invalid=false;
    try{boost::locale::conv::between(std::string("\xc0\xaf",2),"UTF-16LE","UTF-8",boost::locale::conv::stop);}catch(const boost::locale::conv::conversion_error&){invalid=true;}
    if(!invalid)fail("Platform invalid-input control failed.");
    return str(e,std::to_string(tests+2));
    END
}
// Test-local counters only. No persistence, logging, timers or network reporting.
METHOD(counters)(JNIEnv* e,jobject) {
    BEGIN
    if(!OPACRA_ALLOW_REGTEST)fail("Test diagnostics are disabled.");
    return str(e,std::to_string(prepare_calls)+"\n"+std::to_string(commit_calls));
    END
}

// Debug test audit: secret comparisons stay inside the process; only a bit mask leaves.
// Never returns keys, matching text, offsets or raw artifact content.
extern "C" JNIEXPORT jint JNICALL Java_org_opacra_wallet_NativeWallet_auditArtifact(JNIEnv* e,jobject,jbyteArray input,jobjectArray extras,jboolean control) {
    std::lock_guard<std::mutex> lock(operations);
    std::vector<std::string> keys,provided;std::string bytes;
    struct Erase {std::vector<std::string>& a;std::vector<std::string>& b;std::string& c;
        ~Erase(){wipe(c);for(auto& s:a)wipe(s);for(auto& s:b)wipe(s);}
    } erase{keys,provided,bytes};
    try {
        if(!OPACRA_ALLOW_REGTEST)fail("Test audit is disabled.");need();
        auto add=[&](std::string hex){
            if(hex.size()!=64)fail("Test audit unavailable.");
            keys.push_back(hex);
            std::string raw;
            auto digit=[](char c){return c>='0'&&c<='9'?c-'0':std::tolower(static_cast<unsigned char>(c))-'a'+10;};
            for(size_t i=0;i<hex.size();i+=2)raw.push_back(static_cast<char>((digit(hex[i])<<4)|digit(hex[i+1])));
            keys.push_back(raw);
            const char alphabet[]="ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
            std::string b64;
            for(size_t i=0;i<raw.size();i+=3){
                unsigned n=static_cast<unsigned char>(raw[i])<<16;
                if(i+1<raw.size())n|=static_cast<unsigned char>(raw[i+1])<<8;
                if(i+2<raw.size())n|=static_cast<unsigned char>(raw[i+2]);
                b64+=alphabet[(n>>18)&63];b64+=alphabet[(n>>12)&63];
                b64+=i+1<raw.size()?alphabet[(n>>6)&63]:'=';b64+=i+2<raw.size()?alphabet[n&63]:'=';
            }
            keys.push_back(b64);
            for(char& c:hex)c=std::toupper(static_cast<unsigned char>(c));keys.push_back(hex);
            wipe(raw);wipe(hex);wipe(b64);
        };
        add(wallet->secretSpendKey());add(wallet->secretViewKey());
        for(jsize i=0;i<e->GetArrayLength(extras);++i){
            auto item=static_cast<jstring>(e->GetObjectArrayElement(extras,i));auto s=value(e,item);e->DeleteLocalRef(item);
            if(s.size()<6)fail("Test audit pattern too short.");provided.push_back(s);wipe(s);
        }
        bytes.assign(e->GetArrayLength(input),'\0');
        e->GetByteArrayRegion(input,0,bytes.size(),reinterpret_cast<jbyte*>(&bytes[0]));
        if(control){bytes=keys[0]+(provided.empty()?"":provided[0]);}
        auto match=[&](const std::vector<std::string>& patterns){
            bool found=false;
            for(const auto& p:patterns){
                if(bytes.find(p)!=std::string::npos)found=true;
                std::string wide;wide.reserve(p.size()*2);for(char c:p){wide+=c;wide+='\0';}
                if(bytes.find(wide)!=std::string::npos)found=true;wipe(wide);
            }
            return found;
        };
        int result=(match(keys)?1:0)|(match(provided)?2:0);
        wipe(bytes);for(auto& s:keys)wipe(s);for(auto& s:provided)wipe(s);
        return result;
    }catch(...){e->ThrowNew(e->FindClass("java/lang/IllegalStateException"),"Test audit unavailable.");return -1;}
}
extern "C" JNIEXPORT jint JNICALL Java_org_opacra_wallet_NativeWallet_dumpProtection(JNIEnv*,jobject) {
    rlimit lim{};
    return getrlimit(RLIMIT_CORE,&lim)==0 && lim.rlim_cur==0 && lim.rlim_max==0 && prctl(PR_GET_DUMPABLE)==0 ? 1 : 0;
}
extern "C" JNIEXPORT jint JNICALL Java_org_opacra_wallet_NativeWallet_setupProbe(JNIEnv*,jobject,jint stage) {
    return OPACRA_ALLOW_REGTEST?tools::mobile_ring::setup_probe(stage):-1;
}
extern "C" JNIEXPORT jlong JNICALL Java_org_opacra_wallet_NativeWallet_refreshProbe(JNIEnv*,jobject,jlong height) {
    if(!OPACRA_ALLOW_REGTEST)return -1;
    if(height>=0){paused_height=0;pause_height=height;}
    return paused_height.load();
}

#endif

extern "C" JNIEXPORT void JNICALL Java_org_opacra_wallet_NativeWallet_installSystemRoots(JNIEnv* e,jobject,jobjectArray certificates) {
    std::lock_guard<std::mutex> lock(operations);
    try {
        if(!certificates || e->GetArrayLength(certificates)>2048)throw std::runtime_error("Platform trust unavailable");
        std::vector<std::string> roots;
        for(jsize i=0;i<e->GetArrayLength(certificates);++i) {
            auto item=static_cast<jbyteArray>(e->GetObjectArrayElement(certificates,i));
            if(!item)throw std::runtime_error("Platform trust unavailable");
            auto n=e->GetArrayLength(item);if(n<=0 || n>65536)throw std::runtime_error("Platform trust unavailable");
            std::string bytes(n,'\0');e->GetByteArrayRegion(item,0,n,reinterpret_cast<jbyte*>(&bytes[0]));e->DeleteLocalRef(item);
            if(e->ExceptionCheck())return;roots.push_back(std::move(bytes));
        }
        epee::net_utils::mobile_tls::install_system_roots(roots);
    }catch(...){e->ThrowNew(e->FindClass("java/lang/IllegalStateException"),"Android system certificate store is unavailable. HTTPS is disabled.");}
}
extern "C" JNIEXPORT jboolean JNICALL Java_org_opacra_wallet_NativeWallet_addressValid(JNIEnv* e,jobject,jstring address,jint network) {
    if(network!=0 && network!=1)return false;
    try{return Monero::Wallet::addressValid(value(e,address),network==0?Monero::MAINNET:Monero::TESTNET);}catch(...){return false;}
}
#if OPACRA_MOBILE_TESTS
METHOD(integratedAddressProbe)(JNIEnv* e,jobject) {
    BEGIN
    need();return str(e,wallet->integratedAddress("0000000000000000"));
    END
}
extern "C" JNIEXPORT void JNICALL Java_org_opacra_wallet_NativeWallet_installTestRoot(JNIEnv* e,jobject,jbyteArray certificate) {
    std::lock_guard<std::mutex> lock(operations);
    try {auto n=e->GetArrayLength(certificate);if(n<0 || n>65536)throw std::runtime_error("Test CA unavailable");
        std::string bytes(n,'\0');if(n)e->GetByteArrayRegion(certificate,0,n,reinterpret_cast<jbyte*>(&bytes[0]));
        epee::net_utils::mobile_tls::install_test_root(bytes);
    }catch(...){e->ThrowNew(e->FindClass("java/lang/IllegalStateException"),"Test CA unavailable");}
}
#endif
