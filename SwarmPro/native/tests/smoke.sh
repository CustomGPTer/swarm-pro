#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-only
# Swarm Pro – Copyright (C) 2026 Jonathan Jackson – torusapps.com
# Forks must keep the torusapps.com credit. See NOTICE.
#
# Run on Linux with glibc, g++ (C++17), Python 3, coreutils and a desktop JDK.
# Example: JAVA_HOME=/path/to/jdk ./native/tests/smoke.sh
# This exercises the real bridge callbacks against a deterministic Java fixture.
# Android Bionic, Keystore and the torrent engine still require device testing.
set -euo pipefail
umask 077
HERE=$(cd "$(dirname "$0")" && pwd)
SOURCE=$(realpath "${1:-$HERE/../swarm_disk.cpp}")
J=${JAVA_HOME:-$(dirname "$(dirname "$(readlink -f "$(command -v javac)")")")}
WORK=$(mktemp -d "${TMPDIR:-/tmp}/swarmjni-XXXXXXXX")
trap 'rm -rf -- "$WORK"' EXIT
cd "$WORK"
# Only the platform-specific ABI shims change in this temporary build.
python3 - "$SOURCE" "$HERE/compat.inc" <<'PY'
from pathlib import Path
import sys
s=Path(sys.argv[1]).read_text(encoding="utf-8")
s=s.replace("fpos_t","int64_t")
s=s.replace("AttachCurrentThread(&e,","AttachCurrentThread(reinterpret_cast<void**>(&e),")
s=s.replace("funopen(s,", "compat_funopen(s,")
pos=s.index('extern "C" JNIEXPORT')
s=s[:pos]+Path(sys.argv[2]).read_text(encoding="utf-8")+s[pos:]
Path("bridge.inc").write_text(s, encoding="utf-8")
PY
"$J/bin/javac" -encoding UTF-8 -d . "$HERE/PrivateDisk.java"
g++ -O2 -std=c++17 -pthread -fPIC -shared -I"$J/include" -I"$J/include/linux" -I. "$HERE/check.cpp" -o libcheck.so
timeout 60s "$J/bin/java" -Xcheck:jni -Xmx80m -Djava.library.path=. -cp . uk.jj.swarm.secure.PrivateDisk
