/*
 * Copyright 2026 Ronny Trommer <ronny@no42.org>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package org.no42.rrdlift.prom;

import java.io.IOException;

/**
 * A non-2xx answer to a remote write. 429 and 5xx are worth retrying; other 4xx are not. 401 and 403 mean the backend
 * refused the credentials; their body stays out of the message.
 */
public class WriteException extends IOException {

    private final int status;
    private final String body;

    public WriteException(int status, String body) {
        super("remote write failed with " + describe(status, body));
        this.status = status;
        this.body = body;
    }

    public int status() {
        return status;
    }

    public String body() {
        return body;
    }

    public boolean credentialsRejected() {
        return credentialsRejected(status);
    }

    public boolean retryable() {
        return status == 429 || status >= 500;
    }

    static boolean credentialsRejected(int status) {
        return status == 401 || status == 403;
    }

    /** "HTTP status: body" for messages. A proxy may echo the request's Authorization header in a 401 or 403 body. */
    static String describe(int status, String body) {
        return credentialsRejected(status) ? "HTTP " + status + " (response body withheld)" : "HTTP " + status + ": " + body;
    }
}
