#pragma once
// Numeric instrumentation for the disposable Android build only.
#if OPACRA_MOBILE_TESTS && defined(__ANDROID__)
#include "mobile_rpc_budget.h"
#include <cstdio>
#include <malloc.h>
#include <mutex>
#include <sstream>
#include <unistd.h>
#include <vector>
namespace mobile_profile {
struct Sample {
    std::string method;
    size_t request=0,requestHeaders=0,wire=0,decoded=0,admitted=0;
    long first=-1,peak=-1;
    long long heapStart=-1,heapPeak=-1,firstByte=-1,lastByte=-1,decodeStart=-1,micros=0;
    bool ok=false;
};
inline std::vector<Sample>& samples(){static std::vector<Sample> data;return data;}
inline std::mutex& mutex(){static std::mutex m;return m;}
inline bool& enabled(){static bool on=false;return on;}
inline uint64_t& generation(){static uint64_t id=0;return id;}
inline size_t& dropped(){static size_t count=0;return count;}
inline long rss() {
    FILE* f=std::fopen("/proc/self/statm","r");
    if (!f) return -1;
    long resident=0;
    const bool ok=std::fscanf(f,"%*d %ld",&resident)==1;
    std::fclose(f);
    const long page=sysconf(_SC_PAGESIZE);
    return ok && page>0 ? resident*page/1024 : -1;
}
struct Request;
inline Request*& current(){static thread_local Request* p=nullptr;return p;}
struct Request {
    Sample row;
    mobile_rpc::Clock::time_point start;
    Request* previous=nullptr;
    uint64_t id=0;
    Request(boost::string_ref uri,boost::string_ref body) {
        std::lock_guard<std::mutex> lock(mutex());
        if (!enabled()) return;
        id=generation();
        row.method=mobile_rpc::method(uri,body);
        row.request=body.size();
        start=mobile_rpc::Clock::now();
        sampleMemory();
        row.first=row.peak;row.heapStart=row.heapPeak;
        previous=current();current()=this;
        mobile_rpc::current()->sampleMemory=[] {if(current())current()->sampleMemory();};
    }
    long long elapsed() const {
        return std::chrono::duration_cast<std::chrono::microseconds>(mobile_rpc::Clock::now()-start).count();
    }
    void sampleMemory() {
        row.peak=std::max(row.peak,rss());
        row.heapPeak=std::max(row.heapPeak,static_cast<long long>(mallinfo().uordblks));
    }
    void received(size_t bytes) {
        if(bytes && row.firstByte<0) row.firstByte=elapsed();
        row.lastByte=elapsed();row.wire+=bytes;sampleMemory();
    }
    void beginDecode(size_t bytes){if(id){row.decoded=bytes;row.decodeStart=elapsed();sampleMemory();}}
    void finishDecode(bool ok,size_t admitted){if(id){row.ok=ok;row.admitted=admitted;sampleMemory();}}
    ~Request() {
        if (!id) return;
        current()=previous;
        row.micros=elapsed();sampleMemory();
        if (auto* b=mobile_rpc::current()) {row.admitted=b->allocation;b->sampleMemory=nullptr;}
        std::lock_guard<std::mutex> lock(mutex());
        if(id!=generation() || !enabled()) return;
        if(samples().size()>=10000){++dropped();return;}
        try { samples().push_back(std::move(row)); } catch(...) { ++dropped(); }
    }
};
inline std::string collect(bool begin) {
    std::lock_guard<std::mutex> lock(mutex());
    enabled()=begin;
    std::ostringstream out;
    if(!begin){
        out<<"RPC2|"<<samples().size()<<"|"<<dropped()<<'\n';
        for(const auto& s:samples())
            out<<s.method<<'|'<<s.request<<'|'<<s.requestHeaders<<'|'<<s.wire<<'|'<<s.decoded<<'|'<<s.admitted
               <<'|'<<s.firstByte<<'|'<<s.lastByte<<'|'<<s.decodeStart<<'|'<<s.micros<<'|'<<s.first<<'|'<<s.peak
               <<'|'<<s.heapStart<<'|'<<s.heapPeak<<'|'<<int(s.ok)<<'\n';
    }
    ++generation();dropped()=0;samples().clear();return out.str();
}
}
#endif
