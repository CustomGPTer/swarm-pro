# Swarm Pro security

A torrent app handles what you download and who can see you doing it. This page explains how Swarm Pro protects both, in plain terms.

## Network protection in 1.8.0

Automatic mode warns people using an ordinary internet connection. Once Swarm Pro sees a VPN it remembers the requirement, including across launches. Automatic mode allows a deliberate override with a warning. Strict mode requires the VPN. Changing or losing a route invalidates pending work, closes active app-managed connections and pauses the native session until a usable route is available. An unusable proxy blocks traffic that depends on it.

Swarm Pro checks Android’s active network locally. A firewall can occupy the VPN slot and a provider may exclude this app or particular destinations. Android's VPN indicator alone cannot establish which public address every peer sees. Check provider settings and consider Android’s always-on VPN with blocking outside the VPN. A manual public IP check discloses the outgoing web address to ipinfo.io after confirmation. It cannot verify peer, DNS or UDP routes.

Peers and trackers can observe a connecting address and torrent identifiers. Live counts for a public search result may contact trackers when the result is opened. The optional crawler contacts DHT peers. Custom search sources and feeds require HTTPS. The app can also contact update and language-pack servers, user-selected websites and configured services. Google Cast uses the Google SDK and a local HTTP stream on compatible Wi-Fi. Casting stays unavailable with a VPN or proxy. Trusted Wi-Fi discovery and router port mapping expire on connection change.

## Local records and sharing

App settings use Android Keystore. Protection may be software-backed. Unreadable settings block network access and require recovery. A PIN or password protects the optional vault with Argon2id. The vault encrypts private files, and hardware protection is reported only when confirmed. Auto-seal applies to completed private downloads according to the selected seeding option. Incomplete or unsealed files have app storage protection only. Clearing app data or losing the phone’s keys can destroy access.

An app lock protects the interface while downloads can continue. Sensitive exports and changes require fresh authentication when the lock is on. Locking revokes access to temporary vault shares and interrupts private playback. Recipients may retain data already received. Manual encrypted backups use a separate password and can contain API keys, torrent links and feeds. Vault files and downloaded data are excluded. Backups do not replace VPN, proxy or lock settings. Imported legacy sources start disabled.

## Background transfers

Closing the interface leaves eligible transfers running in a foreground service. The explicit stop action suppresses automatic restarts until the next manual launch. Boot recovery respects user pauses and current restrictions. Android or the phone manufacturer can still stop the service or require the user to reopen the app.

## Check the APK matches this code

The **Verify release** workflow builds Swarm Pro from this source and compares every file inside the published APK with its own build. The only files allowed to differ are the signature files, which only the original signing key can make, and Android's start-up speed hints (`assets/dexopt/`), which the build tools write slightly differently on each machine. Neither holds app code. You can run the same check yourself with `.github/verify_apk.py`.

## Reporting a problem

If you find a security problem, please email **hello@torusapps.com** with "Swarm Pro security" in the subject, rather than opening a public issue. Reports are read by the developer, and confirmed issues are fixed and credited (with your permission) on torusapps.com.
