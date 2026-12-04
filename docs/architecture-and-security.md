# Architecture and Security

SculkLink separates friend management, signaling, and gameplay traffic so that Minecraft packets travel directly between players without passing through a middleman server.

## Connection Flow

```text
Friend (Client)                  Mojang Services               ntfy Relay (on-demand)               Host
      |                                 |                                |                            |
      |--- Open Friends / Click Join ----------------------------------->|--- JOIN_REQUEST (X25519) ->|
      |                                 |                                |<-- JOIN_CHALLENGE ---------|
      |--- POST /session/minecraft/join>|                                |                            |
      |--- JOIN_PROOF -------------------------------------------------->|--- JOIN_PROOF ------------>|
      |                                 |<-- GET /hasJoined -------------|----------------------------|
      |                                 |                                |<-- JOIN_ACCEPTED ----------|
      |<== Encrypted OFFER / ANSWER / ICE (ephemeral X25519 AES-GCM) ===>|<==========================>|
      |                                 |                                |   (relay WS closes)        |
      |<==================== Direct WebRTC DTLS Tunnel (Minecraft TCP) ==============================>|
```

## Security Properties

### 1. Mojang Session Proof Before WebRTC

Before the host creates a WebRTC peer connection or sends any SDP or ICE candidates (which contain IP addresses):

1. The joining client generates an ephemeral `X25519` keypair and sends `JOIN_REQUEST` with its public key.
2. The host checks that the sender is on its Mojang Friends List, generates a random 16-byte nonce and its own ephemeral `X25519` keypair, and computes a Minecraft SHA-1 `serverId` bound to `sessionId`, `nonce`, both public keys, and both Mojang UUIDs.
3. The host sends `JOIN_CHALLENGE` (no IP or SDP included).
4. The joining client submits a session proof to `https://sessionserver.mojang.com/session/minecraft/join` using its Microsoft/Mojang access token and sends `JOIN_PROOF`.
5. The host verifies the proof against `https://sessionserver.mojang.com/session/minecraft/hasJoined` and confirms the returned UUID matches the friend.

Pending challenges expire after 30 seconds and are capped at 16 concurrent challenges.

### 2. Forward-Secret Handshake Encryption

Both sides derive a 256-bit AES-GCM session key from the ephemeral `X25519` shared secret and `serverId`. All `OFFER`, `ANSWER`, and `ICE_CANDIDATE` messages are gzip-compressed and encrypted with this session key. Any WebRTC signaling frame that is not encrypted with a verified session key is rejected.

### 3. On-Demand Relay Connections

- Idle clients hold **0** WebSockets to the signaling relay.
- Opening the Friends List opens the relay WebSocket only while the screen is open.
- Clicking **Join** holds the relay WebSocket only during the handshake and closes it as soon as the direct WebRTC DataChannel opens.
- Hosting holds the relay WebSocket only while **Multiplayer** is set to **Online**.
- All signaling POST requests send `Cache: no` so the relay does not store payloads.

### 4. Direct Encrypted Gameplay and Server Access Control

- Once connected, Minecraft TCP traffic is bridged over a local loopback socket (`127.0.0.1`) into the WebRTC DataChannel, which enforces DTLS encryption end-to-end.
- On the host's integrated server, `PlayerListMixin` checks that every connecting player's verified Mojang UUID is on the host's Friends List. Non-friends are rejected even if they reach the local port.
