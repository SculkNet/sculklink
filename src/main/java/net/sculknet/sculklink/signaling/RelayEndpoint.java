package net.sculknet.sculklink.signaling;

import net.sculknet.sculklink.api.SculkLinkException;
import net.sculknet.sculklink.config.SculkLinkConfig;

import java.net.URI;
import java.util.Locale;

/** The login signature covers {@code origin}, so it must match what the relay derives. */
record RelayEndpoint(String base, String origin) {
    static RelayEndpoint parse(String configured) {
        String url = configured == null || configured.isBlank() ? SculkLinkConfig.DEFAULT_SIGNAL_RELAY_URL : configured.trim();
        while (url.endsWith("/")) {
            url = url.substring(0, url.length() - 1);
        }
        try {
            URI uri = URI.create(url);
            String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
            String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
            boolean local = host.equals("localhost") || host.equals("127.0.0.1");
            boolean secure = scheme.equals("https") || (scheme.equals("http") && local);
            if (!secure || host.isEmpty() || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null || uri.getRawFragment() != null) {
                throw invalid(null);
            }
            int port = uri.getPort();
            boolean defaultPort = port == -1 || port == (scheme.equals("https") ? 443 : 80);
            String origin = scheme + "://" + host + (defaultPort ? "" : ":" + port);
            String path = uri.getRawPath() == null ? "" : uri.getRawPath();
            return new RelayEndpoint(origin + path, origin);
        } catch (IllegalArgumentException e) {
            throw invalid(e);
        }
    }

    URI http(String path) {
        return URI.create(base + path);
    }

    URI webSocket(String path) {
        return URI.create("ws" + base.substring("http".length()) + path);
    }

    private static SculkLinkException invalid(Throwable cause) {
        return new SculkLinkException(SculkLinkException.Reason.SIGNALING_UNAVAILABLE,
            "The relay URL must use HTTPS. HTTP is only allowed for localhost and 127.0.0.1", cause);
    }
}
