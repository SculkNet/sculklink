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

A host rejects reused session IDs. It accepts one `sculklink-mc` data channel and one channel for each UDP port in its `JOIN_ACCEPTED`, and closes any other channel before it opens a socket. A guest opens a UDP port only if both its own `udpBridgePorts` and the host list it.

When a guest session fails or closes, or hosting stops, its keys, registry entry, data channels, WebRTC connection, and bridges are released together.

## Access Control

The host checks that the active access policy allows the sender that the relay authenticated: at a host query, the join request, and the join proof, before it sends `JOIN_ACCEPTED`, at the offer, and when a data channel opens. The built-in Friends policy allows the host's Mojang Friends List. A change applies from the next check. An action that already passed a check can still complete, and the integrated server checks again at login. Players already in the world stay.

The friends policy uses the last list that Mojang confirmed:

- A friend you remove on this client is denied immediately and stays denied until Mojang sends a new list.
- A friend that Mojang reports as removed, for example because they removed you, is denied immediately. SculkLink also drops that player's cached presence and hosting state and fetches the list again. The player stays denied until a full list requested after the report shows the friendship.
- A list older than 10 minutes denies everyone until a fetch succeeds. This stops new discovery replies, joins, and logins.

## Login on the Integrated Server

Minecraft traffic enters the DTLS-encrypted WebRTC data channel through a loopback socket (`127.0.0.1`). The host records the local port of each of these bridge connections and the profile that authenticated on its tunnel. At login, `PlayerListMixin` checks the verified Mojang UUID:

| Connection | Allowed |
| --- | --- |
| Game bridge | Only the profile that authenticated on it, while the policy allows it. |
| Host's own profile, not through a bridge | Yes. |
| Other connection to a LAN publication that you asked for | Only while the policy allows it. |
| Other connection to a port that online hosting opened | No. |

These rules apply while online hosting is active. Bridge connections of ended hosting are rejected. Minecraft's normal login checks still apply. After online hosting stops, a LAN publication that you asked for behaves like vanilla.

## Listener Ownership

Minecraft has one port for LAN and online hosting. SculkLink records who opened it.

- SculkLink closes a port that online hosting opened when hosting stops or fails. It disconnects the network connections that used it and marks the world as not published. Minecraft has no call for this, so SculkLink changes the server state through mixin accessors.
- The login restriction stays after the port closes, until the world is published again.
- A LAN publication that existed before online hosting stays open. This includes `/publish`.
- If you set **Multiplayer** to **LAN** during online hosting, the port stays open and becomes reachable on the local network. Online hosting turns off, which disconnects guests on SculkLink tunnels. LAN players can then join.
- If you set **Multiplayer** to **OFF**, a LAN publication that you asked for stays open until you leave the world. The chat message says so.

A port that only online hosting uses listens on `127.0.0.1`, so other computers cannot connect to it. The game bridges use that address, and the login check remains as a second control. SculkLink also holds back the Minecraft LAN announcement.

When you ask for LAN while such a port is open:

- SculkLink keeps the `127.0.0.1` listener and adds a listener on the same port for each other address of the active network interfaces, except IPv6 link-local addresses.
- Then the LAN announcement starts and online hosting turns off. Guests on SculkLink tunnels are disconnected. The host stays in the world.
- An address that appears later, for example from a VPN, has no listener. To include it, leave the world and open it to LAN again.
- If no IPv4 address can be opened, SculkLink closes the listeners that it added and keeps only the `127.0.0.1` listener. The chat shows an error, online hosting continues, and the world stays closed to LAN.

Minecraft cannot close a LAN publication, and SculkLink does not add this. After you ask for LAN, the world stays reachable on the local network until you leave it, even if you set **Multiplayer** to **Online** again. A LAN publication that Minecraft opened itself listens on all network interfaces.

## Local Bridges

- Data from a data channel goes to a queue of at most 8 MB and 8192 messages, and a separate thread writes it to the local socket. A full queue, or a write that takes more than 10 seconds, closes the bridge.
- The join tunnel accepts one connection, within 30 seconds after it opens. Then the port closes.
- The UDP bridge of a guest serves the first local source that sends a datagram and drops all other sources.
- The UDP socket of a host is connected to the local server port, so only that endpoint can reply.

## Native Library

SculkLink downloads the `webrtc-java` native JAR from Maven Central and verifies a built-in SHA-256 for both the JAR and the library inside it. The cached library is verified again before each load and downloaded again if it does not match.

## Known Limits

- The relay operator can see profile UUIDs, who messages whom and when, and the discovery and handshake messages. They cannot read sealed messages or take over a connection.
- A certificate stays valid until it expires. There is no revocation check.
- Another program on the guest computer can take the join tunnel before Minecraft does. It cannot log in as another player.
- Another program on the same computer can claim a guest UDP bridge port before the voice mod. The host cannot tell who sends UDP data on the guest computer.
- A program with write access to the game folder can swap the native library between the hash check and the load.
