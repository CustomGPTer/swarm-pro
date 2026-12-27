# Swarm Pro native engine

The arm64 library in app/src/main/jniLibs is included for normal Gradle builds. It replaces the generic arm64 libtorrent4j dependency. Do not put both in the same APK. The JNI bridge version is checked before starting a transfer. Stock desktop libtorrent4j is used only in opt-in JVM tests. An x86 build using an upstream binary lacks this bridge and cannot run private transfers.

## Rebuilding

Use a Linux x86-64 host, a workspace path without spaces, a full Android NDK r29 installation, CMake 3.31.6, GNU make, Perl, Python 3, a JDK, Bash, curl, sha256sum, unzip and tar. Set ANDROID_NDK_HOME to the unzipped NDK root and run `bash native/build-arm64.sh` from SwarmPro. Rebuild the Android application with `./gradlew assembleRelease`. The script uses a new temporary directory and prints its path. Run `bash native/tests/smoke.sh` with JAVA_HOME set to a JDK for the standalone glibc callback checks. For the encrypted JNI round trip on Linux set JAVA_HOME, ANDROID_HOME (SDK 36) and GRADLE_HOME (Gradle 8.14.3 distribution), then run `bash native/tests/encrypted-disk.sh`. It uses the production page format, simulated device keys and a glibc adapter.

The bundled inputs are libtorrent4j v2.1.0-39 and the src, include and LICENSE directories of its libtorrent submodule at 24a3adf35d3e689bde700371337aad61b160bafa. The script applies the storage changes at source level. It compiles the POSIX backend and disables mmap. It fetches Boost 1.90.0 headers, OpenSSL 3.5.5 and the pinned RTC dependencies listed in rtc-build.sh. The same script links the POSIX storage implementation and the libtorrent4j Java bridge statically with these libraries. Upstream licences are in licenses.

## Secure trackers (1.9.4)

OpenSSL is built with `no-stdio`, so it cannot read a certificate file and its default list is empty. libtorrent then refuses every https tracker and web link. `swarm_trust.cpp` fixes this without file access. The app passes the certificate authorities Android trusts to `TrustedRoots.install`, and `storage-hooks.py` adds one call to `session_impl.cpp` that puts them in the session's TLS context. Certificate and host name checks stay on. If the list is missing, https is refused as before.

## Storage and verification

The adapter intercepts storage moves into private folders and verifies the encrypted copy before source removal. It routes path opens for regular torrent files and skipped pieces through the app. New internal files get a sparse length marker. Their payload resides in authenticated 16 KiB pages under secure/pieces19. Each file has an individual content key protected by a separate Android Keystore alias. The Keystore alias permits background transfers while locked. Vault sealing adds the app credential layer and removes the original through the verified deletion routine. Public downloads are intentionally ordinary files. Files from prior releases can remain in their previous format until migrated or sealed. Earlier public copies require separate review.

Test on an arm64 phone before wide distribution. Check a new install, upgrade with and without App lock, actual torrent and partial-file transfers, media playback and seeking, network loss, low space, power loss, interrupted export and erase, per-file Keystore removal and uninstall. A JVM test substitutes a test key provider. No overwrite or filesystem check establishes physical flash sanitisation.
