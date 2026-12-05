# Changelog

## 0.2.0

- Public addon API in `net.sculknet.sculklink.api`.
- Signaling protocol v2: relay login and joins use Mojang profile keys. Not compatible with 0.1.0 or the v1 relay.
- Security hardening of hosting, joining, local bridges and the native library download.
- Accepts several TURN servers from the relay, so a relay can offer its own coturn server alongside Cloudflare TURN.
- Removed UPnP and the unused `preferDirectP2p` setting.
- Added logging so i can see what connection is being used.