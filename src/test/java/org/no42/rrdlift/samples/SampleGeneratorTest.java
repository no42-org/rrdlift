/*
 * Copyright 2026 Ronny Trommer <ronny@no42.org>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package org.no42.rrdlift.samples;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.DoubleStream;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.FieldSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.no42.rrdlift.rrd.Archive;
import org.no42.rrdlift.rrd.DataSource;
import org.no42.rrdlift.rrd.DumpXmlParser;
import org.no42.rrdlift.rrd.Fixtures;
import org.no42.rrdlift.rrd.NativeRrdtoolReader;
import org.no42.rrdlift.rrd.RrdFile;
import org.no42.rrdlift.rrd.RrdOpener;

class SampleGeneratorTest {

    static final double NaN = Double.NaN;
    static final long L = 1_800_000; // multiple of 300 and 3600

    static Map<Long, Double> points(Series s) {
        Map<Long, Double> m = new TreeMap<>();
        for (int i = 0; i < s.size(); i++) {
            m.put(s.timesMs()[i] / 1000, s.values()[i]);
        }
        return m;
    }

    /** A1: pdp 1, 4 rows ending at L. A2: AVERAGE pdp 12, 3 rows. A3: MAX pdp 12 (ignored). */
    static RrdFile synthetic(String type, double lastValue, double pdpValue, long lastUpdate,
                             double[] a1, double[] a2) {
        DataSource ds = new DataSource("x", type, 600, 0, NaN, lastValue, pdpValue, 0);
        return new RrdFile("0003", 300, lastUpdate, List.of(ds), List.of(
                new Archive("AVERAGE", 1, 0.5, column(a1)),
                new Archive("AVERAGE", 12, 0.5, column(a2)),
                new Archive("MAX", 12, 0.5, column(new double[] {99, 99, 99}))));
    }

    /** Gauge samples every 300 s over (end - span, end] with value v, as a time-to-value map. */
    static Map<Long, Double> filled(long end, long span, double v) {
        Map<Long, Double> m = new TreeMap<>();
        for (long t = end - span + 300; t <= end; t += 300) {
            m.put(t, v);
        }
        return m;
    }

    /** Counter samples every 300 s over [end - span, end], falling by rate per second from cEnd at end. */
    static Map<Long, Double> ramp(long end, long span, double cEnd, double rate) {
        Map<Long, Double> m = new TreeMap<>();
        for (long t = end - span; t <= end; t += 300) {
            m.put(t, cEnd - rate * (end - t));
        }
        return m;
    }

    @SafeVarargs
    static Map<Long, Double> merged(Map<Long, Double>... parts) {
        Map<Long, Double> m = new TreeMap<>();
        for (Map<Long, Double> part : parts) {
            m.putAll(part);
        }
        return m;
    }

    static double[][] column(double[] v) {
        double[][] rows = new double[v.length][];
        for (int i = 0; i < v.length; i++) {
            rows[i] = new double[] {v[i]};
        }
        return rows;
    }

    @Test
    void stitchesFinestFirstAndIgnoresMax() {
        RrdFile rrd = synthetic("GAUGE", 5, 0, L, new double[] {1.1, 1.2, 1.3, 1.4}, new double[] {2.1, 2.2, 2.3});
        Series s = SampleGenerator.generate(rrd, Pass.ALL).get(0);
        assertThat(s.counter()).isFalse();
        assertThat(points(s)).isEqualTo(merged(
                filled(L - 7200, 3600, 2.1), filled(L - 3600, 3600, 2.2), filled(L - 1200, 2400, 2.3),
                Map.of(L - 900, 1.1, L - 600, 1.2, L - 300, 1.3, L, 1.4)));
        assertThat(s.size()).isEqualTo(36);
    }

    @Test
    void fillsHourlyGaugeRowsAtTheBaseStep() {
        RrdFile rrd = gaugeFile(new Archive("AVERAGE", 12, 0.5, column(new double[] {2.1, 2.2, 2.3})));
        Map<Long, Double> p = points(SampleGenerator.generate(rrd, Pass.ALL).get(0));
        assertThat(p).isEqualTo(merged(
                filled(L - 7200, 3600, 2.1), filled(L - 3600, 3600, 2.2), filled(L, 3600, 2.3)));
        assertThat(p.keySet().iterator().next()).isEqualTo(L - 10500);
    }

    @Test
    void fillsDailyGaugeRowsAtTheBaseStep() {
        RrdFile rrd = gaugeFile(new Archive("AVERAGE", 288, 0.5, column(new double[] {3.0})));
        Map<Long, Double> p = points(SampleGenerator.generate(rrd, Pass.ALL).get(0));
        long dayEnd = L - L % 86400; // a 1-day row ends on a multiple of its span
        assertThat(p).hasSize(288).isEqualTo(filled(dayEnd, 86400, 3.0));
        assertThat(p.keySet().iterator().next()).isEqualTo(dayEnd - 86100);
    }

    @Test
    void unknownGaugeRowWritesNothing() {
        RrdFile rrd = gaugeFile(new Archive("AVERAGE", 12, 0.5, column(new double[] {2.1, NaN, 2.3})));
        Map<Long, Double> p = points(SampleGenerator.generate(rrd, Pass.ALL).get(0));
        assertThat(p).isEqualTo(merged(filled(L - 7200, 3600, 2.1), filled(L, 3600, 2.3)));
        assertThat(p.keySet()).noneMatch(t -> t > L - 7200 && t <= L - 3600);
    }

    /** One GAUGE data source updated at L, with the given archives. */
    static RrdFile gaugeFile(Archive... archives) {
        DataSource ds = new DataSource("x", "GAUGE", 600, 0, NaN, 5, 0, 0);
        return new RrdFile("0003", 300, L, List.of(ds), List.of(archives));
    }

    @Test
    void finestResolutionSkipsLongerPredictionArchive() {
        double[] prediction = {77, 77, 77, 77, 77, 77, 77, 77};
        RrdFile rrd = gaugeFile(
                new Archive("AVERAGE", 1, 0.5, column(new double[] {1.1, 1.2, 1.3, 1.4})),
                new Archive("HWPREDICT", 1, 0, column(prediction)),
                new Archive("DEVPREDICT", 1, 0, column(prediction)),
                new Archive("AVERAGE", 12, 0.5, column(new double[] {2.1, 2.2, 2.3})));
        assertThat(points(SampleGenerator.generate(rrd, Pass.ALL).get(0))).isEqualTo(merged(
                filled(L - 7200, 3600, 2.1), filled(L - 3600, 3600, 2.2), filled(L - 1200, 2400, 2.3),
                Map.of(L - 900, 1.1, L - 600, 1.2, L - 300, 1.3, L, 1.4)));
        assertThat(SampleGenerator.oldestSampleTime(rrd)).isEqualTo(L - 10800);
    }

    @Test
    void finestResolutionUsesLongerAverageArchive() {
        RrdFile rrd = gaugeFile(
                new Archive("AVERAGE", 1, 0.5, column(new double[] {1.1, 1.2, 1.3, 1.4})),
                new Archive("MAX", 1, 0.5, column(new double[] {1.3, 1.4})));
        assertThat(points(SampleGenerator.generate(rrd, Pass.ALL).get(0))).containsExactly(
                Map.entry(L - 900, 1.1), Map.entry(L - 600, 1.2), Map.entry(L - 300, 1.3), Map.entry(L, 1.4));
    }

    @ParameterizedTest
    @ValueSource(strings = {"MIN", "MAX", "LAST", "FIRST", "TOTAL"})
    void finestResolutionUsesLongerMeasuredArchive(String cf) {
        RrdFile rrd = gaugeFile(
                new Archive("AVERAGE", 1, 0.5, column(new double[] {1.3, 1.4})),
                new Archive(cf, 1, 0.5, column(new double[] {1.1, 1.2, 1.3, 1.4})));
        assertThat(points(SampleGenerator.generate(rrd, Pass.ALL).get(0))).containsExactly(
                Map.entry(L - 900, 1.1), Map.entry(L - 600, 1.2), Map.entry(L - 300, 1.3), Map.entry(L, 1.4));
    }

    @Test
    void predictionOnlyFileFallsBackToCoarseAverage() {
        RrdFile rrd = gaugeFile(
                new Archive("HWPREDICT", 1, 0, column(new double[] {77, 77, 77, 77})),
                new Archive("AVERAGE", 12, 0.5, column(new double[] {2.1, 2.2, 2.3})));
        assertThat(points(SampleGenerator.generate(rrd, Pass.ALL).get(0))).isEqualTo(merged(
                filled(L - 7200, 3600, 2.1), filled(L - 3600, 3600, 2.2), filled(L, 3600, 2.3)));
    }

    @Test
    void reconstructsCounterBackwardsFromLastDs() {
        RrdFile rrd = synthetic("COUNTER", 10000, 50, L + 100,
                new double[] {1, 2, NaN, 4}, new double[] {0.5, 0.25, 7});
        Series s = SampleGenerator.generate(rrd, Pass.ALL).get(0);
        assertThat(s.counter()).isTrue();
        // Row boundaries: L - 10800 -11650, L - 7200 -9850, L - 3600 -8950, L - 1200 7850, L - 900 8150,
        // L - 600 8750, L - 300 8750, L 9950, anchor L + 100 10000. Coarse rows fill every 300 s in between.
        assertThat(points(s)).isEqualTo(merged(
                ramp(L - 7200, 3600, -9850, 0.5), ramp(L - 3600, 3600, -8950, 0.25), ramp(L - 1200, 2400, 7850, 7),
                ramp(L - 900, 300, 8150, 1), ramp(L - 600, 300, 8750, 2), ramp(L, 300, 9950, 4),
                Map.of(L + 100, 10000.0)));
    }

    @Test
    void fillsDailyCounterRowsAtTheBaseStep() {
        long dayEnd = L - L % 86400;
        DataSource ds = new DataSource("x", "COUNTER", 600, 0, NaN, NaN, NaN, 0);
        RrdFile rrd = new RrdFile("0003", 300, dayEnd, List.of(ds), List.of(
                new Archive("AVERAGE", 288, 0.5, column(new double[] {2.0}))));
        Series s = SampleGenerator.generate(rrd, Pass.ALL).get(0);
        assertThat(s.size()).isEqualTo(289);
        assertThat(s.timesMs()[0]).isEqualTo((dayEnd - 86400) * 1000);
        for (int i = 1; i < s.size(); i++) {
            assertThat(s.timesMs()[i] - s.timesMs()[i - 1]).isEqualTo(300_000);
            assertThat(s.values()[i] - s.values()[i - 1]).isEqualTo(600.0);
        }
    }

    @Test
    void unknownLastDsAnchorsAtZeroWithoutNaN() {
        RrdFile rrd = synthetic("DERIVE", NaN, NaN, L, new double[] {1, 1, 1, 1}, new double[] {NaN, NaN, NaN});
        Map<Long, Double> p = points(SampleGenerator.generate(rrd, Pass.ALL).get(0));
        assertThat(p).doesNotContainKey(L + 100).containsEntry(L, 0.0).containsEntry(L - 1200, -1200.0);
        assertThat(p.values()).noneMatch(v -> Double.isNaN(v));
    }

    @Test
    void skipsAbsoluteDataSources() {
        RrdFile rrd = synthetic("ABSOLUTE", 1, 0, L, new double[] {1, 1, 1, 1}, new double[] {1, 1, 1});
        assertThat(SampleGenerator.generate(rrd, Pass.ALL)).isEmpty();
        assertThat(SampleGenerator.supported(rrd.dataSources().get(0))).isFalse();
    }

    static RrdFile fixture(String arch, String name) throws Exception {
        try (InputStream in = Files.newInputStream(Fixtures.path(arch, name + ".xml"))) {
            return DumpXmlParser.parse(in);
        }
    }

    @ParameterizedTest
    @FieldSource("org.no42.rrdlift.rrd.Fixtures#ARCHES")
    void counterDeltasMatchRawUpdatesAndAnchorIsExact(String arch) throws Exception {
        RrdFile rrd = fixture(arch, "grp");
        List<Series> series = SampleGenerator.generate(rrd, Pass.ALL);
        List<String> raw = Files.readAllLines(Fixtures.path(arch, "grp.raw"));
        // Filled coarse rows are also 300 s apart but carry the row's average rate, so compare the finest archive only.
        Archive finest = SampleGenerator.selectArchives(rrd).get(0);
        long fineStart = finest.rowTime(0, rrd.step(), rrd.lastUpdate()) - rrd.step();
        // fields: t, ifInOctets(32-bit), ifOutOctets, ifHCInOctets, ifHCOutOctets, ifInErrors, ifInDiscards, ...
        for (int ds : new int[] {0, 2, 4}) {
            Map<Long, Double> p = points(series.get(ds));
            assertThat(p.get(rrd.lastUpdate())).isEqualTo(rrd.dataSources().get(ds).lastValue());
            int compared = 0;
            for (int i = 1; i < raw.size(); i++) {
                String[] prev = raw.get(i - 1).split(":");
                String[] cur = raw.get(i).split(":");
                long t0 = Long.parseLong(prev[0]);
                long t1 = Long.parseLong(cur[0]);
                if (t0 < fineStart || t1 - t0 != 300 || !p.containsKey(t0) || !p.containsKey(t1)) {
                    continue;
                }
                BigInteger d = new BigInteger(cur[ds + 1]).subtract(new BigInteger(prev[ds + 1]));
                if (ds == 0 && d.signum() < 0) {
                    d = d.add(BigInteger.ONE.shiftLeft(32).subtract(BigInteger.ONE)); // rrdtool wraps 32-bit counters with 2^32-1 (verified on 1.7.2 and 1.8.0)
                }
                double expected = d.doubleValue();
                double actual = p.get(t1) - p.get(t0);
                double tol = Math.max(1e-9 * Math.abs(expected), 2 * Math.ulp(p.get(t1)));
                assertThat(Math.abs(actual - expected)).as("ds %d at %d", ds, t1).isLessThanOrEqualTo(tol);
                compared++;
            }
            assertThat(compared).as("compared intervals for ds %d", ds).isGreaterThan(1000);
        }
    }

    @Test
    void counterIncreasesAcrossTheSevenDaySeam() throws Exception {
        RrdFile rrd = fixture("aarch64", "grp");
        Archive fine = rrd.archives().stream().filter(a -> a.pdpPerRow() == 1).findFirst().orElseThrow();
        long coverageStart = fine.rowTime(0, rrd.step(), rrd.lastUpdate()) - rrd.step();
        long hourBefore = coverageStart - Math.floorMod(coverageStart, 3600L);
        assertThat(hourBefore).isLessThan(coverageStart);
        int ds = 2; // ifHCInOctets
        assertThat(rrd.dataSources().get(ds).name()).isEqualTo("ifHCInOctets");
        Map<Long, Double> p = points(SampleGenerator.generate(rrd, Pass.ALL).get(ds));
        assertThat(p).containsKeys(coverageStart, hourBefore);
        assertThat(p.get(coverageStart) - p.get(hourBefore)).isGreaterThan(0);
    }

    @ParameterizedTest
    @FieldSource("org.no42.rrdlift.rrd.Fixtures#ARCHES")
    void oldestSampleTimeIsNoLaterThanAnySample(String arch) throws Exception {
        RrdFile rrd = fixture(arch, "grp");
        long oldest = Long.MAX_VALUE;
        for (Series s : SampleGenerator.generate(rrd, Pass.ALL)) {
            if (s.size() > 0) {
                oldest = Math.min(oldest, s.timesMs()[0] / 1000);
            }
        }
        assertThat(SampleGenerator.oldestSampleTime(rrd)).isLessThanOrEqualTo(oldest);
    }

    @ParameterizedTest
    @FieldSource("org.no42.rrdlift.rrd.Fixtures#ARCHES")
    void passesSplitSamplesAtSevenDays(String arch) throws Exception {
        RrdFile rrd = fixture(arch, "grp");
        long cut = (rrd.lastUpdate() - Pass.RECENT_SECONDS) * 1000;
        for (int ds = 0; ds < rrd.dataSources().size(); ds++) {
            Series all = SampleGenerator.generate(rrd, Pass.ALL).get(ds);
            Series recent = SampleGenerator.generate(rrd, Pass.RECENT).get(ds);
            Series older = SampleGenerator.generate(rrd, Pass.OLDER).get(ds);
            assertThat(recent.size() + older.size()).isEqualTo(all.size());
            assertThat(java.util.Arrays.stream(recent.timesMs())).allMatch(t -> t > cut);
            assertThat(java.util.Arrays.stream(older.timesMs())).allMatch(t -> t <= cut);
        }
    }

    @ParameterizedTest
    @FieldSource("org.no42.rrdlift.rrd.Fixtures#ARCHES")
    void timesStrictlyIncreaseAndThePassesSplitAll(String arch) throws Exception {
        for (String name : Fixtures.FILES) {
            RrdFile rrd = NativeRrdtoolReader.read(Fixtures.path(arch, name + ".rrd"));
            List<Series> all = SampleGenerator.generate(rrd, Pass.ALL);
            List<Series> recent = SampleGenerator.generate(rrd, Pass.RECENT);
            List<Series> older = SampleGenerator.generate(rrd, Pass.OLDER);
            for (int i = 0; i < all.size(); i++) {
                long[] times = all.get(i).timesMs();
                for (int j = 1; j < times.length; j++) {
                    assertThat(times[j]).as("%s %s sample %d", name, all.get(i).dsName(), j).isGreaterThan(times[j - 1]);
                }
                assertThat(LongStream.concat(Arrays.stream(older.get(i).timesMs()), Arrays.stream(recent.get(i).timesMs())).toArray())
                        .containsExactly(times);
                assertThat(DoubleStream.concat(Arrays.stream(older.get(i).values()), Arrays.stream(recent.get(i).values())).toArray())
                        .containsExactly(all.get(i).values());
            }
        }
    }

    /** count() must report exactly what generate(rrd, Pass.ALL) produces, per data source. */
    static void assertCountMatchesGenerate(RrdFile rrd) {
        Map<String, SampleGenerator.SampleCount> counts = SampleGenerator.count(rrd);
        List<Series> series = SampleGenerator.generate(rrd, Pass.ALL);
        assertThat(counts.keySet()).containsExactlyInAnyOrderElementsOf(series.stream().map(Series::dsName).toList());
        for (Series s : series) {
            SampleGenerator.SampleCount c = counts.get(s.dsName());
            assertThat(c.samples()).as(s.dsName()).isEqualTo(s.size());
            assertThat(c.firstSec()).as(s.dsName()).isEqualTo(s.size() > 0 ? s.timesMs()[0] / 1000 : Long.MAX_VALUE);
        }
    }

    static Stream<Arguments> dumpFixtures() {
        return Fixtures.ARCHES.stream().flatMap(a -> Fixtures.FILES.stream()
                .map(f -> Arguments.of(a, f)));
    }

    static Stream<Path> layoutFixtures() throws Exception {
        try (Stream<Path> files = Files.walk(Path.of("src/test/resources/fixtures/layouts"))) {
            return files.filter(p -> p.toString().endsWith(".rrd") || p.toString().endsWith(".jrb"))
                    .sorted().toList().stream();
        }
    }

    @ParameterizedTest
    @MethodSource("dumpFixtures")
    void countMatchesGenerateOnFixtures(String arch, String name) throws Exception {
        assertCountMatchesGenerate(fixture(arch, name));
    }

    @ParameterizedTest
    @MethodSource("layoutFixtures")
    void countMatchesGenerateOnLayoutFixtures(Path file) throws Exception {
        assertCountMatchesGenerate(new RrdOpener(RrdOpener.Mode.NATIVE, null).open(file));
    }

    @Test
    void countMatchesGenerateWhenCounterRowsHaveAGap() {
        assertCountMatchesGenerate(synthetic("COUNTER", 1000, 10, L + 100,
                new double[] {1, NaN, 1, 1}, new double[] {2, NaN, 2}));
    }

    @Test
    void countMatchesGenerateForCounterWithoutLastValue() {
        assertCountMatchesGenerate(synthetic("COUNTER", NaN, NaN, L + 100,
                new double[] {1, 1, 1, 1}, new double[] {2, 2, 2}));
    }

    @Test
    void countMatchesGenerateWhenLastUpdateIsOnARowEnd() {
        RrdFile rrd = synthetic("COUNTER", 1000, 0, L, new double[] {1, 1, 1, 1}, new double[] {2, 2, 2});
        assertCountMatchesGenerate(rrd);
        assertThat(SampleGenerator.count(rrd).get("x").samples()).isEqualTo(37);
    }

    @ParameterizedTest
    @FieldSource("org.no42.rrdlift.rrd.Fixtures#ARCHES")
    void countOfEmptyFileIsZero(String arch) throws Exception {
        RrdFile rrd = fixture(arch, "empty");
        assertCountMatchesGenerate(rrd);
        assertThat(SampleGenerator.count(rrd).values())
                .allSatisfy(c -> assertThat(c).isEqualTo(new SampleGenerator.SampleCount(0, Long.MAX_VALUE)));
    }
}
