# Troubleshooting

## Friends List Says Account Needs Opt-In or Shows Offline

- Open **Options -> Online...** and make sure **Friends List** is set to **ON**.
- Make sure you launched Minecraft with a valid Microsoft / Mojang account (offline or cracked launchers do not have a valid Mojang session token).

## Friend Shows "Online (World)" Instead of "Online (LAN)"

- Confirm the host set **Multiplayer** to **Online** (not **LAN** or **OFF**) in **Pause Menu -> Multiplayer...** and clicked **Apply Changes**.
- Confirm both players are using the same `signalRelayUrl` in `config/sculklink.json`.
- Close and reopen the Friends List (`O`) to trigger a fresh `HOST_QUERY`.

## Join Times Out During WebRTC Handshake

- Strict NATs or firewalls can block direct connections. A configured TURN relay can help, but some networks also block TURN.
- Try having the other player host instead. The `enableUpnp` setting does not change how SculkLink connects.
- Check that your system firewall (such as Windows Defender Firewall or `ufw`) allows Java / Minecraft outbound UDP traffic.

## Hosting or Joining Reports That There Is No Profile Key

- SculkLink needs the Mojang profile key that Minecraft uses to sign chat. Start the game online with a Microsoft account.
- Check your computer clock. Expired keys and wrongly timed messages are rejected.

## WebRTC Native Library Failed to Load

SculkLink downloads `webrtc-java` natives automatically into `config/sculklink/natives/` on first launch.

- Check `logs/latest.log` for `WebRTC native library ready` and `WebRTC PeerConnectionFactory initialized`.
- If the download failed, restart the game. A missing or damaged file is downloaded again.
- On Linux, make sure `libstdc++` and standard glibc libraries are installed for your architecture (`x86_64` or `aarch64`).

## A Friend Cannot Join and the Friends List Is Correct

- A host stops admitting friends when its friends list is more than 10 minutes old. On the host, check the connection to Mojang services and select **Refresh** in the Friends List.

## Checking Logs

SculkLink logs all key events under the `sculklink` logger in `logs/latest.log`:

- `Connected to Mojang signaling service`
- `SculkLink hosting active on local port <port>`
- `Connected to the signaling relay`
- `Sent a join challenge to <name>`
- `Verified the Mojang profile of <name>`
- `WebRTC P2P channel open` / `Bridged WebRTC peer`
