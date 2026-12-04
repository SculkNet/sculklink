# SculkLink

SculkLink is a client-only Minecraft **1.21.1** mod for **Fabric** and **NeoForge**. It backports Mojang's native Friends List and lets you host a singleplayer world directly to friends over peer-to-peer WebRTC without port forwarding, Realms, or dedicated game servers.

## Key Features

- **Native Mojang Friends List**: Uses Mojang's official Friends and Presence services. Manage friends, requests, and online status directly in-game.
- **Direct Peer-to-Peer Hosting**: Open your singleplayer world from **Pause Menu -> Multiplayer... -> Multiplayer: Online**. All Minecraft packets travel directly between players over encrypted WebRTC DataChannels (DTLS).
- **No Central Game Servers**: Gameplay traffic never passes through a third-party proxy. Signaling uses a lightweight on-demand relay only during the brief connection handshake and disconnects once the direct tunnel opens.
- **Mojang-Verified Security**: Join requests are verified through Mojang's `join`/`hasJoined` session servers and encrypted with ephemeral X25519 + AES-256-GCM keys. Only accounts on your Friends List can join your world.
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
- [Troubleshooting](troubleshooting.md): Fix common connection, NAT, and Friends List issues.
