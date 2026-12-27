#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-only
# Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
# Forks must keep the torusapps.com credit. See NOTICE.
set -eo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
: "${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to the Linux NDK r29 root}"
export NAT="$(mktemp -d)"
echo "Native build directory $NAT"
export TOOLCHAIN="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64"
export PATH="$TOOLCHAIN/bin:$PATH"
export SWIG="$NAT/libtorrent4j-2.1.0-39/swig"
export BRIDGE="$here/swarm_disk.cpp"
export CC="clang --target=aarch64-linux-android29"
export CXX="clang++ --target=aarch64-linux-android29"
export AR=llvm-ar RANLIB=llvm-ranlib LD=ld.lld
(cd "$here/input"; sha256sum -c SHA256SUMS)
cd "$NAT"
tar -xzf "$here/input/lt-24a3adf.tar.gz"
unzip -q "$here/input/libtorrent4j-v2.1.0-39.zip"
curl -fsSL --retry 3 https://archives.boost.io/release/1.90.0/source/boost_1_90_0.tar.gz | tar -xz boost_1_90_0/boost
curl -fsSL --retry 3 https://github.com/openssl/openssl/releases/download/openssl-3.5.5/openssl-3.5.5.tar.gz | tar -xz
(
cd openssl-3.5.5
./Configure linux-aarch64 no-deprecated no-shared no-makedepend no-static-engine no-stdio no-posix-io no-ui-console no-zlib no-zlib-dynamic no-apps no-tests -fno-strict-aliasing -fvisibility=hidden -O2 -fPIC -march=armv8-a+crypto --prefix="$NAT/ssl"
make -j4 build_libs
)
mkdir -p arm
export CF="-std=c++17 -O2 -DBOOST_ASIO_NO_DEPRECATED -DBOOST_ASIO_HAS_STD_CHRONO -DBOOST_SYSTEM_USE_UTF8 -DBOOST_ASIO_ENABLE_CANCELIO -DNDEBUG -DANDROID -DTORRENT_ABI_VERSION=100 -DTORRENT_USE_LIBCRYPTO -DTORRENT_USE_OPENSSL -DTORRENT_SSL_PEERS -DTORRENT_HAVE_MMAP=0 -DTORRENT_USE_ASSERTS=0 -fPIC -fvisibility=hidden -fno-strict-aliasing -ffunction-sections -fdata-sections -D_FORTIFY_SOURCE=2 -fstack-protector-strong -I$NAT/lt/include -I$NAT/boost_1_90_0 -I$NAT/openssl-3.5.5/include -Wno-deprecated-declarations -Wno-unused-command-line-argument"
if ! test -s swarm.h; then cat > swarm.h <<'CPP'
#include <libtorrent/config.hpp>
#include <libtorrent/session.hpp>
#include <libtorrent/torrent_handle.hpp>
#include <libtorrent/alert_types.hpp>
#include <libtorrent/extensions.hpp>
#include <libtorrent/aux_/session_impl.hpp>
#include <libtorrent/aux_/torrent.hpp>
CPP
fi
if ! test -f arm/swarm.pch; then $CXX $CF -x c++-header swarm.h -o arm/swarm.pch; fi
compile_native_file() {
  local base=${1##*/} 
  local out="arm/${base%.cpp}.o"
  [ -s "$out" ] && [ "$out" -nt "$1" ] && return 0
  echo "$base"
  local flags="-include-pch arm/swarm.pch"
  case $base in copy_file.cpp|drive_info.cpp|http_parser.cpp|stat.cpp) flags="";; libtorrent_jni.cpp) flags="-I$SWIG";; esac
  $CXX $CF $flags -c "$1" -o "$out" >"$out.log" 2>&1 || { echo "failed $base"; head -12 "$out.log"; return 1; }
}
export -f compile_native_file
python3 "$here/storage-hooks.py"
for i in posix_part_file posix_storage storage_utils; do
 $CXX $CF -c $i.cpp -o arm/$i.o
done
$CXX $CF -c "$BRIDGE" -o arm/swarm_disk.o 
$CXX $CF -c "$here/swarm_trust.cpp" -o arm/swarm_trust.o
$CXX $CF -c session_impl.cpp -o arm/session_impl.o
test "$(grep -c 'swarm_trust(m_ssl_ctx.native_handle())' session_impl.cpp)" = 1
test "$(grep -c 'swarm_open(fn.c_str()' posix_storage.cpp)" = 2
test "$(grep -c 'swarm_open(fn.c_str()' posix_part_file.cpp)" = 2
test "$(grep -c 'swarm_unlink_part(p.c_str())' posix_part_file.cpp)" = 1
printf '%s\n' "$SWIG/libtorrent_jni.cpp" lt/src/*.cpp lt/src/kademlia/*.cpp lt/src/ed25519/*.cpp | grep -vE '/(storage_utils|mmap_storage|mmap_disk_io|mmap|posix_storage|posix_part_file|session_impl|rtc_stream|rtc_signaling|websocket_stream)\.cpp' | xargs -n1 -P3 bash -c 'compile_native_file "$1"' --
echo '#include <boost/json/src.hpp>' > json.cpp
$CXX $CF -c json.cpp -o arm/json.o
bash "$here/rtc-build.sh"
out="$here/../app/src/main/jniLibs/arm64-v8a"
mkdir -p "$out"
$CXX -shared -static-libstdc++ -Wl,--error-limit=0,--gc-sections,-z,max-page-size=16384,-z,relro,-z,now,--no-undefined,--build-id=sha1,-soname,libtorrent4j.so -Wl,-s -o "$out/libtorrent4j.so" arm/*.o rtc/build/libdatachannel-static.a rtc/build/deps/libjuice/libjuice-static.a rtc/build/deps/usrsctp/usrsctplib/libusrsctp.a openssl-3.5.5/{libssl.a,libcrypto.a} -llog -ldl -latomic
sha256sum "$out/libtorrent4j.so"
echo "Done. Intermediate files remain in $NAT."
