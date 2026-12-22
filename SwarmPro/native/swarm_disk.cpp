// SPDX-License-Identifier: GPL-3.0-only
// Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
// Forks must keep the torusapps.com credit. See NOTICE.
// Android POSIX storage backend for Swarm Pro. Both normal files AND the shared
// .parts file enter the same policy. Never fall back to fopen after an IO failure.
#include <jni.h>
#include <cstdio>
#include <cerrno>
#include <cstring>
#include <new>
#include <string>
#include <limits>
#include <atomic>

namespace {
JavaVM* vm = nullptr;
jclass disk = nullptr;
jmethodID openMethod, ioMethod, moveMethod;
std::atomic<bool> ready(false);
struct Environment {
    JNIEnv* e = nullptr;
    bool attached = false;
    JNIEnv* current() {
        if (!vm) return nullptr;
        e = nullptr;
        if (vm->GetEnv(reinterpret_cast<void**>(&e), JNI_VERSION_1_6) != JNI_OK) {
            if (vm->AttachCurrentThread(&e, nullptr) == JNI_OK) attached = true;
            else e = nullptr;
        }
        return e;
    }
    ~Environment() { if (attached) vm->DetachCurrentThread(); }
};
JNIEnv* env() { thread_local Environment scope; return scope.current(); }
struct Stream {
    jbyteArray path;
    int64_t position, size;
};
bool error(JNIEnv* e) {
    if (!e->ExceptionCheck()) return false;
    e->ExceptionClear();
    errno = EIO;
    return true;
}
int transfer(Stream* s, char* data, int length, bool writing) {
    if (length <= 0) return 0;
    auto* e = env();
    if (!e) { errno = EIO; return -1; }
    const int count = length > 1024*1024 ? 1024*1024 : length;
    auto b = e->NewByteArray(count);
    if (error(e) || !b) { errno = ENOMEM; return -1; }
    if (writing) e->SetByteArrayRegion(b, 0, count, reinterpret_cast<const jbyte*>(data));
    int n = error(e) ? -1 : e->CallStaticIntMethod(disk, ioMethod, s->path, jlong(s->position), b, jint(writing));
    if (error(e) || n > count || n < 0) n = -1;
    if (!writing && n > 0) {
        e->GetByteArrayRegion(b, 0, n, reinterpret_cast<jbyte*>(data));
        if (error(e)) n = -1;
    }
    e->DeleteLocalRef(b);
    if (n < 0) { errno = EIO; return -1; }
    s->position += n;
    if (writing && s->size < s->position) s->size = s->position;
    return n;
}
int read_stream(void* p, char* dst, int len) { return transfer(static_cast<Stream*>(p),dst,len,false); }
int write_stream(void* p, const char* src, int len) {
    int done = 0;
    while (done < len) {
        const int n = transfer(static_cast<Stream*>(p),const_cast<char*>(src + done),len - done,true);
        if (n <= 0) { errno=EIO; return -1; }
        done += n;
    }
    return done;
}
fpos_t seek_stream(void* p, fpos_t offset, int whence) {
    auto* s = static_cast<Stream*>(p);
    int64_t v, base = whence == SEEK_SET ? 0 : whence == SEEK_CUR ? s->position : whence == SEEK_END ? s->size : -1;
    if (base < 0 || __builtin_add_overflow(base,offset,&v) || v < 0) { errno=EINVAL; return -1; }
    return s->position = v;
}
int close_stream(void* p) {
    auto* s = static_cast<Stream*>(p);
    if (auto* e = env()) e->DeleteGlobalRef(s->path);
    delete s;
    return 0;
}
}
extern "C" JNIEXPORT jint JNICALL Java_uk_jj_swarm_secure_PrivateDisk_installBridge(JNIEnv* e, jclass clazz) {
    if (ready.load()) return 19;
    if (e->GetJavaVM(&vm) != JNI_OK) return 0;
    disk = static_cast<jclass>(e->NewGlobalRef(clazz));
    if (!disk) return 0;
    openMethod = e->GetStaticMethodID(disk, "openNative", "([BI)J");
    if (!openMethod) return 0;
    ioMethod = e->GetStaticMethodID(disk, "ioNative", "([BJ[BI)I");
    if (!ioMethod) return 0;
    moveMethod = e->GetStaticMethodID(disk, "moveNative", "([B[BI)I");
    if (!moveMethod) return 0;
    ready.store(true);
    return 19;
}
FILE* swarm_open(char const* path, char const* mode) {
    if (!ready.load()) { errno=EACCES; return nullptr; }
    auto* e = env();
    if (!e) { errno=EIO; return nullptr; }
    int len = static_cast<int>(std::strlen(path));
    auto b = e->NewByteArray(len);
    if (error(e) || !b) { errno=ENOMEM; return nullptr; }
    e->SetByteArrayRegion(b,0,len,reinterpret_cast<const jbyte*>(path));
    int flags = mode[0]=='w' ? 2 : std::strchr(mode, '+') ? 1 : 0;
    auto size = error(e) ? jlong(-3) : e->CallStaticLongMethod(disk,openMethod,b,jint(flags));
    if (error(e)) size=-3;
    if (size<0) {
        e->DeleteLocalRef(b);
        if (size==-1) return std::fopen(path,mode); // deliberately public file
        errno = size == -2 ? ENOENT : EIO;
        return nullptr;
    }
    auto ref = static_cast<jbyteArray>(e->NewGlobalRef(b));
    e->DeleteLocalRef(b);
    if (error(e) || !ref) { errno=ENOMEM; return nullptr; }
    auto* s = new(std::nothrow) Stream{ref,0,size};
    if (!s) { e->DeleteGlobalRef(ref); errno=ENOMEM; return nullptr; }
    FILE* f = funopen(s, read_stream, flags ? write_stream : nullptr, seek_stream, close_stream);
    if (!f) { close_stream(s); return nullptr; }
    // Leave normal input buffering enabled: unbuffered stdio may ask for one byte per JNI call.
    // Errors must be visible to libtorrent at fwrite, not deferred to fclose.
    if (flags && setvbuf(f,nullptr,_IONBF,0)!=0) { std::fclose(f); errno=EIO; return nullptr; }
    return f;
}

