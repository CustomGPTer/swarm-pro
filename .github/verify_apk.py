#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-only
# Compares a release APK with one built from this source.
# Every file inside the two APKs must match, apart from the signature
# files in META-INF/, which only the original signing key can make, and
# Android's start-up speed hints in assets/dexopt/, which the build tools
# write slightly differently on each machine. Neither holds app code.
import sys,zipfile,hashlib
def entries(path):
  with zipfile.ZipFile(path) as z:
    return {n:hashlib.sha256(z.read(n)).hexdigest() for n in z.namelist() if not n.startswith(('META-INF/','assets/dexopt/'))}
a,b=entries(sys.argv[1]),entries(sys.argv[2])
bad=sorted(n for n in set(a)|set(b) if a.get(n)!=b.get(n))
for n in bad: print('DIFFERENT:',n)
print(f'{len(a)} files compared.')
if bad: print('RESULT: the release APK does NOT match this source.'); sys.exit(1)
print('RESULT: the release APK matches this source exactly (apart from its signature and start-up speed hints).')
