// SPDX-License-Identifier: BSD-3-Clause
#pragma once
#include <algorithm>
#include <chrono>
#include <cstdint>
#include <limits>
#include <stdexcept>
#include <string>
#include <boost/utility/string_ref.hpp>

namespace mobile_rpc {
using Clock=std::chrono::steady_clock;
using Ms=std::chrono::milliseconds;
constexpr size_t headerBytes=32*1024, lineBytes=8*1024, fields=100;
constexpr size_t allocationBytes=128*1024*1024;

// Local request labels only. Never retain endpoint parameters or response contents.
inline std::string method(boost::string_ref uri,boost::string_ref body) {
    if (uri=="/json_rpc") {
        auto pos=body.find("\"method\"");
        if (pos==body.npos) return {};
        body=body.substr(pos+8);
        pos=body.find(':');
        if (pos==body.npos) return {};
        body=body.substr(pos+1);
        pos=body.find_first_not_of(" \n\r\t");
        if (pos==body.npos || body[pos]!='"') return {};
        body=body.substr(pos+1);
        pos=body.find('"');
        if (pos==body.npos || pos>64) return {};
        uri=body.substr(0,pos);
    }
    if (uri.empty() || uri.size()>64 || uri.find_first_not_of("/abcdefghijklmnopqrstuvwxyz0123456789._")!=uri.npos) return {};
    return uri.to_string();
}
inline size_t ceiling(const std::string& n) {
    for (auto name: {"get_info","get_version","hard_fork_info","get_fee_estimate","rpc_access_info",
                      "getblockheaderbyheight","get_block_header_by_height","/sendrawtransaction","/send_raw_transaction",
                      "/getheight","/get_height","/getinfo","/get_info","get_block_count"})
        if (n==name) return 1024*1024;
    for (auto name: {"/getblocks.bin","/getblocks_by_height.bin","/gethashes.bin","/gettransactions","/get_transactions",
                      "/get_outs.bin","/get_transaction_pool_hashes.bin","/get_output_distribution.bin","/is_key_image_spent",
                      "get_output_histogram","get_output_distribution","getblockheadersrange","get_block_headers_range","get_txpool_backlog"})
        if (n==name) return 32*1024*1024;
    return 0;
}
struct Budget;
inline Budget*& current(){static thread_local Budget* p=nullptr;return p;}
constexpr size_t unlimitedItems=std::numeric_limits<size_t>::max();
inline uint64_t blockBatch(uint64_t n) {return n && n<32 ? n : 32;}
struct Budget {
    const std::string name;
    const size_t limit;
    const Clock::time_point deadline;
    size_t wire=0, allocation=0;
    size_t requestItems=0;
    Budget* previous;
    size_t arrayLimit(const std::string& field) const {
        if ((name=="/getblocks.bin" && (field=="blocks" || field=="output_indices")) ||
            (name=="/getblocks_by_height.bin" && field=="blocks") ||
            (name=="/get_outs.bin" && field=="outs") ||
            ((name=="/gettransactions" || name=="/get_transactions") &&
                (field=="txs" || field=="txs_as_hex" || field=="txs_as_json" || field=="missed_tx")) ||
            (name=="/is_key_image_spent" && field=="spent_status")) return requestItems;
        return unlimitedItems;
    }
#if OPACRA_MOBILE_TESTS && defined(__ANDROID__)
    void (*sampleMemory)()=nullptr;
    size_t nextSample=0;
#endif
    Budget(boost::string_ref uri,boost::string_ref body,Ms timeout):
        name(method(uri,body)),limit(ceiling(name)),
        deadline(Clock::now()+std::min(timeout,Ms(limit<=1024*1024?30000:210000))),previous(current()) {current()=this;}
    ~Budget(){current()=previous;}
    Budget(const Budget&)=delete;
    Ms remaining() const {return std::max(Ms(0),std::chrono::duration_cast<Ms>(deadline-Clock::now()));}
    bool live() const {return limit && remaining().count()>0;}
    static bool fits(size_t used,size_t count,size_t maximum){return used<=maximum && count<=maximum-used;}
    bool receive(size_t n) {
        if (!live() || !fits(wire,n,limit+headerBytes)) return false;
        wire+=n;return true;
    }
    bool charge(size_t count,size_t unit) {
        if (!live() || !unit || count>(allocationBytes-allocation)/unit) return false;
        allocation+=count*unit;
#if OPACRA_MOBILE_TESTS && defined(__ANDROID__)
        if (sampleMemory && allocation>=nextSample) { sampleMemory(); nextSample=allocation+256*1024; }
#endif
        return true;
    }
    bool admitJson(const std::string& value) {
        // Bound parser work and storage nodes before the ordinary JSON decoder runs.
        if (!charge(value.size(),name=="get_output_distribution"?10:2)) return false;
        unsigned depth=0;bool quoted=false,escaped=false;
        for (size_t i=0;i<value.size();++i) {
            const char c=value[i];
            if ((i%4096)==0 && !live()) return false;
            if (quoted) {
                if (escaped) escaped=false;else if (c=='\\') escaped=true;else if (c=='"') quoted=false;
            } else if (c=='"') quoted=true;
            else if (c=='{' || c=='[') {if (++depth>64 || !charge(1,256)) return false;}
            else if (c=='}' || c==']') {if (!depth) return false;--depth;}
            else if ((c==',' || c==':') && !charge(1,256)) return false;
        }
        return !quoted && depth==0 && live();
    }
};
template<class T> auto blockCount(const T& request,int) -> decltype(size_t(blockBatch(request.max_block_count))) {return size_t(blockBatch(request.max_block_count));}
template<class T> size_t blockCount(const T&,long) {return 0;}
template<class T> auto heightCount(const T& request,int) -> decltype(size_t(request.heights.size())) {return size_t(request.heights.size());}
template<class T> size_t heightCount(const T&,long) {return 0;}
template<class T> auto outputCount(const T& request,int) -> decltype(size_t(request.outputs.size())) {return size_t(request.outputs.size());}
template<class T> size_t outputCount(const T&,long) {return 0;}
template<class T> auto txCount(const T& request,int) -> decltype(size_t(request.txs_hashes.size())) {return size_t(request.txs_hashes.size());}
template<class T> size_t txCount(const T&,long) {return 0;}
template<class T> auto imageCount(const T& request,int) -> decltype(size_t(request.key_images.size())) {return size_t(request.key_images.size());}
template<class T> size_t imageCount(const T&,long) {return 0;}
template<class T> void bindRequest(Budget& b,const T& request) {
    if (b.name=="/getblocks.bin") b.requestItems=blockCount(request,0);
    else if (b.name=="/getblocks_by_height.bin") b.requestItems=heightCount(request,0);
    else if (b.name=="/get_outs.bin") b.requestItems=outputCount(request,0);
    else if (b.name=="/gettransactions" || b.name=="/get_transactions") b.requestItems=txCount(request,0);
    else if (b.name=="/is_key_image_spent") b.requestItems=imageCount(request,0);
}
inline Ms remaining(Ms fallback){auto* b=current();return b?b->remaining():fallback;}
inline void allocation(size_t count,size_t unit) {
    if (auto* b=current()) if (!b->charge(count,unit)) throw std::runtime_error("Mobile RPC decode limit");
}
// Maintains chunk progress across socket reads. Identity bodies go straight to the bounded sink.
struct ChunkReader {
    enum class Part { size, data, delimiter, trailers, done } part=Part::size;
    std::string line;
    size_t remaining=0, trailerBytes=0, fieldCount=0;
    bool done() const {return part==Part::done;}
    template<class Sink> bool feed(const std::string& bytes, size_t available, Sink sink) {
        size_t pos=0;
        while (pos<bytes.size()) {
            if (done()) return false;
            if (part==Part::data) {
                const size_t n=std::min(remaining,bytes.size()-pos);
                if (n>available || !sink(pos,n)) return false;
                available-=n; remaining-=n; pos+=n;
                if (!remaining) part=Part::delimiter;
                continue;
            }
            const char ch=bytes[pos++];
            if (part==Part::trailers && ++trailerBytes>headerBytes) return false;
            if (line.size()>=lineBytes+2) return false;
            line+=ch;
            if (ch!='\n') continue;
            if (line.size()<2 || line[line.size()-2]!='\r') return false;
            line.resize(line.size()-2);
            if (part==Part::size) {
                // The wallet does not negotiate chunk extensions.
                if (line.empty()) return false;
                for (char c:line) {
                    const unsigned digit=c>='0'&&c<='9'?c-'0':c>='a'&&c<='f'?c-'a'+10:c>='A'&&c<='F'?c-'A'+10:16;
                    if (digit>15 || digit>available || remaining>(available-digit)/16) return false;
                    remaining=remaining*16+digit;
                }
                part=remaining ? Part::data : Part::trailers;
            } else if (part==Part::delimiter) {
                if (!line.empty()) return false;
                part=Part::size;
            } else {
                if (line.empty()) part=Part::done;
                else if (++fieldCount>fields || line.find(':')==std::string::npos) return false;
            }
            line.clear();
        }
        return true;
    }
};
inline bool headers(const std::string& s){
    size_t pos=0, count=0;
    while(pos<s.size()){
        const auto end=s.find("\r\n",pos);
        if(end==std::string::npos || end-pos>lineBytes) return false;
        if(end==pos) return end+2==s.size();
        if(pos && ++count>fields) return false;
        pos=end+2;
    }
    return false;
}
}
