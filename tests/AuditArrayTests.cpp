// SPDX-License-Identifier: BSD-3-Clause
// Link against the matching mobile-policy epee objects, including portable_storage.cpp.
#include "net/mobile_rpc_budget.h"
#include "storages/portable_storage.h"
#include "byte_slice.h"
#include <iostream>
#include <vector>

namespace {
struct Request {std::vector<int> outputs,txs_hashes;};
// The same test builds on the control, where the request carries no decoder limit.
template<class B> auto bind(B& b,const Request& r,int)->decltype(bindRequest(b,r),void()) {bindRequest(b,r);}
template<class B> void bind(B&,const Request&,long) {}
bool readJson(const std::string& input) {
    epee::serialization::portable_storage out;
    return out.load_from_json(input);
}
bool readBin(const epee::byte_slice& bytes) {
    epee::serialization::portable_storage out;
    return out.load_from_binary(epee::span<const uint8_t>(bytes.data(),bytes.size()));
}
}
int main() {
    Request request{{1},{1}};
    epee::byte_slice one,two;
    epee::serialization::portable_storage input;
    if(!input.load_from_json(R"({"outs":[1]})") || !input.store_to_binary(one) ||
       !input.load_from_json(R"({"outs":[1,2]})") || !input.store_to_binary(two)) return 2;
    bool binary=false,json=false;
    { mobile_rpc::Budget b("/get_outs.bin","",mobile_rpc::Ms(30000));bind(b,request,0);
      binary=readBin(one) && !readBin(two); }
    { mobile_rpc::Budget b("/gettransactions","",mobile_rpc::Ms(30000));bind(b,request,0);
      json=readJson(R"({"txs":[{"output_indices":[1,2]}]})") && !readJson(R"({"txs":[{},{}]})");
      request.txs_hashes.clear();bind(b,request,0);
      json=json && readJson(R"({"txs":[]})") && !readJson(R"({"txs":[{}]})"); }
    std::cout<<"binary "<<binary<<" json "<<json<<"\n";
    return binary && json ? 0 : 1;
}
