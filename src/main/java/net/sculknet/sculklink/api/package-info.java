/**
 * The public SculkLink client API. All other {@code net.sculknet.sculklink} packages are internal.
 *
 * <p>Mod load order is not fixed, so call {@code SculkLinkApi.get()} when you use the API, not in
 * your entrypoint. With an optional dependency, check that SculkLink is loaded before any class
 * that refers to API types loads. Addons implement only {@code AccessPolicy} and
 * {@code HostDiscoveryListener}.
 *
 * <p><b>Threads.</b> All methods can be called from any thread and do not block. Futures complete
 * and listeners run on the client thread. {@code AccessPolicy} runs on other threads.
 *
 * <p><b>Ownership.</b> Close each {@code JoinAttempt}, {@code HostDiscovery}, and
 * {@code Registration} that you get. Online hosting ends on {@code stopOnlineHosting()}, when the
 * world closes, or when the game exits.
 *
 * <p><b>Errors.</b> Futures fail with {@code SculkLinkException}. Invalid arguments throw
 * {@code NullPointerException} or {@code IllegalArgumentException}.
 *
 * <p><b>Privacy.</b> A host replies to a discovery query or join request only when its access
 * policy allows the sender. A denied join ends with {@code TIMEOUT}.
 *
 * <p><b>Compatibility.</b> A new major version is needed to remove, rename, or change a public
 * element, to add an abstract method to an interface that addons implement, or to break a
 * documented thread, lifecycle, access, or privacy rule. A minor version can add types, enum
 * constants, default methods, methods on interfaces that only SculkLink implements, and
 * {@code HostStatus} components, so do not call its constructor. Experimental elements can change
 * or be removed in a minor version.
 */
package net.sculknet.sculklink.api;
