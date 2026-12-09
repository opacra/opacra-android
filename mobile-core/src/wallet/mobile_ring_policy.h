// SPDX-License-Identifier: BSD-3-Clause
#pragma once
#include <string>
#include <lmdb.h>
namespace tools { namespace mobile_ring {
// Not a std::exception: wallet2 deliberately catches std::exception on optional
// ring reads. A mobile signing scope must unwind instead of treating I/O failure
// as a missing saved ring. wallet_api/JNI catches the final failure.
struct Stop {};
void configure(const std::string& path,bool create);
bool managed(const std::string& path);
bool creation(const std::string& path);
void before_open(const std::string& path);
void opened(const std::string& path,MDB_env* env,MDB_dbi health);
void check(const std::string& path,bool probe);
void failure(const std::string& path);
bool healthy(const std::string& path);
bool strict();
#if OPACRA_MOBILE_TESTS
void setup_checkpoint(int stage);
int setup_probe(int stage);
#endif
struct SigningScope { bool prior; SigningScope(); ~SigningScope(); };
}}
