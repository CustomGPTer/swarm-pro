#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-only
# Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
# Forks must keep the torusapps.com credit. See NOTICE.
#
# Linux x86_64, CMake 3.31.6, GNU make, curl, tar and sha256sum.
# NAT contains android-ndk-r29, lt at 24a3adf35d3e689bde700371337aad61b160bafa,
# boost_1_90_0 and the existing Android ARM64 OpenSSL 3.5.5 build.
# Set TOOLCHAIN to override the NDK prebuilt directory. Use a clean work root.
set -euo pipefail
NAT=${NAT:-/tmp/swnative}
TOOLCHAIN=${TOOLCHAIN:-"$NAT/android-ndk-r29/toolchains/llvm/prebuilt/linux-x86_64"}
SSL="$NAT/openssl-3.5.5"
export PATH="$TOOLCHAIN/bin:$PATH"
unset CC CXX
for dependency in "$TOOLCHAIN/bin/clang++" "$SSL/libssl.a" "$SSL/libcrypto.a" \
    "$NAT/lt/src/rtc_stream.cpp" "$NAT/boost_1_90_0/boost/version.hpp"; do
    test -f "$dependency" || { printf >&2 'Missing prerequisite %s\n' "$dependency"; exit 1; }
done
mkdir -p "$NAT/rtc" "$NAT/arm"
cd "$NAT/rtc"
# Pinned gitlinks of libtorrent, then the libdatachannel dependencies enabled
# by its Jamfile. SRTP and the examples' JSON support are not needed here.
fetch_rtc_source() {
    local name="$1" repo="$2" commit="$3" checksum="$4" target="$5"
    if [[ ! -f "$name.tar.gz" ]]; then
        curl -fsSL --retry 3 "https://codeload.github.com/$repo/tar.gz/$commit" -o "$name.tar.gz.partial"
        mv "$name.tar.gz.partial" "$name.tar.gz"
    fi
    printf '%s  %s.tar.gz\n' "$checksum" "$name" | sha256sum -c -
    mkdir -p "$target"
    tar xzf "$name.tar.gz" --strip-components=1 -C "$target"
}
fetch_rtc_source data paullouisageneau/libdatachannel a4d3211da33bc1114ae50d2dd12f4186b67aaba4 27e581ed387752227a043fd78748bd970d386726354b6f93d16da1b1a32c13df data
fetch_rtc_source plog SergiusTheBest/plog 94899e0b926ac1b0f4750bfbd495167b4a6ae9ef 92a08bce559b5f28aa88d3fd9071567414b9f43a83fe2a05a6dd14f1da536072 data/deps/plog
fetch_rtc_source usrsctp paullouisageneau/usrsctp fec583d54493f879d2ae44a743423bf8a04371ab e5c114afe73c9a0ec419fab5f5b3f63f3ce57b09b90d06ea85e63dca8aed3e7c data/deps/usrsctp
fetch_rtc_source libjuice paullouisageneau/libjuice 5948a4162d37bc213d6051b67ee2876ccc5a99a6 5703c044e0b28f16c791a35025281ae04e89e1d8f874e5eddb85641024e7e4ed data/deps/libjuice
# Direct NDK Clang targets work with a toolchain-only NDK installation. The
# targets and Clang sysroot, not the host compiler, select Android API 29.
CFLAGS_COMMON="-O2 -fPIC -fvisibility=hidden -ffunction-sections -fdata-sections -D_FORTIFY_SOURCE=2 -fstack-protector-strong -fno-strict-aliasing -DNDEBUG"
cmake --fresh -S data -B build -DCMAKE_DISABLE_FIND_PACKAGE_PkgConfig=TRUE -DZLIB_LIBRARY="$TOOLCHAIN/sysroot/usr/lib/aarch64-linux-android/libz.a" -DZLIB_INCLUDE_DIR="$TOOLCHAIN/sysroot/usr/include" -DCMAKE_SYSTEM_NAME=Linux -DCMAKE_SYSTEM_PROCESSOR=aarch64 \
    -DCMAKE_C_COMPILER="$TOOLCHAIN/bin/clang" -DCMAKE_CXX_COMPILER="$TOOLCHAIN/bin/clang++" \
    -DCMAKE_C_COMPILER_TARGET=aarch64-linux-android29 -DCMAKE_CXX_COMPILER_TARGET=aarch64-linux-android29 \
    -DCMAKE_AR="$TOOLCHAIN/bin/llvm-ar" -DCMAKE_RANLIB="$TOOLCHAIN/bin/llvm-ranlib" \
    -DCMAKE_BUILD_TYPE=Release -DCMAKE_C_FLAGS_RELEASE="$CFLAGS_COMMON" -DCMAKE_CXX_FLAGS_RELEASE="$CFLAGS_COMMON -Wno-deprecated-declarations" \
    -DCMAKE_POSITION_INDEPENDENT_CODE=ON -DBUILD_SHARED_LIBS=OFF -DNO_WEBSOCKET=ON -DNO_MEDIA=ON \
    -DUSE_NICE=OFF -DUSE_GNUTLS=OFF -DUSE_NETTLE=OFF -DNO_EXAMPLES=ON -DNO_TESTS=ON \
    -Dsctp_build_programs=OFF -Dsctp_inet=OFF -Dsctp_inet6=OFF -Dsctp_werror=OFF -Dsctp_build_shared_lib=OFF \
    -DOPENSSL_USE_STATIC_LIBS=ON -DOPENSSL_INCLUDE_DIR="$SSL/include" -DOPENSSL_SSL_LIBRARY="$SSL/libssl.a" -DOPENSSL_CRYPTO_LIBRARY="$SSL/libcrypto.a"
cmake --build build --target datachannel-static --parallel 3

# Match the rest of libtorrent, with Jamfile's datachannel feature definitions.
# Libtorrent implements WebSocket transport itself using Boost.Beast.
cd "$NAT"
rtc_options=(
    --target=aarch64-linux-android29 -std=c++17 -O2 -DBOOST_ASIO_NO_DEPRECATED
    -DBOOST_ASIO_HAS_STD_CHRONO -DBOOST_SYSTEM_USE_UTF8 -DBOOST_ASIO_ENABLE_CANCELIO
    -DNDEBUG -DANDROID -DTORRENT_ABI_VERSION=100 -DTORRENT_USE_LIBCRYPTO
    -DTORRENT_USE_OPENSSL -DTORRENT_SSL_PEERS -DTORRENT_HAVE_MMAP=0 -DTORRENT_USE_ASSERTS=0
    -fPIC -fvisibility=hidden -fno-strict-aliasing -ffunction-sections -fdata-sections
    -D_FORTIFY_SOURCE=2 -fstack-protector-strong -I"$NAT/lt/include" -I"$NAT/boost_1_90_0"
    -I"$SSL/include" -Wno-deprecated-declarations -Wno-unused-command-line-argument
    -DRTC_ENABLE_MEDIA=0 -DRTC_ENABLE_WEBSOCKET=0 -DRTC_STATIC
    -I"$NAT/rtc/data/include" -I"$NAT/rtc/data/deps/plog/include"
)
for unit in rtc_stream rtc_signaling websocket_stream; do
    "$TOOLCHAIN/bin/clang++" "${rtc_options[@]}" -c "lt/src/$unit.cpp" -o "arm/$unit.o"
done
# Link these archives after arm/*.o and before OpenSSL.
for archive in rtc/build/libdatachannel-static.a rtc/build/deps/libjuice/libjuice-static.a \
    rtc/build/deps/usrsctp/usrsctplib/libusrsctp.a; do
    test -s "$archive"
    printf '%s\n' "$NAT/$archive"
done
