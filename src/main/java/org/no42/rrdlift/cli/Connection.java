/*
 * Copyright 2026 Ronny Trommer <ronny@no42.org>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package org.no42.rrdlift.cli;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.CharacterCodingException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Function;
import java.util.function.Supplier;
import org.no42.rrdlift.prom.BackendAuth;
import org.no42.rrdlift.prom.PromClient;
import picocli.CommandLine.Option;

/** Backend connection options shared by the commands. Secrets come from files or the environment, never argv. */
public final class Connection {

    @Option(names = "--write-url", description = "Remote-write endpoint, e.g. http://prometheus:9090/api/v1/write")
    URI writeUrl;

    @Option(names = "--read-url", description = "Prometheus HTTP API base, e.g. http://prometheus:9090")
    URI readUrl;

    @Option(names = "--org-id", description = "Tenant sent as X-Scope-OrgID (Cortex, Mimir)")
    String orgId;

    @Option(names = "--bearer-token-file", description = "File holding a bearer token for the backend "
            + "(else RRDLIFT_BEARER_TOKEN)")
    Path bearerTokenFile;

    @Option(names = "--basic-auth-user", description = "User for HTTP basic auth to the backend")
    String basicAuthUser;

    @Option(names = "--basic-auth-password-file", description = "File holding the basic auth password "
            + "(else RRDLIFT_BASIC_AUTH_PASSWORD)")
    Path basicAuthPasswordFile;

    /** The process environment; tests replace it because the real one cannot be changed in-process. */
    Function<String, String> env = System::getenv;

    /** Throws when the credential options are inconsistent or a secret is unusable; the message names no secret. */
    public PromClient client() throws IOException {
        return new PromClient(writeUrl, readUrl, orgId, auth());
    }

    private record Secret(String value, String source) {
        @Override
        public String toString() {
            return source;
        }
    }

    private BackendAuth auth() throws IOException {
        Secret token = secret(bearerTokenFile, "--bearer-token-file", "RRDLIFT_BEARER_TOKEN");
        // Validate first, so an empty token is reported as empty and not as a conflict with --basic-auth-user.
        BackendAuth bearer = token == null ? null : build(token, () -> BackendAuth.bearer(token.value()));
        if (basicAuthUser == null) {
            if (basicAuthPasswordFile != null) {
                throw new IOException("--basic-auth-password-file needs --basic-auth-user");
            }
            return bearer == null ? BackendAuth.NONE : bearer;
        }
        if (bearer != null) {
            // A stale RRDLIFT_BEARER_TOKEN would otherwise silently win or lose against --basic-auth-user.
            throw new IOException("use a bearer token (" + token.source() + ") or --basic-auth-user, not both");
        }
        Secret password = secret(basicAuthPasswordFile, "--basic-auth-password-file", "RRDLIFT_BASIC_AUTH_PASSWORD");
        if (password == null) {
            throw new IOException("--basic-auth-user needs --basic-auth-password-file or RRDLIFT_BASIC_AUTH_PASSWORD");
        }
        return build(password, () -> BackendAuth.basic(basicAuthUser, password.value()));
    }

    /** The file's stripped content, else the environment variable, else null. */
    private Secret secret(Path file, String option, String variable) throws IOException {
        if (file != null) {
            try {
                return new Secret(Files.readString(file).strip(), option + " " + file);
            } catch (CharacterCodingException e) {
                throw new IOException(option + " " + file + " is not UTF-8 text", e);
            } catch (IOException e) {
                throw new IOException(option + " " + file + " cannot be read (" + e.getClass().getSimpleName() + ")", e);
            }
        }
        String value = env.apply(variable);
        return value == null ? null : new Secret(value, variable);
    }

    private static BackendAuth build(Secret secret, Supplier<BackendAuth> factory) throws IOException {
        try {
            return factory.get();
        } catch (IllegalArgumentException e) {
            throw new IOException(e.getMessage() + " (secret from " + secret.source() + ")", e);
        }
    }
}
