// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
// 1.9.4: gives libtorrent the certificate authorities this phone trusts, so https trackers and web links can be
// checked. OpenSSL is built without file access, so without this it knows none and refuses them all. The check
// itself is never turned off: a server whose certificate doesn't lead to one of these is still refused.
#include <jni.h>
#include <mutex>
#include <vector>
#include <openssl/err.h>
#include <openssl/ssl.h>
#include <openssl/x509.h>

namespace {
std::mutex lock;
std::vector<std::vector<unsigned char>> roots;
X509* read(std::vector<unsigned char> const& der) {
    unsigned char const* p = der.data();
    return d2i_X509(nullptr, &p, static_cast<long>(der.size()));
}
}

/** Replaces the list. Call before a session starts. Returns how many were readable. */
extern "C" JNIEXPORT jint JNICALL Java_uk_jj_swarm_secure_TrustedRoots_install(JNIEnv* e, jclass, jobjectArray certificates) {
    std::vector<std::vector<unsigned char>> next;
    const jsize count = certificates ? e->GetArrayLength(certificates) : 0;
    for (jsize i = 0; i < count; ++i) {
        auto item = static_cast<jbyteArray>(e->GetObjectArrayElement(certificates, i));
        if (e->ExceptionCheck()) { e->ExceptionClear(); return -1; }
        if (!item) continue;
        std::vector<unsigned char> der(static_cast<size_t>(e->GetArrayLength(item)));
        if (!der.empty()) e->GetByteArrayRegion(item, 0, static_cast<jsize>(der.size()), reinterpret_cast<jbyte*>(der.data()));
        e->DeleteLocalRef(item);
        if (e->ExceptionCheck()) { e->ExceptionClear(); return -1; }
        if (X509* x = read(der)) { X509_free(x); next.push_back(std::move(der)); }
    }
    ERR_clear_error();
    std::lock_guard<std::mutex> hold(lock);
    roots.swap(next);
    return static_cast<jint>(roots.size());
}

/** Called by the patched session as it sets up its TLS context. */
void swarm_trust(SSL_CTX* context) {
    X509_STORE* store = context ? SSL_CTX_get_cert_store(context) : nullptr;
    if (store) {
        std::lock_guard<std::mutex> hold(lock);
        for (auto const& der : roots) if (X509* x = read(der)) { X509_STORE_add_cert(store, x); X509_free(x); }
    }
    ERR_clear_error();
}
