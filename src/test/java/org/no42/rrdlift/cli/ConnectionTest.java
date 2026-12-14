/*
 * Copyright 2026 Ronny Trommer <ronny@no42.org>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package org.no42.rrdlift.cli;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.no42.rrdlift.prom.FakeBackend;
import org.no42.rrdlift.prom.Selectors;
import org.no42.rrdlift.Main;
import picocli.CommandLine;
import picocli.CommandLine.Model.OptionSpec;

class ConnectionTest {

    static final String SECRET = "s3cr3t-value";
    static final String SELECTOR = Selectors.exact(Map.of("__name__", "x"));

    @TempDir
    Path tmp;

    FakeBackend backend;

    @BeforeEach
    void start() throws Exception {
        backend = FakeBackend.start();
    }

    @AfterEach
    void stop() {
        backend.close();
    }

    private Connection parse(Map<String, String> env, String... args) {
        Connection c = new Connection();
        new CommandLine(c).parseArgs(args);
        c.env = env::get;
        return c;
    }

    private Connection parse(String... args) {
        return parse(Map.of(), args);
    }

    private String file(String content) throws IOException {
        Path f = tmp.resolve("secret-" + System.nanoTime());
        Files.writeString(f, content);
        return f.toString();
    }

    private String read() {
        return backend.readUrl().toString();
    }

    @Test
    void bearerTokenFileWithTrailingNewline() throws Exception {
        backend.requireAuthorization("Bearer " + SECRET);
        parse("--read-url", read(), "--bearer-token-file", file(SECRET + "\n")).client().series(SELECTOR, 0, 1);
    }

    @Test
    void bearerTokenFromEnvironment() throws Exception {
        backend.requireAuthorization("Bearer " + SECRET);
        parse(Map.of("RRDLIFT_BEARER_TOKEN", SECRET), "--read-url", read()).client().series(SELECTOR, 0, 1);
    }

    @Test
    void basicAuthWithPasswordFile() throws Exception {
        backend.requireAuthorization("Basic dXNlcjpzM2NyM3QtdmFsdWU=");
        parse("--read-url", read(), "--basic-auth-user", "user", "--basic-auth-password-file", file(SECRET + "\n"))
                .client().series(SELECTOR, 0, 1);
    }

    @Test
    void basicAuthWithPasswordFromEnvironment() throws Exception {
        backend.requireAuthorization("Basic dXNlcjpzM2NyM3QtdmFsdWU=");
        parse(Map.of("RRDLIFT_BASIC_AUTH_PASSWORD", SECRET), "--read-url", read(), "--basic-auth-user", "user")
                .client().series(SELECTOR, 0, 1);
    }

    @Test
    void basicPasswordEnvironmentAloneIsIgnored() throws Exception {
        parse(Map.of("RRDLIFT_BASIC_AUTH_PASSWORD", SECRET), "--read-url", read()).client().series(SELECTOR, 0, 1);
    }

    @Test
    void passwordFileTakesPrecedenceOverEnvironment() throws Exception {
        backend.requireAuthorization("Basic dXNlcjpzM2NyM3QtdmFsdWU=");
        parse(Map.of("RRDLIFT_BASIC_AUTH_PASSWORD", "other"), "--read-url", read(), "--basic-auth-user", "user",
                "--basic-auth-password-file", file(SECRET)).client().series(SELECTOR, 0, 1);
    }

    @Test
    void bearerTokenAndBasicAuthTogetherFail() throws Exception {
        assertFails(parse(Map.of("RRDLIFT_BEARER_TOKEN", SECRET, "RRDLIFT_BASIC_AUTH_PASSWORD", SECRET),
                "--basic-auth-user", "user"), "not both");
        assertFails(parse("--bearer-token-file", file(SECRET), "--basic-auth-user", "user",
                "--basic-auth-password-file", file(SECRET)), "not both");
    }

    @Test
    void basicAuthUserWithoutPasswordFails() {
        assertFails(parse("--basic-auth-user", "user"), "RRDLIFT_BASIC_AUTH_PASSWORD");
    }

    @Test
    void passwordFileWithoutUserFails() throws Exception {
        assertFails(parse("--basic-auth-password-file", file(SECRET)), "--basic-auth-user");
    }

    @Test
    void blankTokenFails() throws Exception {
        assertFails(parse("--bearer-token-file", file(" \n")), "empty bearer token");
        assertFails(parse(Map.of("RRDLIFT_BEARER_TOKEN", ""), "--read-url", read()), "RRDLIFT_BEARER_TOKEN");
    }

    @Test
    void invalidSecretsFailWithoutEchoingThem() throws Exception {
        String bad = file(SECRET + "\n" + SECRET + "\n");
        assertFails(parse("--bearer-token-file", bad), bad);
        assertFails(parse(Map.of("RRDLIFT_BEARER_TOKEN", SECRET + "\r\n")), "RRDLIFT_BEARER_TOKEN");
        assertFails(parse("--basic-auth-user", "user", "--basic-auth-password-file", bad), bad);
    }

    @Test
    void invalidUserIsNotBlamedOnThePasswordSource() throws Exception {
        assertThatThrownBy(parse("--basic-auth-user", "a:b", "--basic-auth-password-file", file(SECRET))::client)
                .isInstanceOf(IOException.class)
                .hasMessageStartingWith("basic auth user must not contain ':'");
    }

    @Test
    void nonUtf8FileNamesThePath() throws Exception {
        Path f = tmp.resolve("latin1");
        Files.write(f, new byte[] {'a', (byte) 0xff, 'b'});
        assertFails(parse("--bearer-token-file", f.toString()), f.toString());
    }

    @Test
    void missingFileNamesTheOptionAndThePath() {
        String missing = tmp.resolve("missing").toString();
        assertFails(parse("--bearer-token-file", missing), "--bearer-token-file " + missing);
    }

    @Test
    void emptyBearerEnvironmentIsReportedAsEmptyNotAsAConflict() {
        assertFails(parse(Map.of("RRDLIFT_BEARER_TOKEN", "", "RRDLIFT_BASIC_AUTH_PASSWORD", SECRET),
                "--basic-auth-user", "user"), "empty bearer token");
    }

    @Test
    void everyBackendCommandTakesCredentialsAndNoneTakesASecretValue() {
        CommandLine main = new CommandLine(new Main());
        for (String name : new String[] {"preflight", "snapshot-labels", "backfill", "verify"}) {
            CommandLine sub = main.getSubcommands().get(name);
            assertThat(sub.getCommandSpec().findOption("--bearer-token-file")).as(name).isNotNull();
            assertThat(sub.getCommandSpec().findOption("--basic-auth-password-file")).as(name).isNotNull();
        }
        for (CommandLine sub : main.getSubcommands().values()) {
            for (OptionSpec o : sub.getCommandSpec().options()) {
                if (o.longestName().matches(".*(token|password|secret).*")) {
                    assertThat(o.longestName()).as("secret options take a file").endsWith("-file");
                }
            }
        }
    }

    private static void assertFails(Connection c, String messagePart) {
        assertThatThrownBy(c::client).isInstanceOf(IOException.class)
                .hasMessageContaining(messagePart)
                .message().doesNotContain(SECRET);
    }
}
