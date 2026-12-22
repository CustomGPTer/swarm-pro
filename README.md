<p align="center"><img src="screens/swarm-pro-icon.svg" width="96" height="96" alt="Swarm Pro icon"></p>

<h1 align="center">Swarm Pro</h1>

<p align="center"><b>Swarm with a VPN safety net, app lock and casting.</b><br>A free Android app. No adverts, no tracking.</p>

<p align="center"><a href="https://torusapps.com/swarm-pro/"><b>Download Swarm Pro APK</b></a> &nbsp;·&nbsp; <a href="https://torusapps.com/apps/">All Torus apps</a> &nbsp;·&nbsp; <a href="https://torusapps.com/privacy/">Privacy policy</a></p>

<p align="center"><img src="screens/swarm-pro-1.webp" width="220" alt="Swarm Pro screen 1"> <img src="screens/swarm-pro-2.webp" width="220" alt="Swarm Pro screen 2"> <img src="screens/swarm-pro-3.webp" width="220" alt="Swarm Pro screen 3"></p>

## Open source

Swarm Pro is free and open source under the [GNU GPL version 3](LICENSE), with the additional terms in [NOTICE](NOTICE). Anyone can read the code, check what it does and build it themselves.

- **Source code:** the [`SwarmPro/`](SwarmPro/) folder.
- **How it is secured:** [SECURITY.md](SECURITY.md) explains what it protects against and how.
- **Every release is checked:** the [Verify release](../../actions/workflows/verify.yml) workflow builds Swarm Pro from this code and confirms the published APK matches it file for file, apart from its signature and Android's start-up speed hints (`assets/dexopt/`), which the build tools write slightly differently on each machine. Neither holds app code.
- **Forks are welcome,** but they must keep the credit "Based on Swarm Pro by Jonathan Jackson – torusapps.com" in their About screen, use their own name and icon, and stay under GPL-3.0.
- **Questions and ideas:** [Torus Apps community](https://github.com/CustomGPTer/torus-community/discussions).

### Build it yourself

JDK 21 and the Android SDK (platform 36, build tools 35.0.0):

```
cd SwarmPro
echo "sdk.dir=/path/to/android-sdk" > local.properties
./gradlew assembleRelease
python3 ../.github/verify_apk.py SwarmPro.apk app/build/outputs/apk/release/app-release-unsigned.apk
```

Without a `keystore.properties` file the build is left unsigned. The last line compares your build with an APK downloaded from torusapps.com or the Releases page.

## About Swarm Pro

Everything in Swarm, plus a pause on every download and seed if your VPN drops, lock to the VPN, app lock, a player for every video type, casting to a TV, health checks for your sources, a second set of speed limits and stats.

### Only in Swarm Pro

- **Automatic VPN protection** warns when no VPN is in use. After a VPN has been detected, supported connections bind to it and pause on loss, including after restart. You can explicitly confirm a direct connection in Automatic mode. Strict mode requires a VPN.
- **Local detection** relies on the Android network available to Swarm Pro. Check your VPN provider and split-tunnel settings. An Android VPN indicator cannot prove anonymity. An optional public IP lookup contacts ipinfo.io only after confirmation.
- **Background transfers** can continue after you close the interface. Exit offers a separate stop action. Eligible unfinished downloads can resume after a device restart where Android permits.
- **Search privacy** keeps the optional DHT crawler off on new installations. Live public tracker counts are requested only for eligible public results you open. HTTPS is required for custom search sites and feeds.
- **Manual encrypted backups** use a separate password. They include app records and may contain source API keys. They exclude downloaded files, vault contents, lock credentials, proxy settings and VPN policy.
- **App lock:** Optional. A PIN, a password or your fingerprint to open Swarm Pro, with Argon2id for the main secret and hardware protection where available. Wrong tries wait longer each time, with an optional erase after 10. A strength meter shows how long a new PIN or password would hold, and an optional fingerprint step asks for your fingerprint or screen lock before each try.
- **Vault:** With the app lock on, each finished private download is sealed into the vault by itself, even while Swarm Pro is locked, encrypted with a key only your PIN, password or fingerprint opens. A sealed file can't seed, so you can let it seed first, or switch this off, in Settings. Sealed videos, music and pictures play inside Swarm Pro. Press and hold in the vault to pick many files at once, then delete them for good, move them out to your gallery, sort them into vault folders or share them.
- **Private picture viewer:** Pictures open inside Swarm Pro only: pinch or double-tap to zoom, swipe to the next one. Previews are kept in memory only and wiped the moment Swarm Pro locks, and with the app lock on, screenshots are blocked. A Pictures screen in the menu shows every picture you downloaded.
- **SOCKS5 proxy:** Optional. For VPN services that give you a proxy address rather than an app.
- **Nothing shouted to your Wi-Fi:** Local discovery and router port opening are off unless you turn them on for home Wi-Fi.
- **Health dots for your sources:** Green, amber or red for every search source. Dead ones are left out of searches until they work again.
- **Second speed limits:** Optional. Slow in the day, full speed overnight, or switch with one tap on the Torrents tab.
- **Storage guard, duplicates and a watch folder:** Pauses before the phone fills up, says when you've downloaded something before, and adds .torrent files saved in a folder by themselves.
- **Drag to reorder the queue:** Put the one you want first at the top of the Downloading tab.
- **Plays every video type:** Two players built in. Common types open in the main one; WMV, RMVB, VOB, MPEG, M2TS, DivX, OGM, MXF and unusual picture or sound formats switch by themselves to the all-formats player. Both run inside Swarm Pro, with a separate confirmation for sharing private content.
- **Cast to TV:** Cast to a verified local receiver on compatible Wi-Fi. Casting is blocked under a VPN or proxy. Locking closes access to the stream.
- **Album covers and stats:** Covers in the Music tab, and your totals, ratio and a 12-month chart.

### Finding

- **Search built in:** The Internet Archive and Linux Tracker out of the box, with your own Torznab or Jackett sources if you add them.
- **Your sources in a file:** Save the search sources you've added to a CSV file and load it on a new install or another phone, so you never type them in twice. It opens in any spreadsheet, and the same file works in Swarm.
- **The DHT tab:** Swarm Pro quietly learns which torrents exist on the DHT network and builds a searchable index on your phone.
- **Filters:** Video, Audio, Images, Books, Software, Games or Archives, plus size, age, seeders, video quality and words to leave out, on both Search and the DHT tab.
- **English titles:** Russian, Chinese and Japanese names shown in English, translated on your phone.
- **Magnets, files and QR codes:** Open a magnet link or a .torrent file from anywhere, or scan one.

### Downloading

- **A full torrent client:** Choose files before you start, set the order, pause and resume, limit speed and connections, seed to a ratio or for a set time.
- **Find and change files fast:** Filter a torrent's files by status and type, search them, and sort by name, size or % downloaded. Download all or Skip all change the files showing; Select picks them by hand.
- **Wi-Fi only if you like:** Nothing downloaded or uploaded on mobile data unless you say so, with an optional monthly data limit.
- **Keeps going:** Downloads carry on in the background, with a home-screen widget.

### Playing

- **Private until you share:** Downloads stay in Swarm Pro's own storage, out of your gallery, other apps and USB, and open only inside Swarm Pro until you copy or move one out. Your torrent list, history and settings are stored encrypted. Delete leaves nothing behind.
- **Play while downloading:** A built-in player with subtitles, audio-track choice, speed and picture-in-picture.

## Download the Swarm Pro APK

- **Official download:** [torusapps.com/swarm-pro](https://torusapps.com/swarm-pro/), where you confirm you have read the note above before the APK downloads.
- **Needs:** Android 10 or later. **Works on:** phones, tablets, foldables.
- **Updates:** the free [Torus Apps](https://torusapps.com/torusapps/) app installs every Torus app and keeps them up to date.

## Privacy

| Adverts | Trackers | Internet access |
| :---: | :---: | :---: |
| None | None | Yes |

Full details: [privacy policy](https://torusapps.com/privacy/) and [terms of use](https://torusapps.com/terms/).

---

Swarm Pro is developed by Jonathan Jackson, is open source under GPL-3.0, and is one of the free Android apps at [Torus Apps](https://torusapps.com/), all with no adverts and no tracking. Questions: [hello@torusapps.com](mailto:hello@torusapps.com).

If it's useful to you, you can [buy me a coffee](https://torusapps.com/coffee?from=github). Even one helps, and nothing is ever locked.
