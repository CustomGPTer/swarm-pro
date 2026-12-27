# Swarm Pro 1.9.5 for Android

Swarm Pro by Jonathan Jackson – torusapps.com is a BitTorrent client for ARM64 devices running Android 10 or later. The Android application ID is `uk.jj.swarmpro`. See [security and privacy](../SECURITY.md) for storage, sharing, erasure and network limits.

[Downloads and release notes](https://github.com/CustomGPTer/swarm-pro/releases)


## Trackers and web links in 1.9.4

Swarm Pro uses every tracker and web link in a .torrent file. Earlier versions kept only the file list, so private torrents could not start. Transfers you already have get theirs back from the saved copy of the file. Paused ones stay paused.

- **Secure trackers** (`https://`) are checked against the certificate authorities Android trusts. A server that fails the check is refused.
- **Your private tracker key stays with you.** Share, Copy magnet link and QR codes leave trackers and web links out for a private torrent, and leave out any address that may hold a key for other torrents. Backups do the same. The .torrent file itself still holds the key, because the tracker needs it.
- **Web links to your home network are ignored,** however the address is written and wherever a link redirects.
- A magnet from an earlier version that never got its file list can be set up again with **Review older downloads**.

## Private storage

Downloads, partial pieces and newly created torrents stay inside Swarm Pro. **Create and seed** makes a private encrypted copy of the selected content, so make sure you have room for the copy. The original stays where it was. Choose **Copy .torrent out to Downloads** to save a public copy of the metadata.

A watch folder must already exist. Swarm Pro reads .torrent files without changing or removing them. The originals remain visible there. Settings offers **Review shared storage** to check earlier folders and clear empty standard Swarm Pro folders. Hidden files count as contents. Previous public transfers stay paused until you choose **Copy inside** under **Review older downloads**. Original files remain in place. Review them separately after verifying the copy. Resume to recheck and fetch any missing pieces.

## Private downloads and the vault

- **First launch** requires a PIN or password on new installations. Upgrades retain the previous App lock choice. App lock uses Argon2id and Android Keystore, with optional strong biometric unlock. Hardware protection depends on the device. There is no recovery code. To turn the lock off, empty the vault, verify your identity and confirm.
- **New private downloads** are encrypted as they arrive. Private storage is required for all new downloads. The custom ARM64 library routes payloads and skipped-file pieces into authenticated 16 KiB pages with a separate Keystore-protected key for each file. Names and sizes can still exist in app storage. Older downloads may remain in their previous format until migrated or sealed. Check Settings for older USB-visible or public downloads.
- **Background transfers** can continue while locked. BitTorrent can upload file contents to peers during a download or while seeding. Peers and trackers can observe the connecting IP address and torrent identifiers.
- **Vault sealing** adds App lock protection to completed private downloads. New items use separate Keystore entries and authenticated 1 MiB records. Older vault items may use a shared key. The default is to try sealing at completion. You can defer it until seeding ends or seal manually. Playback, low storage and cleanup failures can delay removal of the original. Check the vault and any warnings. A file cannot seed from the vault.
- **Sharing and playback** use built-in players and a picture viewer. A vault share grants temporary read access for up to 30 minutes. Locking ends access early. Recipients can keep data already read. Casting uses unencrypted local HTTP over Wi-Fi and is blocked under a VPN or proxy. Earlier public downloads and explicit exports are ordinary files.

## Deletion and recovery

Removing a torrent keeps the downloaded files unless **And downloaded files** is selected. Held transfers cannot delete files through a stale public path. Separate vault items, backups and exported copies can remain. For new protected files the app deletes the individual Keystore entry and checks the result. Older formats can require a best-effort overwrite. Check reported failures.

In Settings, **Erase all private data** requires two confirmations including typing `ERASE`, followed by fresh authentication when App lock is on. The optional **Erase after 10 wrong tries** starts the same cleanup after ten consecutive wrong credentials. The app blocks transfers during cleanup and retries interrupted work on launch. If prompted, close and reopen to finish browser cleanup. Wait for **Private data erased** and acknowledge it.

Private erase covers private downloads, the vault, private torrent records, private history, sources, feeds, credentials and most settings. It resets App lock and preserves network restrictions. Public files, some public torrent records and the public DHT index can remain. Normal uninstall with app data removal clears app-private storage. Neither operation removes copies held by other apps, backup providers or peers, or proves physical flash sanitisation. Review hidden fragments from older interrupted exports separately.

## Other features

- **Torrents** supports magnets, info-hashes, torrent files, QR codes, file selection, queue order, speed limits, rechecks, playback during transfer and seeding rules.
- **Search** covers the Internet Archive, Linux Tracker and configured HTTPS sources. Opening eligible public results may contact trackers for live counts. The optional DHT crawler is off on new installations. On-device translation uses optional Russian, Chinese and Japanese language packs.
- **Network controls** include Automatic and Strict VPN modes, an optional SOCKS5 proxy, Wi-Fi restrictions, a mobile-data limit and scheduling. A public IP check requires confirmation and only tests that web request.
- **Automation** includes RSS filters, watchlists, a watch folder and background transfers. The side menu also offers torrent creation, a browser, update checks and searchable Help.
- **Encrypted backups** use a separate password and may contain API keys and torrent links. They exclude downloaded files, vault contents, App lock credentials, proxy settings and VPN policy. CSV export is limited to eligible public sources without API keys.

Only download and share things you have the right to.

## Build

Use JDK 21 with Android SDK platform 36 and build tools 35.0.0. The app targets API 34 and requires API 29 or later. From this directory, set `sdk.dir` in `local.properties` or configure the SDK in Android Studio.

1. Run `./gradlew assembleDebug` for a debug build or `./gradlew assembleRelease` for an unsigned release without signing credentials.
2. To sign locally, place a private `keystore.properties` file in this directory and set the following values.

   ```properties
   storeFile=your-release.jks
   storePassword=...
   keyAlias=...
   keyPassword=...
   ```

3. Run `./gradlew assembleRelease`. The signed APK is written to `app/build/outputs/apk/release/app-release.apk`. Keep all signing material private. Before distributing an update, compare the signing certificate SHA-256 and signature schemes with a trusted previous APK using `apksigner verify -v --print-certs`. The release configuration enables v2 signing only.

### Native code

Gradle packages the bundled `app/src/main/jniLibs/arm64-v8a/libtorrent4j.so`. This is a custom build of [libtorrent](https://www.libtorrent.org) through [libtorrent4j](https://github.com/aldenml/libtorrent4j) with private storage support. Follow [native/BUILD.md](native/BUILD.md) to rebuild it. The generic Android artifact lacks the private storage bridge. The `-Pemu` x86-64 build is intended for screen checks and cannot exercise private transfers.

The native engine’s [third-party notices](app/src/main/assets/native-notices.txt) are also accessible under **About and backup → Open source licences → Native torrent engine**. The separate `libdhttranslate.so` library uses [Bergamot / Firefox translations](https://github.com/mozilla/translations). Playback uses AndroidX Media3 with the [Jellyfin FFmpeg decoder](https://github.com/jellyfin/jellyfin-androidx-media) and LibVLC. See [LICENSE](LICENSE) and [NOTICE](../NOTICE) for Swarm Pro’s terms.

## Tests

Run `./gradlew testDebugUnitTest` for JVM and Robolectric tests. Add `-Pengine` for desktop engine tests on Linux x86-64 and `-Pshots=<folder>` to save screenshots where supported. See [native/BUILD.md](native/BUILD.md) for the native callback checks and recommended device tests. JVM tests use substitute keys or the desktop engine. Verify the actual transfer, playback, Keystore, cleanup and uninstall paths on an ARM64 Android device.
