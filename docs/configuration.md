# Configuration

SculkLink creates its configuration file at `config/sculklink.json` on first launch.

## Default Configuration

```json
{
  "enableUpnp": false,
  "sharePresence": true,
  "preferDirectP2p": true,
  "enableUdpBridge": true,
  "udpBridgePorts": [
    24454
  ],
  "signalRelayUrl": "https://sculklink-relay.salad-4fe.workers.dev",
  "stunServers": [
    "stun:stun.cloudflare.com:3478"
  ]
}
```

## Options Reference

| Key | Type | Default | Description |
| --- | --- | --- | --- |
| `enableUpnp` | `boolean` | `false` | Maps the world port on a compatible router while hosting, with a one hour lease. SculkLink joins do not use it, and direct logins through it are rejected unless you also asked for LAN. |
| `sharePresence` | `boolean` | `true` | Publishes your online status to Mojang Friends. When `false`, your status is sent as `OFFLINE`. |
| `preferDirectP2p` | `boolean` | `true` | Has no effect. |
| `enableUdpBridge` | `boolean` | `true` | Enables unordered WebRTC UDP DataChannels for voice mods such as Simple Voice Chat. |
| `udpBridgePorts` | `int[]` | `[24454]` | UDP ports bridged over WebRTC. The host offers at most four, and a joining client opens only those also in its own list. |
| `signalRelayUrl` | `string` | `"https://sculklink-relay.salad-4fe.workers.dev"` | Base URL of the signaling relay and optional TURN credential service. |
| `stunServers` | `string[]` | Cloudflare STUN | STUN server URIs that WebRTC uses for NAT traversal. |

Earlier versions used a Google and a Cloudflare STUN server by default. SculkLink replaces a saved `stunServers` list that exactly matches that old default. It keeps a list that you changed.

## Using a Custom Signaling Relay

By default, SculkLink uses the Cloudflare Worker relay at `https://sculklink-relay.salad-4fe.workers.dev` with on-demand WebSocket connections and no message storage.

If you want to host your own relay, deploy the Worker from the SculkRelay repository, then set `signalRelayUrl` on every client:

```json
{
  "signalRelayUrl": "https://relay.example.com"
}
```

Both the host and joining clients must use the same `signalRelayUrl`. It must use HTTPS, except for `localhost` and `127.0.0.1`, and the relay must speak SculkLink relay protocol v2. Generic servers such as ntfy do not.

If its operator configures a TURN key, the SculkRelay Worker also issues TURN credentials to signed-in players. TURN relays game and voice traffic when no direct connection works.

## Native Libraries Directory

SculkLink stores downloaded `webrtc-java` native binaries under:

```text
config/sculklink/natives/<webrtc-version>/<platform>/
```

SculkLink verifies the SHA-256 of the library before loading it and downloads it again if it does not match, so you cannot swap in your own build.

Supported platforms:

- `linux-x86_64`
- `linux-aarch64`
- `windows-x86_64`
- `windows-aarch64`
- `macos-x86_64`
- `macos-aarch64`
