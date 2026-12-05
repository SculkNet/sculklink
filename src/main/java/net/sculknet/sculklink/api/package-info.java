/**
 * The public SculkLink client API. All other {@code net.sculknet.sculklink} packages are internal.
 * <p>Mod load order is not fixed, so call {@code SculkLinkApi.get()} when you use the API, not in
 * your entrypoint. Addons implement only {@code AccessPolicy} and {@code HostDiscoveryListener}.
 * <p><b>Threads.</b> All methods can be called from any thread and do not block. Result stages
 * complete and listeners run on the client thread. {@code AccessPolicy} runs on other threads.
 * <p><b>Ownership.</b> Close each {@code JoinAttempt}, {@code HostDiscovery}, and
 * {@code Registration} that you get. {@code close()} is safe from any thread and can be repeated.
 * Cancelling a future made from a result stage does not cancel the operation.
 * <p><b>Errors.</b> Result stages fail with {@code SculkLinkException}. Invalid arguments throw
 * {@code NullPointerException} or {@code IllegalArgumentException}.
 * <p><b>Privacy.</b> Replies, announcements, and hosting presence go only to players that the
 * host's active access policy allows. Other players get no reply to a query or a join request.
 * <p><b>Compatibility.</b> A new major version is needed to remove or change a public element, to
 * add an abstract method to an interface that addons implement, or to break a documented thread,
 * lifecycle, access, or privacy rule. Experimental elements can change in a minor version.
 */
package net.sculknet.sculklink.api;
