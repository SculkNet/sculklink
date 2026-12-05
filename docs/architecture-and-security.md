# Architecture and Security

SculkLink separates friend management, signaling, and gameplay traffic. Gameplay travels over encrypted WebRTC, either directly or through a TURN relay.

## Connection Flow

```text
Guest                                   Host
  |--- JOIN_REQUEST ----------------------->|  access check
  |<-- JOIN_CHALLENGE (cert, signature) ----|
  |  checks host cert and signature         |
  |--- JOIN_PROOF (cert, signature) ------->|  access check, checks cert and signature
  |<-- SEALED JOIN_ACCEPTED ----------------|  access check
  |--- SEALED OFFER ----------------------->|  access check
  |<-- SEALED ANSWER -----------------------|
  |<========= WebRTC DTLS, direct or via TURN =========>|
```

## Security Properties

### 1. Player Identity

A player is identified by the Mojang profile UUID and the profile certificate that Minecraft uses for signed chat: an expiry time, an RSA public key, and a Mojang signature over both and the UUID. SculkLink signs with the private key (SHA256withRSA), which stays on your computer. Other players verify the certificate with the Mojang keys that Minecraft loads. If those keys are missing, verification fails, and an account without a profile key cannot host or join online.

The integrated server still runs the normal Minecraft login check.

### 2. Join Handshake

1. Both sides sign a SHA-256 transcript of the session ID, both profile UUIDs, both ephemeral X25519 keys, and both nonces. Host and guest use different signature prefixes.
2. HKDF-SHA256 over the X25519 shared secret, salted with the transcript, gives one AES-256-GCM key for each direction.
3. Sealed messages authenticate the session ID, sender, receiver, and sequence number. The sequence number must increase.
4. Offers and answers, with their DTLS fingerprints and IP addresses, travel only inside sealed messages. This binds the DTLS connection to both Mojang identities.

The offer and answer carry all ICE candidates. Each side gathers candidates for at most 1500 ms and waits at most 2 more seconds for TURN credentials. Without credentials it uses STUN only.

A host that denies a player or cannot verify them does not reply, and the join times out after 25 seconds.

### 3. Access Control

The active access policy decides who gets in. The built-in Friends feature allows the host's Mojang friends, and an addon can supply its own policy. The host checks it at each host query, handshake step, and data channel, and again at Minecraft login. A change applies from the next check. Players already in the world stay.

The friends policy uses the last list that Mojang confirmed:

- A friend you remove, or one that Mojang reports as removed, is denied immediately. The player stays denied until a newer list from Mojang shows the friendship.
- A list older than 10 minutes denies everyone until a fetch succeeds.

### 4. Server Login

Minecraft traffic enters the WebRTC data channel through a loopback socket (`127.0.0.1`). The host records which profile authenticated on each of these bridge connections, and `PlayerListMixin` checks the verified Mojang UUID at login while online hosting is active:

| Connection | Allowed |
| --- | --- |
| Bridge | Only the profile that authenticated on it, while the policy allows it. |
| Host's own profile, direct | Yes. |
| Other direct connection to a LAN world | Only while the policy allows it. |
| Other direct connection to an online-only world | No. |

Bridge connections left over from ended hosting are rejected. After online hosting stops, a LAN world behaves like vanilla.

### 5. World Port

Minecraft has one port for LAN and online hosting. A port opened for online hosting listens on `127.0.0.1` only and is not announced on the local network. SculkLink closes it when hosting stops or fails and disconnects the players who used it. The login restriction stays until the world is published again.

A LAN world that was already open, including one from `/publish`, stays open. As in vanilla, a published world keeps its mode until you leave it.

## Signaling Relay

The relay URL must use HTTPS, except for `localhost` and `127.0.0.1`.

| Request | Use |
| --- | --- |
| `POST /v2/auth/challenge` | One-use challenge. |
| `POST /v2/auth/session` | Exchanges the certificate and a signature over the relay origin, challenge, and UUID for a token of at most one hour. |
| `GET /v2/inbox/ws` | WebSocket for messages to this profile. |
| `POST /v2/send` | One message to 1 to 64 profiles. The relay adds the sender and a timestamp. |
| `POST /v2/turn` | TURN credentials, cached by the client for at most 50 minutes. |

The relay issues TURN credentials from a Cloudflare TURN key, a coturn server of its operator, or both. The client uses at most 4 TURN server entries and skips invalid ones.

The client rejects frames above 16 KB and drops messages whose timestamp differs from local time by more than 120 seconds. Idle clients hold no WebSocket. It is open during hosting, host discovery, and a join handshake, and closes 60 seconds after the last of these ends.

Mojang's signaling service still carries presence and friend updates. SculkLink ignores peer messages from it.

## Peer Messages

Each message is JSON with `"v": 2` and a `type`. Unknown versions, unknown or missing fields, and out-of-range values are rejected.

| Type | Content |
| --- | --- |
| `HOST_QUERY` | Random query ID. |
| `HOST_ONLINE` | Query ID when it is a reply, none for an announcement. |
| `HOST_OFFLINE` | Nothing. |
| `JOIN_REQUEST` | Session ID, guest X25519 key, guest nonce. |
| `JOIN_CHALLENGE` | Host X25519 key, host nonce, host certificate and signature. |
| `JOIN_PROOF` | Guest certificate and signature. |
| `SEALED` | Session ID, sequence number, IV, and an encrypted `JOIN_ACCEPTED`, `OFFER`, `ANSWER`, or `CLOSE`. |

The client keeps each friend's hosting state for 45 seconds and only queries friends without a recent state. Announcements update it. A reply counts only if it carries a recent query ID.

## Limits

| Item | Limit |
| --- | --- |
| Message body | 10 KB, with a session description of at most 6000 characters |
| Pending handshakes on a host | 2 per profile, 16 total, 30 seconds each |
| Guest sessions on a host | 2 per profile, 8 total |
| Accepted guest without an offer | 30 seconds |
| Offer without a game channel | 60 seconds |
| Join attempts on a client | One at a time |
| UDP ports | 4, from 1024 to 65535 |
| Bridge write queue | 8 MB or 8192 messages, 10 seconds per write |
| Join tunnel | One connection, within 30 seconds |

A host rejects reused session IDs and unexpected data channels. A guest opens a UDP port only if both its own `udpBridgePorts` and the host list it. The UDP bridge of a guest serves the first local program that sends to it.

## Native Library

SculkLink downloads the `webrtc-java` native JAR from Maven Central and verifies a built-in SHA-256 for both the JAR and the library inside it. The cached library is verified again before each load and downloaded again if it does not match.

## Known Limits

- The relay operator can see profile UUIDs, who messages whom and when, and the discovery and handshake messages. They cannot read sealed messages or take over a connection.
- A certificate stays valid until it expires. There is no revocation check.
- Another program on the guest computer can take the join tunnel before Minecraft does. It cannot log in as another player.
- Another program on the same computer can claim a guest UDP bridge port before the voice mod. The host cannot tell who sends UDP data on the guest computer.
- A program with write access to the game folder can swap the native library between the hash check and the load.
