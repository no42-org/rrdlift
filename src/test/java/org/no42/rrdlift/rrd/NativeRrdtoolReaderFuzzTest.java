/*
 * Copyright 2026 Ronny Trommer <ronny@no42.org>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package org.no42.rrdlift.rrd;

import com.code_intelligence.jazzer.api.FuzzedDataProvider;
import com.code_intelligence.jazzer.junit.FuzzTest;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.io.TempDir;

/**
 * Feeds the native reader damaged copies of the RRD fixtures.
 * `make test` replays the empty input and the saved inputs; `make fuzz` searches for new findings.
 * The saved input `negative-ring-index` makes an archive's row pointer negative.
 * It fails the replay when an unchecked exception escapes the reader.
 */
class NativeRrdtoolReaderFuzzTest {

    @TempDir
    static Path dir;

    /** The reader answers every file with an RrdFile or an IOException, never with another exception. */
    @FuzzTest(maxDuration = "5m")
    void readsOrRejects(FuzzedDataProvider data) throws IOException {
        byte[] rrd = Files.readAllBytes(
                Fixtures.path(data.pickValue(Fixtures.ARCHES), data.pickValue(Fixtures.FILES) + ".rrd"));
        // Random bytes almost never pass the header checks, so start from a valid file.
        // The empty input cuts nothing and overwrites nothing: it reads the fixture as it is.
        rrd = Arrays.copyOf(rrd, rrd.length - data.consumeInt(0, rrd.length));
        while (rrd.length > 0 && data.remainingBytes() > 0) {
            rrd[data.consumeInt(0, rrd.length - 1)] = data.consumeByte();
        }
        Path file = Files.write(dir.resolve("fuzzed.rrd"), rrd);
        try {
            NativeRrdtoolReader.read(file);
        } catch (IOException rejected) {
            // A damaged file is expected to be rejected this way.
        }
    }
}
