// SPDX-License-Identifier: BSD-3-Clause
#pragma once
#include <string>
#include <vector>
#include <openssl/ssl.h>
namespace epee { namespace net_utils { namespace mobile_tls {
void install_system_roots(const std::vector<std::string>& certificates);
void load_system_roots(SSL_CTX* context);
bool verify_peer(bool preverified, X509_STORE_CTX* context, const std::string& host);
void validate_endpoint(const std::string& endpoint);
#if OPACRA_MOBILE_TESTS
void install_test_root(const std::string& certificate);
#endif
}}}
