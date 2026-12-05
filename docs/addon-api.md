# Addon API

Other client mods can use SculkLink to host a world and join a host by Mojang profile UUID, with their own player lists and screens. The built-in Friends feature uses the same API.

Only `net.sculknet.sculklink.api` is public. Its Javadoc is the full contract.

| Item | Value |
| --- | --- |
| API version | `1.0` |
| Installed version | `SculkLinkApi.get().apiVersionMajor()`, `apiVersionMinor()` |
| Experimental | `findOnlineHosts`, `HostDiscovery`, `HostDiscoveryListener`, the LAN fields of `HostStatus`, `HostStatus.of` |

Check the version with the methods. Java copies the `API_VERSION` constants into your classes at compile time.

## Dependency

The Maven publications are not in a release repository yet. These are the coordinates:

| Loader | Maven coordinates |
| --- | --- |
| Fabric | `net.sculknet:sculklink:0.1.0+1.21.1-fabric` |
| NeoForge | `net.sculknet:sculklink:0.1.0+1.21.1-neoforge` |

Fabric (Loom):

```kotlin
dependencies {
    modCompileOnly("net.sculknet:sculklink:0.1.0+1.21.1-fabric")
    // Use modImplementation for a required dependency.
}
```

NeoForge (ModDevGradle):

```kotlin
dependencies {
    compileOnly("net.sculknet:sculklink:0.1.0+1.21.1-neoforge")
    // Use implementation for a required dependency.
}
```

Declare it in your mod metadata: `"sculklink": "*"` under `depends` or `recommends` in `fabric.mod.json`, or a `[[dependencies.yourmod]]` entry with `modId="sculklink"` in `neoforge.mods.toml`.

For an optional dependency, keep all API calls in a separate class and load it only after this check:

```java
// Fabric
if (FabricLoader.getInstance().isModLoaded("sculklink")) {
    SculkLinkBridge.enable();
}

// NeoForge
if (ModList.get().isLoaded("sculklink")) {
    SculkLinkBridge.enable();
}
```

SculkLink installs the API during its client initialization, and mod load order is not fixed. Get the API when you use it, not in your constructor or entrypoint:

```java
if (SculkLinkApi.isAvailable() && SculkLinkApi.get().apiVersionMajor() == 1) {
    SculkLinkApi api = SculkLinkApi.get();
}
```

## Rules

- All methods can be called from any thread and do not block.
- Results are `CompletionStage` values. They complete on the client thread, where listeners also run. Do not block that thread on a result. A callback added after completion runs on the thread that adds it.
- Close every `JoinAttempt`, `HostDiscovery`, and `Registration`. Cancelling a future made from a result stage does nothing.
- Errors are `SculkLinkException` values. Check `reason()` and handle unknown reasons.
- Online hosting is shared. Any mod can stop it, and it ends when the world closes. `startHosting` fails with `ALREADY_HOSTING` while it is active.
- The client has one join attempt at a time. A new `prepareJoin` closes the previous one.

## Host a World

```java
Map<UUID, String> team = Map.of(teammateId, "TeammateName");

Registration status = api.onHostStatusChanged(s -> LOGGER.info("Host status: {}", s));

api.startHosting(HostOptions.defaults(), AccessPolicy.allowProfiles(team))
    .whenComplete((hostStatus, error) -> {
        if (error != null) {
            LOGGER.warn("Could not host: {}", error);
        } else {
            LOGGER.info("Hosting on local port {}", hostStatus.port());
        }
    });

// Later:
api.stopOnlineHosting();
status.close();
```

The policy returns `AccessDecision.allow(accountName)` with the player's current Mojang account name, or `AccessDecision.deny()`. A `null` result or an exception means deny. The host's own account is always allowed. SculkLink calls the policy from network and server threads, so it must be thread-safe and must not block.

SculkLink checks the policy at discovery, during the join, and at Minecraft login. A change applies from the next check and does not remove players who are already in the world. [Architecture and Security](architecture-and-security.md#3-access-control) describes the checks and the [world port](architecture-and-security.md#5-world-port).

A login through a SculkLink tunnel must use the profile that authenticated on that tunnel. If online hosting opened the world port, only the host and SculkLink guests can log in, and the port closes when hosting stops or fails. A LAN publication that existed before stays open.

## Join by Profile UUID

```java
JoinAttempt attempt = api.prepareJoin(hostProfileId);
attempt.ready().whenComplete((address, error) -> {
    if (error != null) {
        // TIMEOUT also covers a host that does not allow this player.
        return;
    }
    if (attempt.state() == JoinAttempt.State.READY) {
        ServerAddress target = new ServerAddress(address.getHostString(), address.getPort());
        ServerData data = new ServerData("Friend's world", address.getHostString() + ":" + address.getPort(), ServerData.Type.OTHER);
        ConnectScreen.startConnecting(parentScreen, Minecraft.getInstance(), target, data, false, null);
    }
});
```

`ready()` completes when the tunnel is open, before Minecraft login. Connect Minecraft to the returned loopback address within 30 seconds. It accepts one connection, and the tunnel closes when that connection ends. Closing the attempt cancels it or disconnects the connection.

## Find Hosts (Experimental)

```java
HostDiscovery discovery = api.findOnlineHosts(playerIds, new HostDiscoveryListener() {
    @Override
    public void hostOnline(UUID profileId) {
        // Show a Join button for this player.
    }
});
discovery.ready().exceptionally(error -> null);

// When your screen closes, or when your player list changes:
discovery.close();
```

A discovery takes at most `SculkLinkApi.MAX_DISCOVERY_PROFILES` (256) profiles, and the set is fixed. Start a new discovery when your list changes. `onlineHosts()` is the last known state and can be out of date.

## Privacy

A host answers a discovery query or join request only when its access policy allows the sender. Announcements and hosted-world presence also go only to allowed players. A denied join therefore ends with `TIMEOUT`, and a missing reply does not mean that a player is offline. With a custom policy, Mojang friends see the host as playing single-player.

This covers what SculkLink sends. The relay operator can still see who messages whom. See [Known Limits](architecture-and-security.md#known-limits).
