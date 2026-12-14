/*
 * Copyright 2026 Ronny Trommer <ronny@no42.org>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package org.no42.rrdlift.prom;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/**
 * Credentials {@link PromClient} sends as the Authorization header on every request. The factories reject values that
 * cannot travel in a header, and neither their messages nor {@link #toString()} contain the secret.
 */
public final class BackendAuth {

    public static final BackendAuth NONE = new BackendAuth(null, "none");

    private final String header;
    private final String description;

    private BackendAuth(String header, String description) {
        this.header = header;
        this.description = description;
    }

    /** RFC 6750 bearer token; visible ASCII without spaces. */
    public static BackendAuth bearer(String token) {
        requireNonBlank(token, "bearer token");
        // The JDK echoes an invalid header value in its exception, so reject it here without the value.
        if (!token.chars().allMatch(c -> c > 0x20 && c < 0x7f)) {
            throw new IllegalArgumentException("bearer token contains spaces, control or non-ASCII characters");
        }
        return new BackendAuth("Bearer " + token, "bearer token");
    }

    /** RFC 7617 basic auth, UTF-8 encoded. The user must not contain a colon. */
    public static BackendAuth basic(String user, String password) {
        requireNonBlank(user, "basic auth user");
        requireNonBlank(password, "basic auth password");
        if (user.indexOf(':') >= 0) {
            throw new IllegalArgumentException("basic auth user must not contain ':'");
        }
        if (hasControl(user)) {
            throw new IllegalArgumentException("basic auth user contains control characters");
        }
        if (hasControl(password)) {
            throw new IllegalArgumentException("basic auth password contains control characters");
        }
        String encoded = Base64.getEncoder().encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8));
        return new BackendAuth("Basic " + encoded, "basic auth as " + user);
    }

    /** The Authorization header value, or null when no credentials are configured. */
    String header() {
        return header;
    }

    @Override
    public String toString() {
        return description;
    }

    private static void requireNonBlank(String value, String what) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("empty " + what);
        }
    }

    private static boolean hasControl(String s) {
        return s.chars().anyMatch(Character::isISOControl);
    }
}
