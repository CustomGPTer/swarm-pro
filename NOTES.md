Swarm Pro 1.7.1: A second check of the 1.7 privacy fixes.

- Nothing connects, not even the DHT, in the moment between Swarm Pro starting and checking your VPN
- When a VPN connects, Swarm Pro checks it hides your address before anything connects or searches (for Strict mode, Lock traffic to the VPN, and anyone who uses a VPN). It takes a few seconds
- An ad blocker or firewall VPN no longer pauses everything as if your VPN had dropped. With the polite notice you just see the notice
- "Waiting for your VPN" no longer shows when the phone has no connection at all
- The built-in browser now closes at once if your VPN drops while a page is open
- With a SOCKS5 proxy set, seeder look-ups at trackers are skipped, as they can't go through the proxy

Installs over the earlier version and keeps everything.
