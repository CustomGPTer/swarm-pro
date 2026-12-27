<p align="center"><img src="screens/swarm-pro-icon.svg" width="96" height="96" alt="Swarm Pro icon"></p>

<h1 align="center">Swarm Pro</h1>

<p align="center"><b>BitTorrent for Android with VPN controls, App lock and casting.</b><br>Free, with no adverts or advertising trackers.</p>

<p align="center"><a href="https://torusapps.com/swarm-pro/"><b>Download Swarm Pro APK</b></a> &nbsp;·&nbsp; <a href="https://torusapps.com/apps/">All Torus apps</a> &nbsp;·&nbsp; <a href="https://torusapps.com/privacy/">Privacy policy</a></p>

<p align="center"><img src="screens/swarm-pro-1.webp" width="220" alt="Swarm Pro screen 1"> <img src="screens/swarm-pro-2.webp" width="220" alt="Swarm Pro screen 2"> <img src="screens/swarm-pro-3.webp" width="220" alt="Swarm Pro screen 3"></p>

## Trackers and web links in 1.9.4

Swarm Pro uses every tracker and web link in a .torrent file. Earlier versions kept only the file list, so private torrents could not start. Transfers you already have get theirs back from the saved copy of the file. Paused ones stay paused.

- **Secure trackers** (`https://`) are checked against the certificate authorities Android trusts. A server that fails the check is refused.
- **Your private tracker key stays with you.** Share, Copy magnet link and QR codes leave trackers and web links out for a private torrent, and leave out any address that may hold a key for other torrents. Backups do the same. The .torrent file itself still holds the key, because the tracker needs it.
- **Web links to your home network are ignored,** however the address is written and wherever a link redirects.
- A magnet from an earlier version that never got its file list can be set up again with **Review older downloads**.

## Private storage

Downloads, partial pieces and newly created torrents stay inside Swarm Pro. **Create and seed** makes a private encrypted copy of the selected content, so make sure you have room for the copy. The original stays where it was. Choose **Copy .torrent out to Downloads** to save a public copy of the metadata.

A watch folder must already exist. Swarm Pro reads .torrent files without changing or removing them. The originals remain visible there. Settings offers **Review shared storage** to check earlier folders and clear empty standard Swarm Pro folders. Hidden files count as contents. Previous public transfers stay paused until you choose **Copy inside** under **Review older downloads**. Original files remain in place. Review them separately after verifying the copy. Resume to recheck and fetch any missing pieces.

## Open source

Swarm Pro is free and open source under the [GNU GPL version 3](LICENSE), with the additional terms in [NOTICE](NOTICE). Anyone can read the code, check what it does and build it themselves.

