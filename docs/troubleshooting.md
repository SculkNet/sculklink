# Troubleshooting

## Friends List Says Account Needs Opt-In or Shows Offline

- Open **Options -> Online...** and make sure **Friends List** is set to **ON**.
- Make sure you launched Minecraft with a valid Microsoft / Mojang account (offline or cracked launchers do not have a valid Mojang session token).

## Friend Shows "Online (World)" Instead of "Online (LAN)"

- Confirm the host set **Multiplayer** to **Online** (not **LAN** or **OFF**) in **Pause Menu -> Multiplayer...** and clicked **Apply Changes**.
- Confirm both players are using the same `signalRelayUrl` in `config/sculklink.json`.
- Close and reopen the Friends List (`O`) to trigger a fresh `HOST_QUERY`.

## Join Times Out During WebRTC Handshake

- Most home routers connect directly via STUN. If both players are behind strict symmetric NATs or corporate/mobile firewalls, direct STUN hole-punching may fail.
- Try having the other player host instead, or enable `enableUpnp: true` in `config/sculklink.json` on a router that supports UPnP.
- Check that your system firewall (such as Windows Defender Firewall or `ufw`) allows Java / Minecraft outbound UDP traffic.

## WebRTC Native Library Failed to Load

SculkLink downloads `webrtc-java` natives automatically into `config/sculklink/natives/` on first launch.

- Check `logs/latest.log` for `WebRTC native library ready` and `WebRTC PeerConnectionFactory initialized`.
- If the initial download failed due to a network interruption, delete `config/sculklink/natives/` and restart the game.
- On Linux, make sure `libstdc++` and standard glibc libraries are installed for your architecture (`x86_64` or `aarch64`).

## Checking Logs

SculkLink logs all key events under the `sculklink` logger in `logs/latest.log`:

- `Connected to Mojang signaling service`
- `SculkLink hosting active on local port <port>`
- `Issued Mojang auth challenge to friend <name>`
- `Verified friend <name> via Mojang hasJoined`
- `WebRTC P2P channel open` / `Bridged WebRTC peer`
