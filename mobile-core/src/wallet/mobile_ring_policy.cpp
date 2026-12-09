// SPDX-License-Identifier: BSD-3-Clause
#include "mobile_ring_policy.h"
#include <map>
#include <mutex>
#include <stdexcept>
#include <cstdint>
#include <cstring>
#include <atomic>
#include <thread>
#include <chrono>
#include <sys/stat.h>
#include <sys/statvfs.h>
#include <unistd.h>
namespace tools { namespace mobile_ring {
namespace {
struct State {bool create=false,failed=false,opened=false;dev_t device=0;ino_t inode=0;MDB_env* env=nullptr;MDB_dbi health=0;};
std::map<std::string,State> states;
std::recursive_mutex mutex;
thread_local bool signing=false;
#if OPACRA_MOBILE_TESTS
std::atomic<int> setup_target{0},setup_reached{0};
#endif
void reject(const std::string& p){states.at(p).failed=true;throw std::runtime_error("Mobile ring storage unavailable");}
struct stat file_state(const std::string& p) {
  struct stat dir{},data{};struct statvfs space{};
  if(lstat(p.c_str(),&dir)!=0 || !S_ISDIR(dir.st_mode) || (dir.st_mode&0700)!=0700)reject(p);
  const auto file=p+"/data.mdb";
  if(lstat(file.c_str(),&data)!=0 || !S_ISREG(data.st_mode) || data.st_size<8192 || (data.st_mode&0600)!=0600 || access(file.c_str(),R_OK|W_OK)!=0)reject(p);
  if(statvfs(p.c_str(),&space)!=0 || static_cast<unsigned long long>(space.f_bavail)*space.f_frsize < 16ULL*1024*1024)reject(p);
  return data;
}
void probe(const std::string& p,State& s) {
  MDB_txn* tx=nullptr;int rc=mdb_txn_begin(s.env,nullptr,0,&tx);
  if(rc)reject(p);
  char k[]="mobile-health";MDB_val key{sizeof(k),k},value{};uint64_t counter=0;
  rc=mdb_get(tx,s.health,&key,&value);
  if(rc!=MDB_NOTFOUND) {
    if(rc || value.mv_size!=sizeof(counter)){mdb_txn_abort(tx);reject(p);}
    std::memcpy(&counter,value.mv_data,sizeof(counter));
  }
  ++counter;value.mv_size=sizeof(counter);value.mv_data=&counter;
  rc=mdb_put(tx,s.health,&key,&value,0);
  if(rc){mdb_txn_abort(tx);reject(p);}
  rc=mdb_txn_commit(tx); // LMDB frees the transaction even when commit fails.
  if(rc)reject(p);
  if(mdb_env_sync(s.env,1))reject(p);
}
}
void configure(const std::string& p,bool create){std::lock_guard<std::recursive_mutex> lock(mutex);states[p]=State{};states[p].create=create;}
bool managed(const std::string& p){std::lock_guard<std::recursive_mutex> lock(mutex);return states.count(p)!=0;}
bool creation(const std::string& p){std::lock_guard<std::recursive_mutex> lock(mutex);return !states.count(p) || states.at(p).create;}
void before_open(const std::string& p){std::lock_guard<std::recursive_mutex> lock(mutex);if(!states.count(p))return;auto& s=states.at(p);if(!s.create)file_state(p);else {struct stat info{};if(lstat((p+"/data.mdb").c_str(),&info)==0)reject(p);}}
void opened(const std::string& p,MDB_env* env,MDB_dbi health){std::lock_guard<std::recursive_mutex> lock(mutex);if(!states.count(p))return;auto& s=states.at(p);s.env=env;s.health=health;const auto data=file_state(p);s.device=data.st_dev;s.inode=data.st_ino;s.opened=true;s.create=false;probe(p,s);}
void check(const std::string& p,bool write_probe){std::lock_guard<std::recursive_mutex> lock(mutex);if(!states.count(p))return;auto& s=states.at(p);if(s.failed || !s.opened)reject(p);auto data=file_state(p);if(s.device!=data.st_dev || s.inode!=data.st_ino)reject(p);if(write_probe)probe(p,s);}
void failure(const std::string& p){std::lock_guard<std::recursive_mutex> lock(mutex);if(states.count(p))states.at(p).failed=true;}
bool healthy(const std::string& p){try {check(p,false);return managed(p);}catch(...){return false;}}
bool strict(){return signing;}
#if OPACRA_MOBILE_TESTS
void setup_checkpoint(int stage){if(setup_target==stage){setup_reached=stage;while(setup_target==stage)std::this_thread::sleep_for(std::chrono::milliseconds(10));}}
int setup_probe(int stage){if(stage>=0){setup_reached=0;setup_target=stage;}return setup_reached.load();}
#endif
SigningScope::SigningScope():prior(signing){signing=true;}
SigningScope::~SigningScope(){signing=prior;}
}}
