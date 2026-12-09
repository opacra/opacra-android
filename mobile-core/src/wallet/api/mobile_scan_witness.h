// SPDX-License-Identifier: BSD-3-Clause
#pragma once
#include <cstdint>
#include <map>
#include <set>
#include <string>
#include <utility>

namespace Monero {
// Locations are hints. Every positive payment result still requires a new node response.
struct MobileScanWitness {
    uint64_t count = 0;
    std::string tip;
    std::map<std::string, std::pair<uint64_t,std::string>> found;
    std::map<uint64_t,std::string> previousBlocks;
    void detach(uint64_t first) {
        previousBlocks.erase(previousBlocks.lower_bound(first),previousBlocks.end());
        for (auto it=found.begin(); it!=found.end();) {
            if (it->second.first >= first) it=found.erase(it);
            else ++it;
        }
    }
    void advance(uint64_t index, const std::string& hash, const std::string& parent) {
        if (index > count || (index==count && !tip.empty() && parent!=tip)) detach(0);
        if (index < count) detach(index);
        count=index+1;
        tip=hash;
    }
};

// A full scan starts after wallet2 restores the known genesis block at index zero.
struct MobileGenesisTraversal {
    uint64_t next = 1;
    bool gap = false;
    void accepted(uint64_t index) {
        if (index > next) gap=true;
        next=index+1;
    }
    bool complete(uint64_t height) const { return !gap && next==height; }
};

struct MobileNodeReport {
    uint64_t height=0, target_height=0;
    bool synchronized=false, busy_syncing=false;
    bool hasHeight=false, hasTarget=false, hasSync=false, hasBusy=false;

    bool nodeReady() const {
        return hasHeight && hasTarget && hasSync && hasBusy && synchronized && !busy_syncing &&
               (target_height==0 || height>=target_height);
    }
    std::string catching() const {
        return "catching|" + (hasHeight ? std::to_string(height) : "unavailable") +
               "|" + (hasTarget ? std::to_string(target_height) : "unavailable");
    }
};
}
