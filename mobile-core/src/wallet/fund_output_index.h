// SPDX-License-Identifier: BSD-3-Clause
// Copyright (c) 2026 Opacra contributors
#pragma once
#include <algorithm>
#include <cstring>
#include <numeric>
#include <limits>
#include <stdexcept>
#include <vector>
#include "cryptonote_config.h"
#include "cryptonote_basic/cryptonote_basic_impl.h"
#include "cryptonote_basic/cryptonote_format_utils.h"
#include "serialization/crypto.h"
#include "serialization/containers.h"

namespace tools {
// Blocks a wallet may trail its node by and still send (see wallet2::get_outs).
constexpr uint64_t FUND_INDEX_MAX_LAG = CRYPTONOTE_DEFAULT_TX_SPENDABLE_AGE;
// One public key per processed height. The lookup stores 32-bit offsets, not
// duplicate keys. It is rebuilt lazily after refresh, load or a reorganization.
// The tip binds the entire contiguous index to the wallet's hash chain.
class fund_output_index {
  std::vector<crypto::public_key> keys;
  crypto::hash tip = crypto::null_hash;
  mutable std::vector<uint32_t> order;
  mutable bool dirty = true;
  cryptonote::network_type address_net = cryptonote::UNDEFINED;
  cryptonote::account_public_address address{};
public:
  void clear() { keys.clear(); tip = crypto::null_hash; order.clear(); dirty = true; }
  size_t size() const { return keys.size(); }
  bool complete(size_t height, const crypto::hash& hash) const {
    return height != 0 && keys.size() == height && tip == hash;
  }
  void genesis(const crypto::hash& hash) {
    if (!keys.empty()) throw std::runtime_error("Fund index genesis is not empty");
    keys.push_back(crypto::public_key{}); tip = hash; dirty = true;
  }
  void append(cryptonote::network_type net, const cryptonote::block& block,
              const crypto::hash& hash, uint64_t height) {
    if (!complete(height, block.prev_id) || keys.size() >= std::numeric_limits<uint32_t>::max())
      throw std::runtime_error("Fund output classification incomplete: full rescan required");
    if (cryptonote::get_block_hash(block) != hash)
      throw std::runtime_error("Fund output classification: invalid block commitment");
    // A zero-output coinbase has no fund output. Store a null-key marker
    // for that height, preserving contiguous coverage without index underflow.
    crypto::public_key key{};
    if (!block.miner_tx.vout.empty()) {
      // Consensus places the fund last. Do not assume that its index is 1.
      // Deriving even for a zero-subsidy block is conservative: no actual fund
      // output can be missed; a hypothetical matching key is excluded as well.
      if (address_net != net) {
        if (!cryptonote::get_dev_fund_address(net, address))
          throw std::runtime_error("Fund output classification: invalid public address");
        address_net = net;
      }
      crypto::secret_key public_scalar;
      crypto::public_key public_tx_key;
      crypto::key_derivation derivation;
      // Same derivation as get_dev_fund_output; cache only the public address.
      // public_scalar is deterministically computed from public block data.
      cryptonote::get_dev_fund_tx_key(net, height, block.prev_id, public_scalar, public_tx_key);
      if (!crypto::generate_key_derivation(address.m_view_public_key, public_scalar, derivation) ||
          !crypto::derive_public_key(derivation, block.miner_tx.vout.size()-1, address.m_spend_public_key, key))
        throw std::runtime_error("Fund output classification: public derivation failed");
    }
    // Bound spare capacity to 2 MiB rather than doubling a large mobile cache.
    if (keys.size() == keys.capacity()) {
      constexpr size_t chunk = 65536;
      keys.reserve(((keys.size() / chunk) + 1) * chunk);
    }
    keys.push_back(key); tip = hash; dirty = true;
  }
  void detach(size_t height, const crypto::hash& hash) {
    if (height == 0 || height > keys.size()) { clear(); return; }
    keys.resize(height); tip = hash; order.clear(); dirty = true;
  }
  void prepare() const {
    if (!dirty) return;
    const auto old_size = order.size();
    if (keys.size() > order.capacity()) order.reserve(((keys.size()/65536)+1)*65536);
    order.resize(keys.size() > 0 ? keys.size() - 1 : 0);
    std::iota(order.begin()+old_size, order.end(), uint32_t(old_size+1));
    const auto less = [this](uint32_t a, uint32_t b) {
      return std::memcmp(&keys[a], &keys[b], sizeof(crypto::public_key)) < 0;
    };
    std::sort(order.begin()+old_size, order.end(), less);
    std::inplace_merge(order.begin(), order.begin()+old_size, order.end(), less);
    dirty = false;
  }
  bool contains(const crypto::public_key& key) const {
    prepare();
    const auto it = std::lower_bound(order.begin(), order.end(), key,
      [this](uint32_t a, const crypto::public_key& b) {
        return std::memcmp(&keys[a], &b, sizeof(b)) < 0;
      });
    return it != order.end() && keys[*it] == key;
  }
  size_t allocated_bytes() const {
    return keys.capacity() * sizeof(crypto::public_key) + order.capacity() * sizeof(uint32_t);
  }
  template<class Archive> void serialize(Archive& a, const unsigned int) {
    dirty = true; order.clear(); a & keys; a & tip;
  }
  BEGIN_SERIALIZE_OBJECT()
    dirty = true; order.clear();
    FIELD(keys)
    FIELD(tip)
  END_SERIALIZE()
};
}
