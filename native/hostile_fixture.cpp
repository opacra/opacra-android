// SPDX-License-Identifier: BSD-3-Clause
// Only fresh isolated regtest wallets. Never export mnemonic words or secret data.
#ifdef __ANDROID__
#include <sys/system_properties.h>
#endif
#include "wallet/wallet2.h"
#include "cryptonote_core/cryptonote_tx_utils.h"
#include "misc_log_ex.h"
#include "serialization/binary_utils.h"
#include "wrap_symbol.h"
#include "wallet/mobile_ring_policy.h"
#include <jni.h>
#include <mutex>
#include <fstream>
#include <iostream>
#include <sstream>
#include <set>
#include <unistd.h>
#include <fcntl.h>
#include <sys/resource.h>
static bool active=false;
static std::mutex fixture_mutex;
static std::unique_ptr<tools::wallet2> w, recipient;
static std::vector<tools::wallet2::pending_tx> pending;
static std::string base, url, password;
static std::set<crypto::public_key> fund;
static std::set<crypto::public_key> detached_fund;
static unsigned calls=0, real_calls=0, checked_members=0, final_rings=0;
static bool control=false;
static void require(bool b) { if(!b) throw std::runtime_error("fixture assertion"); }
#define SIGN_ARGS const cryptonote::account_keys& keys, const std::unordered_map<crypto::public_key,cryptonote::subaddress_index>& subs, std::vector<cryptonote::tx_source_entry>& sources, std::vector<cryptonote::tx_destination_entry>& destinations, const boost::optional<cryptonote::account_public_address>& change, const std::vector<uint8_t>& extra, cryptonote::transaction& tx, crypto::secret_key& txkey, std::vector<crypto::secret_key>& additional, bool rct, const rct::RCTConfig& config, bool tags
bool real_sign(SIGN_ARGS) asm(REAL_SYMBOL);
bool wrapped_sign(SIGN_ARGS) asm(WRAP_SYMBOL);
bool wrapped_sign(SIGN_ARGS) {
  if(!active)return real_sign(keys,subs,sources,destinations,change,extra,tx,txkey,additional,rct,config,tags);
  ++calls;
  bool real=keys.get_device().get_mode()==hw::device::TRANSACTION_CREATE_REAL;
  if(real) ++real_calls;
  require(!fund.empty());
  // Deliberately unsafe control must trip the same boundary assertion.
  if(control) { require(!sources.empty() && sources[0].outputs.size()>1); sources[0].outputs[0].second.dest=rct::pk2rct(*fund.begin()); }
  for(const auto& source:sources) {
    require(source.outputs.size()==16);
    std::set<uint64_t> unique;
    for(const auto& member:source.outputs) {
      require(fund.count(rct::rct2pk(member.second.dest))==0);
      require(unique.insert(member.first).second); ++checked_members;
    }
  }
  return real_sign(keys,subs,sources,destinations,change,extra,tx,txkey,additional,rct,config,tags);
}
namespace tools {
struct phase2_test_access {
  static bool complete(wallet2& w) { return w.m_blockchain.size()>w.m_blockchain.offset() && w.m_fund_output_index.complete(w.m_blockchain.size(),w.m_blockchain[w.m_blockchain.size()-1]); }
  static unsigned stale(wallet2& w) { unsigned n=0; for(const auto& key:detached_fund) if(w.m_fund_output_index.contains(key)) ++n; return n; }
  static void refresh_height(wallet2& w) { w.m_node_rpc_proxy.invalidate(); }
  static void reuse(wallet2& w, const wallet2::pending_tx& p) {
    for(size_t n=0;n<p.construction_data.selected_transfers.size();++n) {
      const auto& t=w.m_transfers.at(p.construction_data.selected_transfers[n]);
      const auto& sources=p.construction_data.sources;
      auto match=std::find_if(sources.begin(),sources.end(),[&](const cryptonote::tx_source_entry& s) { return s.outputs.at(s.real_output).first==t.m_global_output_index; });
      require(match!=sources.end()); const auto& source=*match; std::vector<uint64_t> indices;
      for(const auto& member:source.outputs) indices.push_back(member.first);
      require(w.set_ring(t.m_key_image,indices,false));
    }
  }
  static std::vector<std::vector<wallet2::get_outs_entry>> retry_outs(wallet2& w,const wallet2::pending_tx& p) {
    std::vector<std::vector<wallet2::get_outs_entry>> outs;
    for(auto selected:p.construction_data.selected_transfers) {
      const auto& t=w.m_transfers.at(selected); const auto& sources=p.construction_data.sources;
      auto match=std::find_if(sources.begin(),sources.end(),[&](const cryptonote::tx_source_entry& s) { return s.outputs.at(s.real_output).first==t.m_global_output_index; });
      require(match!=sources.end()); outs.emplace_back();
      for(const auto& member:match->outputs) outs.back().emplace_back(member.first,rct::rct2pk(member.second.dest),member.second.mask);
    }
    return outs;
  }
  static void poison_reuse(wallet2& w,const wallet2::pending_tx& p,uint64_t fund_index) {
    auto outs=retry_outs(w,p); const auto& td=w.m_transfers.at(p.construction_data.selected_transfers.at(0));
    std::vector<uint64_t> ring; bool changed=false;
    for(const auto& member:outs.at(0)) { auto index=std::get<0>(member); if(!changed && index!=td.m_global_output_index) { index=fund_index; changed=true; } ring.push_back(index); }
    std::sort(ring.begin(),ring.end()); require(changed && std::set<uint64_t>(ring.begin(),ring.end()).size()==16); require(w.set_ring(td.m_key_image,ring,false));
  }
};
}
static void assert_final(const tools::wallet2::pending_tx& p) {
  std::multiset<std::vector<uint64_t>> expected,actual;
  for(const auto& source:p.construction_data.sources) {
    std::vector<uint64_t> indices; require(source.outputs.size()==16);
    for(const auto& member:source.outputs) { require(!fund.count(rct::rct2pk(member.second.dest))); indices.push_back(member.first); }
    expected.insert(indices);
  }
  for(const auto& input:p.tx.vin) {
    const auto& key=boost::get<cryptonote::txin_to_key>(input);
    actual.insert(cryptonote::relative_output_offsets_to_absolute(key.key_offsets));
  }
  require(actual==expected); final_rings+=actual.size();
}
static void oracle(const std::string& path) {
  std::ifstream input(path); require(bool(input)); std::string hex; auto previous=fund; fund.clear();
  while(input>>hex) {
    cryptonote::blobdata blob; cryptonote::block b;
    require(epee::string_tools::parse_hexstr_to_binbuff(hex,blob)); require(cryptonote::parse_and_validate_block_from_blob(blob,b));
    auto h=boost::get<cryptonote::txin_gen>(b.miner_tx.vin.at(0)).height;
    if(h==0) continue;
    require(b.miner_tx.vout.size()>=2);
    crypto::public_key expected, actual; crypto::view_tag tag;
    require(cryptonote::get_dev_fund_output(cryptonote::MAINNET,h,b.prev_id,b.miner_tx.vout.size()-1,expected,tag));
    require(cryptonote::get_output_public_key(b.miner_tx.vout.back(),actual)); require(expected==actual); fund.insert(actual);
  }
  require(!fund.empty());
  detached_fund.clear(); for(const auto& key:previous) if(!fund.count(key)) detached_fund.insert(key);
}

