// SPDX-License-Identifier: BSD-3-Clause
#pragma once
#include <jni.h>
#include <stdexcept>
#include <string>

namespace mobile {
inline void erase(std::string& s) noexcept {
    volatile char* p = s.empty() ? nullptr : &s[0];
    for (size_t i = 0; i < s.size(); ++i) p[i] = 0;
}
// In particular, release the JVM buffer if constructing the C++ copy throws.
class UtfChars final {
    JNIEnv* env; jstring input; const char* chars;
public:
    UtfChars(JNIEnv* e, jstring s) : env(e), input(s), chars(s ? e->GetStringUTFChars(s,nullptr) : nullptr) {
        if (s && !chars) throw std::runtime_error("Memory unavailable.");
    }
    ~UtfChars() { if (chars) env->ReleaseStringUTFChars(input, chars); }
    UtfChars(const UtfChars&) = delete;
    UtfChars& operator=(const UtfChars&) = delete;
    std::string copy() const { return chars ? std::string(chars) : std::string(); }
};
class SecretText final {
public:
    std::string text;
    explicit SecretText(std::string value) : text(std::move(value)) {}
    ~SecretText() { erase(text); }
    SecretText(const SecretText&) = delete;
    SecretText& operator=(const SecretText&) = delete;
};
}
