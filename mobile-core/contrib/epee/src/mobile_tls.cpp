// SPDX-License-Identifier: BSD-3-Clause
#include "net/mobile_tls.h"
#include <openssl/x509v3.h>
#include <openssl/err.h>
#include <arpa/inet.h>
#include <algorithm>
#include <memory>
#include <mutex>
#include <stdexcept>
namespace epee { namespace net_utils { namespace mobile_tls {
namespace {
std::mutex mutex;
std::vector<std::string> roots;
#if OPACRA_MOBILE_TESTS
std::string test_root;
#endif
using Certificate=std::unique_ptr<X509,decltype(&X509_free)>;
Certificate parse(const std::string& bytes) {
  if(bytes.empty() || bytes.size()>65536)throw std::runtime_error("Invalid platform certificate");
  const auto* begin=reinterpret_cast<const unsigned char*>(bytes.data());const auto* cursor=begin;
  Certificate cert(d2i_X509(nullptr,&cursor,bytes.size()),&X509_free);
  if(!cert || cursor!=begin+bytes.size() || X509_check_ca(cert.get())<=0)throw std::runtime_error("Invalid platform CA");
  return cert;
}
void add(SSL_CTX* ctx,const std::string& bytes) {
  auto cert=parse(bytes);
  if(X509_STORE_add_cert(SSL_CTX_get_cert_store(ctx),cert.get())!=1)throw std::runtime_error("Could not load platform trust");
}
}
void install_system_roots(const std::vector<std::string>& certificates) {
  std::lock_guard<std::mutex> lock(mutex);
  if(certificates.empty() || certificates.size()>2048)throw std::runtime_error("Platform trust unavailable");
  for(const auto& cert:certificates)parse(cert);
  auto unique=certificates;std::sort(unique.begin(),unique.end());unique.erase(std::unique(unique.begin(),unique.end()),unique.end());
  if(!roots.empty() && roots!=unique)throw std::runtime_error("Platform trust already initialized");
  roots=std::move(unique);
}
void load_system_roots(SSL_CTX* ctx) {
  std::lock_guard<std::mutex> lock(mutex);
  if(!ctx || roots.empty())throw std::runtime_error("Platform trust unavailable");
  for(const auto& cert:roots)add(ctx,cert);
#if OPACRA_MOBILE_TESTS
  if(!test_root.empty())add(ctx,test_root);
#endif
}
bool verify_peer(bool preverified,X509_STORE_CTX* context,const std::string& hostname) {
  if(!preverified || !context || hostname.empty())return false;
  std::string host=hostname;
  if(host.size()>2 && host.front()=='[' && host.back()==']')host=host.substr(1,host.size()-2);
#if OPACRA_MOBILE_TESTS
  {std::lock_guard<std::mutex> lock(mutex);
    if(!test_root.empty()) {
      const auto* chain=X509_STORE_CTX_get0_chain(context);
      if(!chain || sk_X509_num(chain)==0)return false;
      auto test=parse(test_root);
      if(X509_cmp(test.get(),sk_X509_value(chain,sk_X509_num(chain)-1))==0 &&
         host!="127.0.0.1" && host!="::1" && host!="localhost" && host!="10.0.2.2")return false;
    }
  }
#endif
  if(X509_STORE_CTX_get_error_depth(context)!=0)return true;
  X509* leaf=X509_STORE_CTX_get_current_cert(context);if(!leaf)return false;
  unsigned char ip[16];
  if(inet_pton(AF_INET,host.c_str(),ip)==1 || inet_pton(AF_INET6,host.c_str(),ip)==1)
    return X509_check_ip_asc(leaf,host.c_str(),0)==1;
  return X509_check_host(leaf,host.c_str(),host.size(),X509_CHECK_FLAG_NEVER_CHECK_SUBJECT,nullptr)==1;
}
void validate_endpoint(const std::string& endpoint) {
  if(endpoint.empty())return;
  bool tls=endpoint.rfind("https://",0)==0,plain=endpoint.rfind("http://",0)==0;
  if(!tls && !plain)throw std::runtime_error("Use an HTTPS node URL");
  auto authority=endpoint.substr(tls?8:7);
  if(!authority.empty() && authority.back()=='/')authority.pop_back();
  if(authority.empty() || authority.find_first_of("/@?#%\\ \t\r\n")!=std::string::npos)throw std::runtime_error("Invalid node URL");
  std::string host,port;
  if(authority.front()=='[') {
    auto end=authority.find(']');if(end==std::string::npos)throw std::runtime_error("Invalid node URL");
    host=authority.substr(1,end-1);
    if(end+1<authority.size()){if(authority[end+1]!=':')throw std::runtime_error("Invalid node URL");port=authority.substr(end+2);}
    unsigned char ip[16];if(inet_pton(AF_INET6,host.c_str(),ip)!=1)throw std::runtime_error("Invalid node address");
  } else {
    auto colon=authority.find(':');host=authority.substr(0,colon);
    if(colon!=std::string::npos)port=authority.substr(colon+1);
    if(host.empty() || !std::all_of(host.begin(),host.end(),[](unsigned char c){return (c>='a'&&c<='z')||(c>='A'&&c<='Z')||(c>='0'&&c<='9')||c=='.'||c=='-';}))throw std::runtime_error("Invalid node address");
  }
  if(!port.empty()) {
    if(port.size()>5 || !std::all_of(port.begin(),port.end(),[](char c){return c>='0'&&c<='9';}) || std::stoul(port)==0 || std::stoul(port)>65535)throw std::runtime_error("Invalid node port");
  }else if(authority.back()==':')throw std::runtime_error("Invalid node port");
  if(plain) {
    unsigned char ip[4];bool local=host=="localhost" || host=="::1";
    if(inet_pton(AF_INET,host.c_str(),ip)==1)local=ip[0]==127 || ip[0]==10 || (ip[0]==192&&ip[1]==168) || (ip[0]==172&&ip[1]>=16&&ip[1]<=31);
    if(!local)throw std::runtime_error("HTTP is allowed only for a local node");
  }
}
#if OPACRA_MOBILE_TESTS
void install_test_root(const std::string& certificate) {
  std::lock_guard<std::mutex> lock(mutex);if(!certificate.empty())parse(certificate);test_root=certificate;
}
#endif
}}}
