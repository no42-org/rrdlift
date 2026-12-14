/*
 * Copyright 2026 Ronny Trommer <ronny@no42.org>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package org.no42.rrdlift.cli;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.no42.rrdlift.Main;
import org.no42.rrdlift.prom.FakeBackend;
import org.no42.rrdlift.repo.TestRepos;
import org.no42.rrdlift.rrd.Fixtures;

class PreflightCommandTest {

    @Test
    void scansRepositoryForOldestSampleAndPasses(@TempDir Path tmp) throws Exception {
        Path repo = TestRepos.create(tmp);
        try (FakeBackend backend = FakeBackend.start()) {
            int exit = Main.run("preflight", "--rrd-dir", repo.toString(),
                    "--write-url", backend.writeUrl().toString(), "--read-url", backend.readUrl().toString());
            assertThat(exit).isZero();
            long oldestProbeMs = backend.data().values().stream()
                    .mapToLong(m -> m.firstKey()).min().orElseThrow();
            assertThat(oldestProbeMs).isLessThan(System.currentTimeMillis() - 300L * 86400 * 1000);
        }
    }

    @Test
    void failsWhenBackendRejectsOldSamples(@TempDir Path tmp) throws Exception {
        Path repo = TestRepos.create(tmp);
        try (FakeBackend backend = FakeBackend.start()) {
            backend.rejectOlderThanMs(System.currentTimeMillis() - 3600_000L);
            int exit = Main.run("preflight", "--rrd-dir", repo.toString(),
                    "--write-url", backend.writeUrl().toString(), "--read-url", backend.readUrl().toString());
            assertThat(exit).isEqualTo(1);
        }
    }

    @Test
    void skipsUnreadableFileAndStillPasses(@TempDir Path tmp) throws Exception {
        Path repo = TestRepos.create(tmp);
        Path badDir = Files.createDirectories(repo.resolve("snmp/bad/store"));
        Files.writeString(badDir.resolve("ds.properties"), "x=bad\n");
        byte[] badRrd = Files.readAllBytes(Fixtures.path("aarch64", "icmp.rrd"));
        ByteBuffer buf = ByteBuffer.wrap(badRrd);
        buf.putLong(24, -1L);
        Files.write(badDir.resolve("bad.rrd"), badRrd);
        try (FakeBackend backend = FakeBackend.start()) {
            int exit = Main.run("preflight", "--rrd-dir", repo.toString(),
                    "--write-url", backend.writeUrl().toString(), "--read-url", backend.readUrl().toString());
            assertThat(exit).isZero();
        }
    }

    @Test
    void emptyRepositoryExitsOne(@TempDir Path tmp) throws Exception {
        try (FakeBackend backend = FakeBackend.start()) {
            int exit = Main.run("preflight", "--rrd-dir", tmp.toString(),
                    "--write-url", backend.writeUrl().toString(), "--read-url", backend.readUrl().toString());
            assertThat(exit).isEqualTo(1);
        }
    }

    @Test
    void missingUrlsExitWith64(@TempDir Path tmp) {
        assertThat(Main.run("preflight", "--rrd-dir", tmp.toString(), "--oldest-epoch", "1",
                "--read-url", "http://127.0.0.1:1")).isEqualTo(64);
        assertThat(Main.run("preflight", "--rrd-dir", tmp.toString(), "--oldest-epoch", "1",
                "--write-url", "http://127.0.0.1:1/api/v1/write")).isEqualTo(64);
    }

    @Test
    void bearerTokenFromFileReachesTheBackendAndNeverTheOutput(@TempDir Path tmp) throws Exception {
        String token = "s3cr3t-token";
        Path tokenFile = Files.writeString(tmp.resolve("token"), token + "\n");
        String oldest = Long.toString(System.currentTimeMillis() / 1000 - 3600);
        try (FakeBackend backend = FakeBackend.start()) {
            backend.requireAuthorization("Bearer " + token);
            String[] base = {"preflight", "--oldest-epoch", oldest,
                "--write-url", backend.writeUrl().toString(), "--read-url", backend.readUrl().toString()};

            Captured withToken = run(concat(base, "--bearer-token-file", tokenFile.toString()));
            assertThat(withToken.exit()).isZero();

            Captured without = run(base);
            assertThat(without.exit()).isEqualTo(1);
            assertThat(without.err()).contains("HTTP 401");

            Path wrongFile = Files.writeString(tmp.resolve("wrong"), "wr0ng-s3cr3t\n");
            Captured wrong = run(concat(base, "--bearer-token-file", wrongFile.toString()));
            assertThat(wrong.exit()).isEqualTo(1);
            assertThat(wrong.err()).contains("HTTP 401");

            assertThat(withToken.out() + withToken.err() + without.out() + without.err()).doesNotContain(token);
            assertThat(wrong.out() + wrong.err()).doesNotContain("wr0ng-s3cr3t");
        }
    }

    private record Captured(int exit, String out, String err) {}

    private static Captured run(String... args) {
        PrintStream originalOut = System.out;
        PrintStream originalErr = System.err;
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        System.setOut(new PrintStream(out, true));
        System.setErr(new PrintStream(err, true));
        try {
            return new Captured(Main.run(args), out.toString(), err.toString());
        } finally {
            System.setOut(originalOut);
            System.setErr(originalErr);
        }
    }

    private static String[] concat(String[] a, String... b) {
        String[] r = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, r, a.length, b.length);
        return r;
    }
}
