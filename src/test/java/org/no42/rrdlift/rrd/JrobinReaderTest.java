/*
 * Copyright 2026 Ronny Trommer <ronny@no42.org>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package org.no42.rrdlift.rrd;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import org.jrobin.core.RrdDb;
import org.jrobin.core.RrdDef;
import org.jrobin.core.Sample;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JrobinReaderTest {

    static final long T0 = 1_700_000_100L - 1_700_000_100L % 300;

    /** Gauge g = i and counter c = 1000 + 300 i, updated 100 s after each boundary, 20 updates. */
    static Path create(Path dir) throws Exception {
        Path file = dir.resolve("g.jrb");
        RrdDef def = new RrdDef(file.toString(), T0, 300);
        def.addDatasource("g", "GAUGE", 600, Double.NaN, Double.NaN);
        def.addDatasource("c", "COUNTER", 600, 0, Double.NaN);
        def.addArchive("AVERAGE", 0.5, 1, 10);
        def.addArchive("MAX", 0.5, 12, 5);
        RrdDb db = new RrdDb(def);
        for (int i = 1; i <= 20; i++) {
            Sample s = db.createSample(T0 + 300L * i + 100);
            s.setValue(0, i);
            s.setValue(1, 1000 + 300.0 * i);
            s.update();
        }
        db.close();
        return file;
    }

    @Test
    void readsDefinitionsStateAndRowsOldestFirst(@TempDir Path tmp) throws Exception {
        RrdFile rrd = JrobinReader.read(create(tmp));

        assertThat(rrd.version()).isEqualTo("JRobin, version 0.1");
        assertThat(rrd.step()).isEqualTo(300);
        assertThat(rrd.lastUpdate()).isEqualTo(T0 + 6100);
        assertThat(rrd.dataSources()).extracting(DataSource::name).containsExactly("g", "c");
        assertThat(rrd.dataSources()).extracting(DataSource::type).containsExactly("GAUGE", "COUNTER");

        DataSource c = rrd.dataSources().get(1);
        assertThat(c.heartbeat()).isEqualTo(600);
        assertThat(c.lastValue()).isEqualTo(7000.0);
        assertThat(c.pdpValue()).isEqualTo(100.0);

        Archive avg = rrd.archives().get(0);
        assertThat(avg.cf()).isEqualTo("AVERAGE");
        assertThat(avg.pdpPerRow()).isEqualTo(1);
        assertThat(avg.rows()).hasNumberOfRows(10);
        assertThat(avg.endTime(rrd.step(), rrd.lastUpdate())).isEqualTo(T0 + 6000);
        // oldest first: gauge rows increase, newest row is the step ending at T0 + 6000
        assertThat(avg.rows()[0][0]).isLessThan(avg.rows()[9][0]);
        assertThat(avg.rows()[9][0]).isBetween(19.0, 20.0);
        assertThat(avg.rows()[9][1]).isEqualTo(1.0);
        assertThat(rrd.archives().get(1).cf()).isEqualTo("MAX");
    }

    static final String DO_NOT_FIT = "header counts do not fit the file size";

    /** Archive {@code a} of a {@link #create} file: two data sources, 10 rows then 5 rows. */
    static int archiveAt(int a) {
        int first = JrobinReader.HEADER_BYTES + 2 * JrobinReader.DS_BYTES;
        return a == 0 ? first : first + JrobinReader.ARCHIVE_BYTES + 2 * (JrobinReader.ARCHIVE_DS_BYTES + 10 * 8);
    }

    /** The row count is the last int of an archive definition. */
    static int rowsAt(int a) {
        return archiveAt(a) + JrobinReader.ARCHIVE_BYTES - Integer.BYTES;
    }

    /** Copy of {@code file} with a big-endian int written at {@code offset}, as JRobin 1.6 stores numbers. */
    static Path patchInt(Path file, int offset, int value) throws IOException {
        byte[] bytes = Files.readAllBytes(file);
        ByteBuffer.wrap(bytes).putInt(offset, value);
        Path out = file.resolveSibling("patched-" + offset + "-" + value + ".jrb");
        Files.write(out, bytes);
        return out;
    }

    @Test
    void layoutSizesAddUpToARealFile(@TempDir Path tmp) throws Exception {
        long archives = 2L * JrobinReader.ARCHIVE_BYTES + 2 * 2 * JrobinReader.ARCHIVE_DS_BYTES + (10 + 5) * 2 * 8;
        assertThat(Files.size(create(tmp)))
                .isEqualTo(JrobinReader.HEADER_BYTES + 2 * JrobinReader.DS_BYTES + archives);
    }

    @Test
    void rejectsFileOneByteShort(@TempDir Path tmp) throws Exception {
        byte[] bytes = Files.readAllBytes(create(tmp));
        Path cut = tmp.resolve("cut.jrb");
        Files.write(cut, Arrays.copyOf(bytes, bytes.length - 1));
        assertThatThrownBy(() -> JrobinReader.read(cut))
                .isInstanceOf(IOException.class)
                .hasMessageContaining(DO_NOT_FIT);
    }

    @Test
    void rejectsHugeRowCountWithoutAllocating(@TempDir Path tmp) throws Exception {
        Path valid = create(tmp);
        for (int rows : new int[] {1_000_000, Integer.MAX_VALUE, -1}) {
            Path file = patchInt(valid, rowsAt(1), rows);
            assertThatThrownBy(() -> JrobinReader.read(file)).as("row count %d", rows)
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining(DO_NOT_FIT);
        }
    }

    @Test
    void rejectsHugeRowCountInAnEarlierArchive(@TempDir Path tmp) throws Exception {
        // JRobin places each archive after the previous one's rows, so a bigger row count here pushes the
        // last archive past the end of the file. JRobin then fails on its own before the reader checks rows.
        Path valid = create(tmp);
        for (int rows : new int[] {1_000_000, Integer.MAX_VALUE, -1}) {
            Path file = patchInt(valid, rowsAt(0), rows);
            assertThatThrownBy(() -> JrobinReader.read(file)).as("row count %d", rows)
                    .isInstanceOf(IOException.class);
        }
    }

    @Test
    void rejectsHugeOrNegativeCounts(@TempDir Path tmp) throws Exception {
        Path valid = create(tmp);
        int dsCountAt = JrobinReader.DS_COUNT_AT;
        int arcCountAt = JrobinReader.ARC_COUNT_AT;
        int[][] cases = {
            {dsCountAt, Integer.MAX_VALUE}, {dsCountAt, -1},
            {arcCountAt, Integer.MAX_VALUE}, {arcCountAt, -1},
        };
        for (int[] c : cases) {
            Path file = patchInt(valid, c[0], c[1]);
            assertThatThrownBy(() -> JrobinReader.read(file)).as("count %d at %d", c[1], c[0])
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining(DO_NOT_FIT);
        }
    }

    @Test
    void rejectsCountsWhoseSizeOverflowsALong(@TempDir Path tmp) throws Exception {
        // The definitions would take more than Long.MAX_VALUE bytes; unchecked arithmetic wraps negative.
        Path file = patchInt(patchInt(create(tmp), JrobinReader.DS_COUNT_AT, Integer.MAX_VALUE),
                JrobinReader.ARC_COUNT_AT, 214_748_359);
        assertThatThrownBy(() -> JrobinReader.read(file))
                .isInstanceOf(IOException.class)
                .hasMessageContaining(DO_NOT_FIT);
    }

    @Test
    void rejectsZeroDataSources(@TempDir Path tmp) throws Exception {
        Path file = patchInt(create(tmp), JrobinReader.DS_COUNT_AT, 0);
        assertThatThrownBy(() -> JrobinReader.read(file))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("header has no data sources");
    }

    @Test
    void readsZeroArchives(@TempDir Path tmp) throws Exception {
        RrdFile rrd = JrobinReader.read(patchInt(create(tmp), JrobinReader.ARC_COUNT_AT, 0));
        assertThat(rrd.dataSources()).hasSize(2);
        assertThat(rrd.archives()).isEmpty();
    }

    @Test
    void rejectsFilesThatAreNotJrobin(@TempDir Path tmp) throws Exception {
        for (int length : new int[] {10, 400}) {
            Path file = tmp.resolve("garbage-" + length + ".jrb");
            Files.write(file, new byte[length]);
            assertThatThrownBy(() -> JrobinReader.read(file)).as("%d zero bytes", length)
                    .isInstanceOf(IOException.class)
                    .hasMessageContaining("not a JRobin RRD file");
        }
    }

    @Test
    void rejectsFileCutInsideTheHeader(@TempDir Path tmp) throws Exception {
        byte[] bytes = Files.readAllBytes(create(tmp));
        Path cut = tmp.resolve("cut-header.jrb");
        Files.write(cut, Arrays.copyOf(bytes, JrobinReader.HEADER_BYTES - 1));
        assertThatThrownBy(() -> JrobinReader.read(cut))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("not a JRobin RRD file");
    }
}
