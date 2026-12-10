package com.hkuer.hkuer.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/** Compares browser origins independently of the host seen by a reverse proxy. */
@Component
public class AllowedOriginSupport {
    private enum Source { CONFIGURATION, ORIGIN, REFERER }

    private final List<String> allowedOrigins;

    public AllowedOriginSupport(@Value("${security.allowed-origins}") String configuredOrigins) {
        allowedOrigins = Arrays.stream(configuredOrigins.split(","))
                .map(value -> normalize(value, Source.CONFIGURATION))
                .filter(Objects::nonNull)
                .distinct()
                .toList();
    }

    public List<String> getAllowedOrigins() {
        return allowedOrigins;
    }

    public boolean isOriginAllowed(String origin) {
        return allowedOrigins.contains(normalize(origin, Source.ORIGIN));
    }

    public boolean isRefererAllowed(String referer) {
        return allowedOrigins.contains(normalize(referer, Source.REFERER));
    }

    private static String normalize(String value, Source source) {
        if (value == null || value.isBlank()) return null;
        try {
            URI uri = new URI(value.trim()).parseServerAuthority();
            if (uri.getScheme() == null || uri.getHost() == null || uri.getRawUserInfo() != null
                    || uri.getRawAuthority().endsWith(":") || uri.getPort() > 65535) return null;
            if (source != Source.REFERER) {
                String path = uri.getRawPath();
                boolean validPath = path.isEmpty() || (source == Source.CONFIGURATION && "/".equals(path));
                if (!validPath || uri.getRawQuery() != null || uri.getRawFragment() != null) return null;
            }
            String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            int port = uri.getPort();
            boolean defaultPort = ("http".equals(scheme) && port == 80) || ("https".equals(scheme) && port == 443);
            return scheme + "://" + host + (port == -1 || defaultPort ? "" : ":" + port);
        } catch (URISyntaxException ex) {
            return null;
        }
    }
}