static std::string execute(const std::string& line) {
  require(bool(w));tools::mobile_ring::SigningScope signing;
  std::istringstream in(line);std::string command;in>>command;
  try {
        if(command=="oracle") { std::string path; in>>path; oracle(path); }
        else if(command=="sync") { tools::phase2_test_access::refresh_height(*w); w->refresh(false); recipient->refresh(false); }
        else if(command=="rescan") { w->rescan_blockchain(true,true); }
        else if(command=="make" || command=="control") {
          pending.clear(); cryptonote::tx_destination_entry destination{}; destination.addr=recipient->get_account().get_keys().m_account_address; destination.amount=1000000000000;
          control=command=="control";
          pending=w->create_transactions_2({destination},15,1,{},0,{}); control=false; require(pending.size()==1);
        }
        else if(command=="reuse") { require(pending.size()==1); tools::phase2_test_access::reuse(*w,pending[0]); }
        else if(command=="poison_reuse") { uint64_t index; in>>index; require(pending.size()==1); tools::phase2_test_access::poison_reuse(*w,pending[0],index); }
        else if(command=="fee_retry" || command=="reused_make" || command=="fee_poison") {
          require(pending.size()==1); auto& old=pending[0]; std::vector<std::vector<tools::wallet2::get_outs_entry>> outs;
          if(command!="reused_make") outs=tools::phase2_test_access::retry_outs(*w,old);
          if(command=="fee_poison") {
            uint64_t index,amount; std::string hex; in>>index>>hex>>amount; crypto::public_key key; require(epee::string_tools::hex_to_pod(hex,key) && fund.count(key));
            const auto& sources=old.construction_data.sources; std::set<uint64_t> real_indices; for(const auto& s:sources) real_indices.insert(s.outputs.at(s.real_output).first);
            auto match=std::find_if(outs.at(0).begin(),outs.at(0).end(),[&](const tools::wallet2::get_outs_entry& x) { return !real_indices.count(std::get<0>(x)); });
            require(match!=outs.at(0).end()); *match=std::make_tuple(index,key,rct::zeroCommit(amount));
          }
          std::unordered_set<crypto::public_key> cache; cryptonote::transaction tx; tools::wallet2::pending_tx replacement;
          auto& cd=old.construction_data;
          w->get_account().get_device().set_mode(hw::device::TRANSACTION_CREATE_REAL);
          w->transfer_selected_rct(cd.dests,cd.selected_transfers,15,outs,cache,old.fee+100000000,cd.extra,tx,replacement,cd.rct_config,cd.use_view_tags);
          w->get_account().get_device().set_mode(hw::device::NONE); pending[0]=replacement;
        }
        else if(command=="submit") { require(pending.size()==1); assert_final(pending[0]); w->commit_tx(pending[0]); }
        else if(command!="status") throw std::runtime_error("unknown command");        std::ostringstream reply; reply<<"{\"ok\":true,\"height\":"<<w->get_blockchain_current_height()<<",\"complete\":"<<(tools::phase2_test_access::complete(*w)?"true":"false")<<",\"balance\":"<<w->balance(0,false)<<",\"received\":"<<recipient->balance(0,false)<<",\"calls\":"<<calls<<",\"real_calls\":"<<real_calls<<",\"members\":"<<checked_members<<",\"fund_keys\":"<<fund.size()<<",\"detached_keys\":"<<detached_fund.size()<<",\"stale_keys\":"<<tools::phase2_test_access::stale(*w);
        if(!pending.empty()) { assert_final(pending[0]); reply<<",\"txid\":\""<<epee::string_tools::pod_to_hex(cryptonote::get_transaction_hash(pending[0].tx))<<"\",\"fee\":"<<pending[0].fee; }
        reply<<",\"final_ring_assertions\":"<<final_rings;
        reply<<"}"; return reply.str();

  } catch(const std::exception& e) {
    control=false;std::string kind="other",detail=e.what();
    for(const char* label:{"Fund output classification incomplete", "Fund output classification behind candidate", "Reused ring contains a development fund output", "Prepared ring contains a development fund output", "Known ring does not include the real output", "real output not found", "Failed to work out sources permutation"})if(detail.find(label)!=std::string::npos)kind=label;
    return "{\"ok\":false,\"reason\":\""+kind+"\",\"calls\":"+std::to_string(calls)+",\"real_calls\":"+std::to_string(real_calls)+"}";
  }catch(...){control=false;return "{\"ok\":false,\"reason\":\"storage or assertion\"}";}
}
static std::string utf(JNIEnv* e,jstring value) {const char* p=e->GetStringUTFChars(value,nullptr);require(p!=nullptr);std::string r(p);e->ReleaseStringUTFChars(value,p);return r;}
extern "C" JNIEXPORT jstring JNICALL Java_org_opacra_wallet_NativeWallet_hostileInit(JNIEnv* e,jobject,jstring path) {
  std::lock_guard<std::mutex> guard(fixture_mutex);
  try {
    require(!w);base=utf(e,path);require(base.find("org.opacra.wallet.prototype.debug/")!=std::string::npos && base.find("/hostile")!=std::string::npos);
#ifdef __ANDROID__
    {char hw[PROP_VALUE_MAX]={0};__system_property_get("ro.hardware",hw);const std::string h(hw);
     url=(h=="ranchu"||h=="goldfish")?"http://10.0.2.2:38881":"http://127.0.0.1:38881";} // USB phone: adb reverse
#else
    url="http://10.0.2.2:38881";
#endif
password=epee::string_tools::pod_to_hex(crypto::rand<crypto::hash>());
    w.reset(new tools::wallet2(cryptonote::MAINNET,1,true));
    w->set_offline(true);w->enable_dns(false);w->set_light_wallet(false);w->set_trusted_daemon(false);w->set_seed_language("English");w->set_refresh_from_block_height(1);
    w->generate(base+"/sender",epee::wipeable_string(password));require(w->init(url));w->set_offline(false);w->set_refresh_from_block_height(0);
    tools::mobile_ring::configure(base+"/rings",true);require(w->set_ring_database(base+"/rings"));
    recipient.reset(new tools::wallet2(cryptonote::MAINNET,1,true));recipient->set_offline(true);recipient->enable_dns(false);recipient->set_refresh_from_block_height(1);recipient->generate("",epee::wipeable_string(password));
    require(recipient->init(url));recipient->set_offline(false);recipient->set_refresh_from_block_height(0);
    calls=real_calls=checked_members=final_rings=0;fund.clear();detached_fund.clear();active=true;
    return e->NewStringUTF(("{\"sender\":\""+w->get_address_as_str()+"\",\"recipient\":\""+recipient->get_address_as_str()+"\"}").c_str());
  }catch(...){e->ThrowNew(e->FindClass("java/lang/IllegalStateException"),"Hostile fixture initialization failed");return nullptr;}
}
extern "C" JNIEXPORT jstring JNICALL Java_org_opacra_wallet_NativeWallet_hostileCommand(JNIEnv* e,jobject,jstring input) {
  std::lock_guard<std::mutex> guard(fixture_mutex);
  try {auto result=execute(utf(e,input));return e->NewStringUTF(result.c_str());}
  catch(...){e->ThrowNew(e->FindClass("java/lang/IllegalStateException"),"Hostile fixture failed");return nullptr;}
}
extern "C" JNIEXPORT void JNICALL Java_org_opacra_wallet_NativeWallet_hostileClose(JNIEnv*,jobject) {
  std::lock_guard<std::mutex> guard(fixture_mutex);active=false;pending.clear();w.reset();recipient.reset();
  volatile char* p=password.empty()?nullptr:&password[0];for(size_t i=0;i<password.size();++i)p[i]=0;password.clear();
}
