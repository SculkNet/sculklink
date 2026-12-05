# SculkLink

SculkLink is a client-only Minecraft **1.21.1** mod for **Fabric** and **NeoForge**. It backports Mojang's native Friends List and lets you host a singleplayer world directly to friends over peer-to-peer WebRTC without port forwarding, Realms, or dedicated game servers.

## Key Features

- **Native Mojang Friends List**: Uses Mojang's official Friends and Presence services. Manage friends, requests, and online status directly in-game.
- **Direct Peer-to-Peer Hosting**: Open your singleplayer world from **Pause Menu -> Multiplayer... -> Multiplayer: Online**. Minecraft packets travel over encrypted WebRTC DataChannels (DTLS), using a direct connection when available.
- **No Central Game Servers**: A signaling relay helps players connect. If a direct connection fails, TURN can forward encrypted gameplay and voice traffic.
- **Mojang-Verified Security**: Host and guest verify each other with Mojang-certified profile keys, and connection setup is encrypted with ephemeral X25519 + AES-256-GCM keys. Only accounts on your Friends List can join your world.
- **Cross-Loader and Cross-OS**: Fabric and NeoForge clients can join each other across Linux, Windows, and macOS. Platform WebRTC native libraries download automatically on first launch.

## Requirements

| Requirement | Details |
| --- | --- |
| Minecraft | `1.21.1` |
| Mod Loader | Fabric (with Fabric API) or NeoForge |
| Java | Java 21 |
| Account | Valid Microsoft / Mojang account with Friends List enabled |
| Installation Side | Client-only (both host and joining players must install the mod) |

## Documentation Pages

- [Getting Started](getting-started.md): Install the mod, enable Friends, host a world, and join a friend.
- [Configuration](configuration.md): Configure `config/sculklink.json`, STUN servers, UPnP, and custom signaling relays.
- [Architecture and Security](architecture-and-security.md): How the authenticated handshake, WebRTC tunnel, and access checks work.
- [Addon API](addon-api.md): Use SculkLink from another client mod to host, join by profile UUID, and find hosts.
- [Troubleshooting](troubleshooting.md): Fix common connection, NAT, and Friends List issues.
