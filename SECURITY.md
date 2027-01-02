# Swarm Pro security and privacy

Swarm Pro 1.9.9 protects new private downloads on the phone. BitTorrent still allows other peers to receive pieces while a download is in progress or seeding. A VPN can change the address peers see, but peers still receive the data you send.

## Trackers and web links

Swarm Pro uses every tracker and web link in a .torrent file. Transfers already in your list pick theirs up from the saved copy of the file, and paused ones stay paused.

- **Secure trackers** (`https://`) are checked against the certificate authorities Android trusts. A server that fails the check is refused.
- **Your private tracker key stays with you.** Share, Copy magnet link and QR codes leave trackers and web links out for a private torrent, and leave out any address that may hold a key for other torrents. Backups do the same. The .torrent file itself still holds the key, because the tracker needs it.
- **Web links to your home network are ignored,** however the address is written and wherever a link redirects.
- A magnet from an earlier version that never got its file list can be set up again with **Review older downloads**.

## Private storage

Downloads, partial pieces and newly created torrents stay inside Swarm Pro. **Create and seed** makes a private encrypted copy of the selected content, so make sure you have room for the copy. The original stays where it was. Choose **Copy .torrent out to Downloads** to save a public copy of the metadata.

A watch folder must already exist. Swarm Pro reads .torrent files without changing or removing them. The originals remain visible there. Settings offers **Review shared storage** to check earlier folders and clear empty standard Swarm Pro folders. Hidden files count as contents. Previous public transfers stay paused until you choose **Copy inside** under **Review older downloads**. Original files remain in place. Review them separately after verifying the copy. Resume to recheck and fetch any missing pieces.

## Private storage and App lock

**All new downloads stay inside Swarm Pro.** An older setting or restored backup cannot switch downloads to public storage. The ARM64 release encrypts the contents of new internal downloads as they arrive, including incomplete files and the torrent engine’s skipped-file pieces. The engine stores authenticated 16 KiB pages with AES-256-GCM. Each file has its own content key protected by a separate Android Keystore entry. Hardware protection depends on the phone. File names and sizes can still exist inside app storage.

**App lock** requires a PIN or password during first setup on new installations. Upgrades preserve your previous lock choice. The interface locks five seconds after the app goes out of sight. The torrent engine can still use the storage keys for background transfers. Enabling the lock also protects private history and restricts access to the vault. To disable it, empty the vault, verify your identity and confirm the warning.

The lock uses Argon2id and Android Keystore. There is no recovery code. Strong biometric unlock is optional. The separate **Fingerprint step on unlock** requires Android authentication before a PIN or password attempt. Changing or removing the phone’s screen lock can invalidate that step’s key and make the vault inaccessible. Delays begin after four wrong attempts. **Erase after 10 wrong tries** is optional and starts the private erase procedure after ten consecutive wrong PIN or password attempts.

**What locking clears.** When App lock locks, Swarm Pro wipes the vault key and every copy of it from memory, closes any vault video, blanks the names it read from the vault and writes over the memory the players used. This runs in the few seconds after locking. Keys that protect downloads still in progress stay available so transfers can continue. Android itself can briefly hold data while it plays or shows something, and an app cannot clear memory that belongs to Android.

**Vault sealing** adds protection tied to App lock. New vault items have separate Keystore entries. The default is to try sealing completed private downloads, even while locked. Sealing needs room for a second copy. Playback, low space or a failed cleanup can leave the original in place. Sealing can also wait for seeding to finish or be switched off. A sealed copy cannot seed from the vault. Check the vault and any cleanup warning before relying on that protection.

**Upgrading** does not immediately convert every old file. Older internal downloads can remain unencrypted until a write migrates them or sealing succeeds. Earlier vault items may still use a shared key. Look in Settings for **Hide older private downloads from USB** and **Review older downloads**. Review previous public folders and exports separately.

## Deleting files and uninstalling

| Action | What happens |
| --- | --- |
| Remove a torrent | The downloaded files stay by default. **And downloaded files** includes the torrent’s tracked files, even in shared folders. Separate copies and sealed vault items remain. |
| Delete a private file or vault item | For new protected files, Swarm Pro removes the file’s Keystore entry and checks removal along with the stored files. Older formats may require a best-effort overwrite and deletion. Check the result for failures. |
| Delete a history entry | Removes that record. It does not delete downloaded files or give each deleted record a separate key. |
| **Erase all private data** in Settings | Stops transfers and removes private downloads, the vault, private torrent records, search and playback history, saved searches, sources, feeds, credentials, the DHT index and most settings. It replaces the key that protected those records and resets App lock. Public files, recognised public torrent records and selected network restrictions can remain. |
| Uninstall and remove app data | Android normally removes app-private files and the app’s Keystore entries. Swarm Pro cannot run its own cleanup checks after removal. Keeping app data or archiving the app is different from deleting it. |

