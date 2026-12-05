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

The policy returns `AccessDecision.allow(accountName)` with the player's current Mojang account name, or `AccessDecision.deny()`. SculkLink needs the name to verify the player's Mojang session proof. A `null` result or an exception means deny. The host's own account can always log in.

SculkLink checks the policy for discovery queries and join requests, after it verifies the Mojang session proof, at the WebRTC offer, when a data channel opens, and at Minecraft login while online hosting is active. Minecraft's own login checks still apply. A change applies from the next check. An action that already passed a check, such as a join accepted just before the change, can still complete. The login check runs again when the player logs in.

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

`ready()` completes when the tunnel is ready, before Minecraft login. Connect Minecraft to the loopback address. The tunnel stays open while that connection uses it and closes when it ends. Close the attempt when you no longer need it: this cancels a pending attempt, or disconnects a Minecraft connection that uses the tunnel.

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

This covers what SculkLink sends. The signaling relay does not yet authenticate the sender or the subscriber of a message. See [Known Limits](architecture-and-security.md#known-limits).

## Sample

The separate `sculklink-api-samples` folder has a sample addon (`sample-addon`) that uses only `net.sculknet.sculklink.api`. It compiles against the packaged Fabric and NeoForge JARs.
