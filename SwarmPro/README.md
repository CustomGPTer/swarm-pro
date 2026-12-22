# Swarm Pro 1.8.0 for Android

Swarm Pro connects to the BitTorrent network, enabled sources and selected services. It performs a local Android VPN check. A public IP lookup requires explicit confirmation. See [security and privacy](../SECURITY.md) for limits, encrypted backups and network behaviour.

The torrent engine is [libtorrent](https://www.libtorrent.org) (BSD 3-Clause) through
[libtorrent4j](https://github.com/aldenml/libtorrent4j) (MIT). Optional title translation uses Mozilla's
[Bergamot / Firefox translations](https://github.com/mozilla/translations) engine (MPL-2.0), built as
`app/src/main/jniLibs/arm64-v8a/libdhttranslate.so`, with language packs downloaded from Mozilla on request. The players use AndroidX Media3
(Apache-2.0) with the FFmpeg decoder from
[jellyfin-androidx-media](https://github.com/jellyfin/jellyfin-androidx-media) (GPL-3.0), which is why
Swarm as a whole is released under the GNU General Public License, version 3. See `LICENSE`.

[Downloads and release notes](https://github.com/CustomGPTer/swarm-pro/releases)

## What it does

- **Torrents tab**: All / Downloading / Complete, pause and resume one or all, filter, selection for
  sharing or deleting several. Add by magnet link, info-hash, the address of a `.torrent` file or a QR
  code. Magnet links and torrent files opened in other apps come to Swarm.
- **Torrent page**: progress, speed graph and piece map; Files (untick, download one first), Peers and
  Trackers tabs; per-torrent speed limits, re-check, queue up and down, Play now (downloads in order).
- **Search tab**: keyword search across the enabled sources with seeders, leechers, size and age, live
  tracker counts when opening eligible public results, sorting and filters (type: Video, Audio, Images, Books, Software, Games, Archives,
  Other; size range, age, seeders, video quality, words to leave out). Choose files before a download starts. Built-in sources are the Internet Archive and Linux
  Tracker. Add your own as a Torznab address (Jackett, Prowlarr) or the address of a site's results page.
- **DHT tab**: an optional crawler (off by default, BEP 51 sampling plus what the node hears) fetches names and file lists into a
  full-text index kept on the phone, with the same filters (each entry's type comes from its files). When
  it runs and how big the index may grow are settings.
- **Translation** (optional): Russian, Chinese and Japanese titles shown in English, translated on the
  phone; English words then find them in the DHT index.
- **Video and Music tabs**: built-in players; videos still downloading are listed first and play straight away; music carries on in the background.
- **Settings**: theme, Wi-Fi only, monthly mobile-data limit, download and upload speed sliders, DHT nodes slider, active torrent limit, connection limit, download folder,
  sort into folders, port, public trackers, encryption, seeding (ratio / stop / keep going, plus an optional time limit), VPN warning
  or block, safety checks, adult filter, IP blocklist, Auto-Shutdown, battery saver, scheduled hours,
  only while charging, crawler mode and index size.
- **Help**: a searchable Help page (top of Settings and in the side menu) explaining every tab and setting, with
  step-by-step guides for adding a website source and a Torznab / Jackett address, and what the DHT is.
- **Side menu**: search sources, RSS feeds with filters and automatic downloading, watchlist for saved
  searches (sources and the DHT index, with their filters), create a torrent, a browser that picks up torrent links, backup and restore, update check.

## Swarm Pro 1.2: private files and the vault

- **Private downloads** are kept in Swarm Pro's internal storage (not visible to the gallery, other apps or a
  computer over USB) and open only inside Swarm Pro. Copy out or Move out puts one in the gallery.
- **Vault**: Seal into vault encrypts a file (AES-256-GCM in 1 MB blocks) with a random vault key; the sealed
  copy is checked before the plain one is deleted. Sealed videos, music and pictures play inside Swarm Pro.
- **App lock**: the PIN is never stored. Argon2id (64 MB, 3 passes) turns it into the key that wraps the vault
  key, and that record is sealed by the phone's security chip (Android Keystore, StrongBox where available).
  Wrong PINs wait longer each time, even across restarts, with an optional erase after 10. Fingerprint unlock
  (strong biometrics only) releases the same key through a Keystore key that needs a match each time.
- **History and settings** (torrent list, search and play history, watchlist, feeds, search sites, resume
  files, settings) are encrypted with a key protected by Android Keystore.

The Argon2id code, wrong-PIN rules and vault layout are the same as Torus File Manager's vault.

Only download and share things you have the right to.

## Build

1. Open the folder in Android Studio (Ladybug or newer) and let Gradle sync, or run `./gradlew assembleDebug`.
2. For a signed release, put your keystore in this folder with a `keystore.properties` beside it:

   ```
   storeFile=your-release.jks
   storePassword=...
   keyAlias=...
   keyPassword=...
   ```

   then run `./gradlew assembleRelease` (output: `app/build/outputs/apk/release/app-release.apk`).
3. Keep the signing material private. Before signing an update check the previous APK using `apksigner verify -v --print-certs`. This release uses v2 only. Verify that the same schemes and certificate SHA-256 are present after signing.

Raise `versionCode` and `versionName` in `app/build.gradle.kts` for each new build.

## Tests

`./gradlew testDebugUnitTest` runs the logic tests. Add `-Pengine` to run the tests that start the real
torrent engine on a desktop (Linux x86-64), and `-Pshots=<folder>` to save pictures of each screen.

## Notes

- Only `arm64-v8a` is built. Add the matching `libtorrent4j-android-*` artifact and ABI for other phones.
- `UPDATE_REPO` in `app/build.gradle.kts` is the GitHub repository whose latest release the app checks.
- `targetSdk` is 34 on purpose: on 35 Android limits a data-sync foreground service to six hours a day.
