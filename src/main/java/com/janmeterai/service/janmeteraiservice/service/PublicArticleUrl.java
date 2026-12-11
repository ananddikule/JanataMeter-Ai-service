package com.janmeterai.service.janmeteraiservice.service;

import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

final class PublicArticleUrl {
    private static final Set<String> TRACKING = Set.of("fbclid", "gclid", "mc_cid", "mc_eid", "ref", "ref_src");
    private PublicArticleUrl() {}

    static URI validate(String value) {
        try {
            URI uri = URI.create(value == null ? "" : value.trim());
            if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                    || uri.getHost() == null || uri.getUserInfo() != null || uri.getPort() > 0) {
                throw new IllegalArgumentException("Only standard public HTTP(S) article URLs are allowed");
            }
            for (InetAddress address : InetAddress.getAllByName(uri.getHost())) {
                if (!isPublic(address)) {
                    throw new IllegalArgumentException("Private or local article URLs are not allowed");
                }
            }
            return uri;
        } catch (UnknownHostException | IllegalArgumentException exception) {
            throw new IllegalArgumentException("Article URL is not publicly reachable", exception);
        }
    }

    private static boolean isPublic(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) return false;
        byte[] bytes = address.getAddress();
        if (bytes.length == 4) {
            int first = bytes[0] & 255, second = bytes[1] & 255;
            return !(first == 0 || first == 10 || first == 127 || (first == 100 && second >= 64 && second <= 127)
                    || (first == 169 && second == 254) || (first == 172 && second >= 16 && second <= 31)
                    || (first == 192 && second == 168) || first >= 224);
        }
        return (bytes[0] & 0xfe) != 0xfc;
    }

    static String canonical(String value) {
        URI uri = validate(value).normalize();
        String query = uri.getRawQuery();
        if (query != null) {
            query = Arrays.stream(query.split("&"))
                    .filter(part -> {
                        String key = part.split("=", 2)[0].toLowerCase(Locale.ROOT);
                        return !key.startsWith("utm_") && !TRACKING.contains(key);
                    })
                    .sorted().reduce((a, b) -> a + "&" + b).orElse(null);
        }
        try {
            return new URI(uri.getScheme().toLowerCase(Locale.ROOT), null, uri.getHost().toLowerCase(Locale.ROOT),
                    -1, uri.getPath() == null || uri.getPath().isBlank() ? "/" : uri.getPath(), query, null).toString();
        } catch (URISyntaxException exception) {
            throw new IllegalArgumentException("Article URL could not be normalized", exception);
        }
    }

    static String hash(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception exception) {
            throw new IllegalStateException("SHA-256 is unavailable", exception);
        }
    }
}