// libtorrent releases an empty skipped-piece store itself. A normal unlink
// would leave its encrypted records and Keystore alias until a restart.
int swarm_unlink_part(char const* path) {
    if (!ready.load()) { errno=EACCES; return -1; }
    auto* e = env();
    if (!e) { errno=EIO; return -1; }
    const auto len = static_cast<int>(std::strlen(path));
    auto b = e->NewByteArray(len);
    if (error(e) || !b) { errno=ENOMEM; return -1; }
    e->SetByteArrayRegion(b, 0, len, reinterpret_cast<const jbyte*>(path));
    auto code = error(e) ? jlong(-3) : e->CallStaticLongMethod(disk, openMethod, b, jint(3));
    if (error(e)) code=-3;
    e->DeleteLocalRef(b);
    if (code == -1) return std::remove(path);
    if (code < 0) { errno=EIO; return -1; }
    return 0;
}

// Multi-file moves use 2 to defer source cleanup to libtorrent's commit.
// Negative results must never enter the native plaintext copy fallback.
int swarm_move(char const* from, char const* to, int group) {
    if (!ready.load()) return -1;
    auto* e = env();
    if (!e) return -1;
    auto bytes = [e](const char* p) -> jbyteArray {
        const int n = static_cast<int>(std::strlen(p));
        auto a = e->NewByteArray(n);
        if (error(e) || !a) return nullptr;
        e->SetByteArrayRegion(a, 0, n, reinterpret_cast<const jbyte*>(p));
        if (error(e)) { e->DeleteLocalRef(a); return nullptr; }
        return a;
    };
    auto a = bytes(from);
    if (!a) return -1;
    auto b = bytes(to);
    if (!b) { e->DeleteLocalRef(a); return -1; }
    const int result = e->CallStaticIntMethod(disk,moveMethod,a,b,jint(group));
    const bool failed = error(e);
    e->DeleteLocalRef(a);
    e->DeleteLocalRef(b);
    return failed ? -1 : result;
}
