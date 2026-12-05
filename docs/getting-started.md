# Getting Started

This guide covers installing SculkLink, adding friends, hosting a singleplayer world, and joining a friend's world.

## 1. Install SculkLink

Both the host and every joining friend need SculkLink installed on their client. Fabric and NeoForge clients can join each other.

- **Fabric**: Place `sculklink-<version>+1.21.1-fabric.jar` and [Fabric API](https://modrinth.com/mod/fabric-api) into your `mods/` folder.
- **NeoForge**: Place `sculklink-<version>+1.21.1-neoforge.jar` into your `mods/` folder.

On first launch, SculkLink automatically downloads the `webrtc-java` native library for your operating system and CPU architecture into `config/sculklink/natives/`.

## 2. Enable the Friends List

Open the Friends List from one of three places:

- The **Friends** icon button on the Title Screen (above **Options...** and **Quit Game**).
- The **Friends** icon button in the center row of the Pause Menu.
- Pressing **O** while in-game with no screen open.

If your Mojang account has not opted into the Friends List yet, SculkLink shows the Mojang Friends opt-in confirmation screen. You can also toggle **Friends List** at any time under **Options -> Online...**.

## 3. Add Friends

1. Open the Friends List.
2. Enter your friend's Minecraft profile name in **Enter Profile Name** and click the send icon (or press **Enter**).
3. Your friend receives a toast notification and can accept the request under the **Requests** tab.

You can also click your own profile name in the Friends overlay to copy it to the clipboard.

## 4. Host a Singleplayer World

1. Load any singleplayer world.
2. Press **Esc** and click **Multiplayer...** (replaces vanilla **Open to LAN**).
3. Set **Multiplayer** to **Online**.
   - **OFF**: Other players cannot join.
   - **LAN**: Only players on your local network can join.
   - **Online**: Friends online can join directly over P2P.
4. Optionally set the **Port Number**, **Game Mode**, and **Allow Cheats**.
5. Click **Apply Changes**.

Chat confirms that the world is open to friends, and online friends are notified. No router setup is needed. An online world is not visible on your local network.

The world keeps its mode until you leave it. As in vanilla, the pause menu now shows **Player Reporting** in place of **Multiplayer...**.

## 5. Join a Friend

1. Open the Friends List.
2. Friends currently hosting show as **Online (LAN)** with a **Join** button next to their name.
3. Click **Join**. SculkLink verifies both players with their Mojang profile keys, opens a WebRTC tunnel, and connects you to their world.
