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
    "stun:stun.l.google.com:19302",
    "stun:stun.cloudflare.com:3478"
  ]
}
```

## Options Reference

| Key | Type | Default | Description |
| --- | --- | --- | --- |
| `enableUpnp` | `boolean` | `false` | Enables optional automatic UPnP port mapping on compatible routers when hosting. Leave `false` if you want WebRTC STUN traversal only. |
| `sharePresence` | `boolean` | `true` | Publishes your online status to Mojang Friends. When `false`, your status is sent as `OFFLINE`. |
| `preferDirectP2p` | `boolean` | `true` | Prefers direct peer-to-peer WebRTC connections when joining friends. |
| `enableUdpBridge` | `boolean` | `true` | Enables unordered WebRTC UDP DataChannels for voice mods such as Simple Voice Chat. |
| `udpBridgePorts` | `int[]` | `[24454]` | Allowlist of local UDP ports bridged over WebRTC (both host and client must allow a port for it to bridge). |
| `signalRelayUrl` | `string` | `"https://sculklink-relay.salad-4fe.workers.dev"` | Base URL of the signaling relay used only during the connection handshake. |
| `stunServers` | `string[]` | Google and Cloudflare STUN | List of STUN server URIs used by WebRTC for NAT traversal. |

## Using a Custom Signaling Relay

By default, SculkLink uses the Cloudflare Worker relay at `https://sculklink-relay.salad-4fe.workers.dev` with on-demand WebSocket connections and no message storage.

If you want to host your own relay, deploy the Worker in `relay/cloudflare-worker/` or run a self-hosted [ntfy](https://ntfy.sh/docs/install/) server, then set `signalRelayUrl` on every client:

```json
{
  "signalRelayUrl": "https://ntfy.example.com"
}
```

Both the host and joining clients must use the same `signalRelayUrl` to see each other's host announcements and exchange WebRTC handshakes.

## Native Libraries Directory

SculkLink stores downloaded `webrtc-java` native binaries under:

```text
config/sculklink/natives/<webrtc-version>/<platform>/
```

Supported platforms:

- `linux-x86_64`
- `linux-aarch64`
- `windows-x86_64`
- `macos-x86_64`
- `macos-aarch64`
