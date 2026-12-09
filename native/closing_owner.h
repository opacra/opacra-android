// SPDX-License-Identifier: BSD-3-Clause
#pragma once
#include <memory>

namespace mobile {
// The caller has removed this owner from the published session and holds no
// lifetime lock. A cache error is a result, never a reason to retain ownership.
template<class Wallet> bool close_owned(std::unique_ptr<Wallet> owner, bool save) noexcept {
    bool saved = !owner;
    if (owner && save) {
        try { saved = owner->store(""); } catch (...) { saved = false; }
    }
    owner.reset();
    return saved;
}
}
