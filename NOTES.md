Swarm Pro 1.7: Privacy and security fixes.

- Searching, saved searches, RSS feeds and the built-in browser now follow the VPN guard, like downloads: in Strict mode, with Lock traffic to the VPN, after a VPN drop or while waiting for your VPN, nothing is sent and the screen says why
- With a SOCKS5 proxy set, searches, feeds and the browser go through it too, and the proxy looks up the site names
- Swarm Pro remembers that you use a VPN. If it starts without one (after the phone restarts, say), nothing connects until the VPN is on. Carry on without VPN, or tap I don't use a VPN any more
- A VPN app that doesn't hide your address (an ad blocker, firewall or traffic monitor) no longer counts as a VPN, and you're told why
- Local discovery and opening a port on your router (UPnP, NAT-PMP) are off. They showed which torrents were running to everyone on the same Wi-Fi. An optional setting turns them on for home Wi-Fi with no VPN
- Looking at a search result's file list joins its swarm for a few seconds, so without a VPN Swarm Pro asks first
- Files opened for sharing from the vault are now kept in Swarm Pro's own storage, where other apps and a computer can't see them
- Sources and feeds that start with http:// are flagged as not encrypted, with the https:// address offered when the site has it
- The watch folder no longer leaves a copy of each added .torrent behind, and old ones are tidied away
- Translated titles are stored encrypted
- Saving a backup file says first that it isn't encrypted

Installs over the earlier version and keeps everything.