To use **Erase all private data**, review the warning, continue, type `ERASE` and confirm. With App lock on, verify your identity again. The app blocks transfers during cleanup. If asked, close and reopen the app to finish clearing browser files. If interrupted, reopen the app to retry. Wait for **Private data erased**, then tap **Acknowledge and close**. On reopening, complete any required setup and review network protections. A previously enabled proxy needs its details entered again.

Neither key deletion nor an overwrite proves that all traces have disappeared from physical flash storage. A failed or interrupted operation may leave files behind. Clearing Android app data can permanently remove access to the vault. If protected storage is unavailable, unlock the phone, check free space and reopen the app before considering a reset.

## Copies outside the app

- **Previous public downloads and exports** are ordinary files. Copy out leaves the private original. Move out removes it after export. Other apps may read, index or back up the exported file. Public files, exports, manually saved backups and copies held by other people can survive private erase and uninstall.
- **Interrupted exports** can leave hidden fragments in shared storage. The app uses private receipts to identify its own unfinished exports for cleanup. Earlier exports may have no receipt. Check **Review interrupted exports** in Settings if shown. Inspect hidden files ending in `.swarm-part` under the Swarm Pro folders in Movies, Music, Pictures and Download. Delete only fragments you recognise.
- **Vault sharing** gives a receiving app read access for up to 30 minutes. Locking, restarting, sharing again or deleting the item can end access sooner. A recipient can keep or forward data already read.
- **Casting** uses the Google Cast SDK and an unencrypted local HTTP stream. Use a trusted receiver and private Wi-Fi. Casting is unavailable with a VPN or proxy. Locking stops the stream, but a receiver can keep buffered data.
- **Backups** use a separate password and can contain torrent links, feeds and source API keys. They exclude downloaded files, vault contents, App lock credentials, proxy settings and VPN policy. The manifest disables automatic Android backup and excludes app data from cloud and device transfer in its extraction rules. Manual backups remain wherever you saved them.
- **Metadata** can outlast the app. Examples include copied links on the clipboard, notification history, exported filenames and records kept by services you contacted. Private storage cannot protect a compromised operating system.

## Network and background transfers

Automatic mode warns when no VPN is detected. After Swarm Pro detects a VPN, it remembers the requirement across launches. Automatic mode permits a deliberate override after a warning. Strict mode requires a VPN. A route change invalidates pending work, closes app-managed connections and pauses the torrent session until an allowed route is available. A failed proxy blocks connections that require it.

Swarm Pro checks Android’s active network locally. A firewall may occupy the VPN slot and a VPN may exclude particular apps or destinations. Check your provider’s split-tunnel settings. Android’s always-on VPN with blocking outside the VPN can add protection. An optional public IP check contacts ipinfo.io after confirmation. It shows the address used for that web request and cannot verify peer, DNS or UDP routes.

Peers, trackers and the web links in a torrent can observe a connecting address and torrent identifiers. All of that traffic follows the same VPN and proxy settings. Opening an eligible public search result may contact trackers for live counts. The optional DHT crawler is off by default on new installations. This setting is separate from peer discovery for active torrents. Custom search sources and feeds require HTTPS. From 1.9.1 the app also declares to Android that it does not use unencrypted (`http://`) web traffic, so Android refuses it for the app’s own web requests and browser. That setting does not cover the torrent engine’s peer and tracker connections or the local casting stream. The app can contact update and language-pack servers, websites you open and services you configure. Trusted Wi-Fi discovery and router port mapping expire on connection change.

Closing the interface leaves eligible transfers running in a foreground service. The explicit stop action suppresses automatic restarts until the next manual launch. Boot recovery respects user pauses and current restrictions. Android or the phone manufacturer can stop the service or require the app to be reopened.

## Reviewing the build

Gradle packages the bundled ARM64 torrent library. See the [native build instructions](SwarmPro/native/BUILD.md) to rebuild that library and review what the desktop checks cover. Desktop tests use a different native engine or a substitute key provider. Device testing is needed to verify Android Keystore, transfers, interrupted cleanup and uninstall behaviour on a particular phone.

## Reporting a problem

Please report security problems privately to [hello@torusapps.com](mailto:hello@torusapps.com) with “Swarm Pro security” in the subject. Include the app version, Android version and steps to reproduce the problem. Leave out passwords, API keys and private torrent links.
