# Swarm Pro — source code

Android torrent client with search, by Jonathan Jackson. Package `uk.jj.swarmpro`, Android 10 and later, 64-bit ARM.

Swarm Pro is Swarm plus: a search-source list read from `sources.txt` on this repository's `main` branch,
a health check for each listed source, a polite VPN notice, and a pause on every download and seed when a VPN drops.

Licence: GPL 3 (see LICENSE), because the FFmpeg decoder it ships is GPL 3.
Build: `./gradlew assembleRelease` with the Android SDK (platform 35, build-tools 35.0.0). Signing details are not in this repository.

App page: https://torusapps.com/swarm-pro/ · Contact: hello@torusapps.com