- [Android source and build instructions](SwarmPro/) include the [native torrent storage backend](SwarmPro/native/BUILD.md).
- [Security and privacy](SECURITY.md) explains how private storage, deletion and networking work.
- **Every release is checked:** the [Verify release](../../actions/workflows/verify.yml) workflow builds Swarm Pro from this code and confirms the published APK matches it file for file, apart from its signature and Android's start-up speed hints (`assets/dexopt/`), which the build tools write slightly differently on each machine. Neither holds app code.
- **Forks are welcome,** but they must keep the credit "Based on Swarm Pro by Jonathan Jackson – torusapps.com" in their About screen, use their own name and icon, and stay under GPL-3.0.
- Join the [Torus Apps community](https://github.com/CustomGPTer/torus-community/discussions) for questions and ideas.

### Build it yourself

Use JDK 21 and the Android SDK with platform 36 and build tools 35.0.0. From the repository root, run the following commands after substituting your SDK path.

```
cd SwarmPro
echo "sdk.dir=/path/to/android-sdk" > local.properties
./gradlew assembleRelease
```

Without a `keystore.properties` file the build is unsigned. Gradle packages the bundled ARM64 native libraries. See the [native build notes](SwarmPro/native/BUILD.md) to rebuild the torrent engine from source.

## About Swarm Pro

Swarm Pro 1.9.5 is an Android BitTorrent client with VPN controls, encrypted private downloads, a vault, built-in media players and casting.

### What stays on your phone

**All new downloads stay inside Swarm Pro.** An older setting or restored backup cannot switch downloads to public storage. The ARM64 app encrypts new private file contents as they arrive, including incomplete pieces. They stay in app storage, outside the normal gallery. Older downloads may still be in their original format or location. Check Settings for migration options.

**BitTorrent can upload pieces while you download**, even with App lock on. Peers can receive file contents and see a connecting IP address. Storage encryption does not stop this. Earlier public downloads, exported files and saved backups can remain after uninstall. Sharing gives another app access and casting sends video over local Wi-Fi.

### Deleting files

- Removing a torrent leaves downloaded files in place by default. Choose **And downloaded files** to delete its tracked files, except held older transfers, which require separate review. Sealed vault items are separate.
- In Settings, **Erase all private data** stops transfers and removes private downloads, vault items, history, saved credentials and most settings. Review the warning, type `ERASE` and verify your identity if App lock is on. Follow any restart prompt and wait for **Private data erased**.
- A normal uninstall that removes app data also removes app-private storage. Neither uninstall nor private erase recalls copies outside the app or guarantees that every physical flash cell has been wiped. See [what deletion covers](SECURITY.md#deleting-files-and-uninstalling).

### Only in Swarm Pro

- **Automatic VPN protection** warns when no VPN is in use. After a VPN has been detected, supported connections bind to it and pause on loss, including after restart. You can explicitly confirm a direct connection in Automatic mode. Strict mode requires a VPN.
- **Local detection** relies on the Android network available to Swarm Pro. Check your VPN provider and split-tunnel settings. An Android VPN indicator cannot prove anonymity. An optional public IP lookup contacts ipinfo.io only after confirmation.
- **Background transfers** can continue after you close the interface. Exit offers a separate stop action. Eligible unfinished downloads can resume after a device restart where Android permits.
- **Search privacy** keeps the optional DHT crawler off on new installations. Live public tracker counts are requested only for eligible public results you open. HTTPS is required for custom search sites and feeds.
- **Manual encrypted backups** use a separate password. They include app records and may contain source API keys. They exclude downloaded files, vault contents, lock credentials, proxy settings and VPN policy.
- **App lock** requires a PIN or password during first setup on new installations. Updates preserve your previous choice. Strong biometric unlock is optional. You can disable App lock after verifying your identity and emptying the vault. Delays start after four wrong attempts. You can opt into private erase after ten consecutive wrong attempts.
- **Vault** adds App lock protection to finished private files. By default, Swarm Pro tries to seal them when the download finishes, even while locked. Playback or low space can delay sealing. You can wait until seeding ends or seal manually. A sealed item cannot seed from the vault. Check for pending cleanup before assuming the original has gone.
- **Private picture viewer** opens pictures inside Swarm Pro. Pinch or double-tap to zoom, then swipe to the next one. Locking closes the viewer and clears the app’s previews.
- **SOCKS5 proxy** supports services that supply a proxy address.
- **Local discovery and router port mapping** are off by default. You can enable them on trusted Wi-Fi.
- **Source health** uses green, amber or red indicators to help you spot search sources that are unavailable.
- **Alternative speed limits** let you schedule slower daytime transfers or switch from the Torrents tab.
- **Storage and queue controls** include low-space pauses, duplicate warnings and a watch folder for .torrent files.
- **Drag to reorder** on the Downloading tab to put the torrent you want first.
- **Built-in players** use Media3 and VLC for a range of formats. Format support varies by device and storage type.
- **Cast to TV** sends video over unencrypted local HTTP to a compatible receiver. Use trusted Wi-Fi. Casting is blocked under a VPN or proxy. Locking stops access to the stream, though the receiver may retain buffered video.
- **Music and statistics** include album covers, transfer totals, ratio and a 12-month chart.

### Finding

- **Built-in search** covers the Internet Archive and Linux Tracker. Add your own HTTPS sources, including Torznab or Jackett.
- **CSV export** saves eligible public search sources without API keys. Treat the exported file as public.
- **The optional DHT crawler** builds a searchable index on your phone. It is off by default on new installations.
- **Filters** narrow searches by file type, size, age, seeders, video quality and words to exclude.
- **On-device translation** uses optional language packs for Russian, Chinese and Japanese titles.
- **Add torrents** from magnet links, .torrent files or QR codes.

### Downloading

- **Torrent controls** let you choose files, set their order, pause and resume, limit speed and connections, and seed to a ratio or for a set time.
- **File filters** help you find files by status, type or name and change download priorities.
- **Wi-Fi only** and an optional monthly mobile data limit help manage network use.
- **Background downloads** can continue while you use other apps. A home-screen widget shows progress.

### Playing

- **Play while downloading** supports subtitles, audio-track selection, playback speed and picture-in-picture for compatible files.

## Download the Swarm Pro APK

- Get the [official APK from Torus Apps](https://torusapps.com/swarm-pro/).
- The release supports ARM64 devices running Android 10 or later.
- The free [Torus Apps](https://torusapps.com/torusapps/) app can install updates.

## Privacy

| Adverts | Advertising trackers | Internet access |
| :---: | :---: | :---: |
| None | None | Yes |

Read the [privacy policy](https://torusapps.com/privacy/) and [terms of use](https://torusapps.com/terms/).

---

Jonathan Jackson develops Swarm Pro, one of the free Android apps at [Torus Apps](https://torusapps.com/). Contact [hello@torusapps.com](mailto:hello@torusapps.com).

If it’s useful to you, you can [buy me a coffee](https://torusapps.com/coffee?from=github).
