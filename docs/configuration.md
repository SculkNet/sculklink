# Configuration

SculkLink creates its configuration file at `config/sculklink.json` on first launch.

## Default Configuration

```json
{
  "sharePresence": true,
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
| `sharePresence` | `boolean` | `true` | Publishes your online status to Mojang Friends. When `false`, your status is sent as `OFFLINE`. |
| `enableUdpBridge` | `boolean` | `true` | Enables unordered WebRTC UDP DataChannels for voice mods such as Simple Voice Chat. |
| `udpBridgePorts` | `int[]` | `[24454]` | UDP ports bridged over WebRTC. The host offers at most four, and a joining client opens only those also in its own list. |
| `signalRelayUrl` | `string` | `"https://sculklink-relay.salad-4fe.workers.dev"` | Base URL of the signaling relay and optional TURN credential service. |
| `stunServers` | `string[]` | Cloudflare STUN | List of STUN server URIs used by WebRTC for NAT traversal. |

A `stunServers` list that still holds the old Google and Cloudflare default is replaced with the new default. SculkLink does not open router ports and ignores the old `enableUpnp` and `preferDirectP2p` keys.

## Using a Custom Signaling Relay

By default, SculkLink uses the Cloudflare Worker relay at `https://sculklink-relay.salad-4fe.workers.dev` with on-demand WebSocket connections and no message storage.

Modpack makers can run their own relay. Deploy [SculkRelay](https://github.com/SculkNet/sculkrelay) to your own Cloudflare account, then ship `signalRelayUrl` in the pack's `config/sculklink.json`:

```json
{
  "signalRelayUrl": "https://relay.example.com"
}
```

The URL must use HTTPS, except for `localhost` and `127.0.0.1`. All players who play together must use the same relay. The relay must speak SculkLink relay protocol v2. Generic servers such as ntfy do not.

TURN credentials come from that relay. It can use a Cloudflare TURN key, your own coturn server, or both. TURN relays game and voice traffic when no direct connection works.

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
