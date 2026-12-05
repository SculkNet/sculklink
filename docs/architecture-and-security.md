# Architecture and Security

SculkLink separates friend management, signaling, and gameplay traffic. Gameplay travels over encrypted WebRTC, either directly or through a TURN relay.

## Connection Flow

```text
Friend (Client)                  Mojang Services               Signaling relay (on-demand)               Host
      |                                 |                                |                            |
      |--- Open Friends / Click Join ----------------------------------->|--- JOIN_REQUEST (X25519) ->|
      |                                 |                                |<-- JOIN_CHALLENGE ---------|
      |--- POST /session/minecraft/join>|                                |                            |
      |--- JOIN_PROOF -------------------------------------------------->|--- JOIN_PROOF ------------>|
      |                                 |<-- GET /hasJoined -------------|----------------------------|
      |                                 |                                |<-- JOIN_ACCEPTED ----------|
      |<== Encrypted OFFER / ANSWER / ICE (ephemeral X25519 AES-GCM) ===>|<==========================>|
      |                                 |                                |   (relay WS closes)        |
      |<==================== WebRTC DTLS Tunnel, direct or via TURN ==============================>|
```

## Security Properties

### 1. Mojang Session Proof Before WebRTC

Before the host creates a WebRTC peer connection or sends any SDP or ICE candidates (which contain IP addresses):

1. The guest creates an ephemeral X25519 key pair and sends `JOIN_REQUEST` with its public key.
2. The host checks that the active access policy allows the sender. The built-in Friends feature allows the host's Mojang Friends List. The host creates a random 16-byte nonce and its own X25519 key pair, and computes a Minecraft SHA-1 `serverId` from `sessionId`, `nonce`, both public keys, and both Mojang UUIDs.
3. The host sends `JOIN_CHALLENGE`, with no IP address or SDP.
4. The guest sends a session proof to `https://sessionserver.mojang.com/session/minecraft/join` with its Microsoft/Mojang access token, then sends `JOIN_PROOF`.
5. The host verifies the proof with `https://sessionserver.mojang.com/session/minecraft/hasJoined` and checks that the returned UUID matches the friend.

Pending challenges expire after 30 seconds and are capped at 16 concurrent challenges.

The host checks the access policy again after it verifies the proof, when the WebRTC offer arrives, and when a data channel opens. A change applies from the next check. An action that already passed a check can still complete, and the integrated server checks again at login. The host does not reply to a join request that the policy denies at the first check.

### 2. Forward-Secret Handshake Encryption

Both sides derive a 256-bit AES-GCM session key from the ephemeral `X25519` shared secret and `serverId`. All `OFFER`, `ANSWER`, and `ICE_CANDIDATE` messages are gzip-compressed and encrypted with this session key. Any WebRTC signaling frame that is not encrypted with a verified session key is rejected.

### 3. On-Demand Relay Connections

- Idle clients hold no WebSocket to the signaling relay.
- The Friends List, or an addon host discovery, holds the relay WebSocket while the discovery is open.
- **Join** holds it during the handshake and closes it when the WebRTC DataChannel opens.
- Hosting holds it while **Multiplayer** is set to **Online**.
- All signaling POST requests send `Cache: no`, so the relay does not store payloads.

### 4. Encrypted Gameplay and Server Access Control

- Minecraft TCP traffic goes through a loopback socket (`127.0.0.1`) into the WebRTC DataChannel, which is encrypted with DTLS.
- While online hosting is active, `PlayerListMixin` checks the verified Mojang UUID of every connecting player against the active access policy. A player that the policy does not allow is rejected, even through the local port. The host's own account is allowed, and Minecraft's normal login checks still apply.


## Who Owns What

| Area | Owner | Notes |
| --- | --- | --- |
| Access decisions | The `AccessPolicy` of the active hosting session | The built-in Friends policy allows current Mojang friends. An addon can supply its own. Hosting and the login check use the same policy. |
| Online hosting session | SculkLink core (`P2pHostSession`) | One at a time. It owns its relay lease, pending challenges, accepted sessions, WebRTC peers, bridges, session keys, and UPnP mapping, and releases them when it ends. Callbacks from an ended session cannot accept a join, create a bridge, or announce a world. |
| Join attempts | SculkLink core (`P2pClientConnector`) | One per client. It owns its relay lease, session key, WebRTC peer, and local bridges. The tunnel is ready before Minecraft login, and the caller opens the connection screen. |
| Host discovery | SculkLink core (`HostDiscoveryService`) | Each discovery holds one relay lease while open and reports replies only from the profiles it queried. |
| Friends List, requests, presence, announcements | Built-in Friends feature | The Friends screen uses the public discovery and join operations. Announcements and hosted-world presence go only to friends that the active policy allows. |
| Host world screen (LAN and online) | Built-in Friends feature | Online hosting uses the public API. LAN publishing uses Minecraft directly. Stopping online hosting does not unpublish a LAN world. |

Addons use the public API described in [Addon API](addon-api.md).

## Known Limits

- The signaling relay forwards messages by profile topic. It does not yet authenticate message senders or topic subscribers, and it has no signaling rate limits. A third party who knows two profile UUIDs can read or forge messages that use the pair key. The discovery privacy rule therefore covers what SculkLink sends, not a party that watches the relay. Join admission is not affected: the host still requires a Mojang session proof, and later signaling uses the session key.
- The relay has no WebSocket connection limits. It does not consistently enforce its 8,192-unit signaling body limit on the actual bytes while it reads a request.
