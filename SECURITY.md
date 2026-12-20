# Swarm Pro security

A torrent app handles what you download and who can see you doing it. This page explains how Swarm Pro protects both, in plain terms.

## What Swarm Pro protects against

- **Your address showing when your VPN drops.** Swarm Pro watches the VPN. If it disconnects, downloads and seeding can pause straight away, and with the strict setting nothing connects at all until the VPN is back (`engine/NetGuard.kt`, `engine/Engine.kt`).
- **Someone picking up your phone.** An app lock with a PIN or password, and an optional fingerprint, protects the app (`AppLock`, `secure/`).
- **Someone copying your downloads or history.** With the lock on, finished downloads are sealed into an encrypted vault inside the app, and your history and settings are encrypted (`secure/Vault.kt`, `AutoSeal.kt`).
- **Leaks through the system.** Vault and player screens are hidden from screenshots and the recent-apps preview.

It does not protect against a phone that is already compromised, or against what a VPN provider or tracker can see.

## How the vault is protected

1. Vault files, history and settings are encrypted with AES-256-GCM.
2. The vault key is wrapped with a key derived from your PIN or password using Argon2id, and with a key held in Android Keystore, which cannot be exported.
3. Previews of pictures and video are kept in memory only, not written out as files.

## Network and permissions

Swarm Pro needs internet access to download and seed torrents. It has no adverts, no trackers and no analytics. The search sources you add are only contacted when you search. Casting uses Google's Cast library; it only runs when you cast.

## Check the APK matches this code

Every release is checked automatically: the **Verify release** workflow builds Swarm Pro from this source and compares every file inside the published APK with its own build. The only files allowed to differ are the signature files, which only the original signing key can make, and Android's start-up speed hints (`assets/dexopt/`), which the build tools write slightly differently on each machine. Neither holds app code. You can run the same check yourself with `.github/verify_apk.py`.

## Reporting a problem

If you find a security problem, please email **hello@torusapps.com** with "Swarm Pro security" in the subject, rather than opening a public issue. Reports are read by the developer, and confirmed issues are fixed and credited (with your permission) on torusapps.com.
