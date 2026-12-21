/*
 * Copyright 2026 Ronny Trommer <ronny@no42.org>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package org.no42.rrdlift.verify;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.PrintStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.no42.rrdlift.Main;
import org.no42.rrdlift.backfill.Backfiller;
import org.no42.rrdlift.backfill.Checkpoint;
import org.no42.rrdlift.backfill.RateLimiter;
import org.no42.rrdlift.labels.LabelIndex;
import org.no42.rrdlift.plan.Plan;
import org.no42.rrdlift.plan.PlanEntry;
import org.no42.rrdlift.plan.PlanFile;
import org.no42.rrdlift.plan.EntryClass;
import org.no42.rrdlift.plan.Planner;
import org.no42.rrdlift.prom.FakeBackend;
import org.no42.rrdlift.prom.PromClient;
import org.no42.rrdlift.repo.TestRepos;
import org.no42.rrdlift.rrd.RrdOpener;

class VerifierTest {

    static final RrdOpener OPENER = new RrdOpener(RrdOpener.Mode.NATIVE, null);

    @TempDir
    Path tmp;
    FakeBackend backend;
    PromClient client;
    Plan plan;

    @BeforeEach
    void backfill() throws Exception {
        backend = FakeBackend.start();
        client = new PromClient(backend.writeUrl(), backend.readUrl(), null);
        plan = Planner.plan(TestRepos.create(tmp.resolve("rrd")), OPENER, new LabelIndex(), null, false);
        try (PrintStream sink = new PrintStream(PrintStream.nullOutputStream())) {
            new Backfiller(client, OPENER, new Checkpoint(tmp), new RateLimiter(0), 2, 2000, 0, n -> { }, sink)
                    .run(PlanFile.of(plan), false);
        }
    }

    @AfterEach
    void stop() throws Exception {
        backend.close();
    }

    List<String> allFiles() {
        return List.copyOf(plan.writableByFile().keySet());
    }

    Map<String, String> labels(String dsName) {
        return plan.entries().stream().filter(p -> dsName.equals(p.dsName())).findFirst().orElseThrow().labels();
    }

    TreeMap<Long, Double> stored(String dsName) {
        return backend.data().get(labels(dsName));
    }

    @Test
    void cleanBackfillVerifies() throws Exception {
        Verifier.Report r = new Verifier(client, OPENER, 0).verify(PlanFile.of(plan), f -> true);
        assertThat(r.firstMismatches()).isEmpty();
        assertThat(r.files()).isEqualTo(3);
        assertThat(r.samples()).isEqualTo(plan.entries().stream()
                .filter(e -> e.labels() != null).mapToLong(PlanEntry::samples).sum());
    }

    @Test
    void onlyMissingWhenBackendReturnsNothing() throws Exception {
        backend.clearData();
        Verifier.Report r = new Verifier(client, OPENER, 0).verify(PlanFile.of(plan), f -> true);
        assertThat(r.firstMismatches()).isNotEmpty();
        assertThat(r.onlyMissing()).isTrue();
    }

    @Test
    void notOnlyMissingWhenClean() throws Exception {
        assertThat(new Verifier(client, OPENER, 0).verify(PlanFile.of(plan), f -> true).onlyMissing()).isFalse();
    }

    @Test
    void notOnlyMissingWithValueMismatch() throws Exception {
        Map<String, String> speedLabels = labels("ifSpeed");
        Map.Entry<Long, Double> first = stored("ifSpeed").firstEntry();
        backend.putSample(speedLabels, first.getKey(), first.getValue() + 1);
        Map<String, String> errorLabels = labels("ifInErrors");
        backend.removeSample(errorLabels, stored("ifInErrors").lastKey());
        assertThat(new Verifier(client, OPENER, 0).verify(PlanFile.of(plan), f -> true).onlyMissing()).isFalse();
    }

    @Test
    void detectsChangedGaugeAndMissingCounterSample() throws Exception {
        Map<String, String> speedLabels = labels("ifSpeed");
        Map.Entry<Long, Double> first = stored("ifSpeed").firstEntry();
        backend.putSample(speedLabels, first.getKey(), first.getValue() + 1);
        Map<String, String> errorLabels = labels("ifInErrors");
        backend.removeSample(errorLabels, stored("ifInErrors").lastKey());

        Verifier.Report r = new Verifier(client, OPENER, 0).verify(PlanFile.of(plan), f -> true);
        assertThat(r.firstMismatches()).extracting(Verifier.Mismatch::kind).contains("value", "missing");
        assertThat(r.firstMismatches()).filteredOn(m -> m.kind().equals("value")).singleElement()
                .extracting(Verifier.Mismatch::dsName).isEqualTo("ifSpeed");
    }

    @Test
    void counterToleranceScalesWithValueMagnitude() throws Exception {
        Map<String, String> octetsLabels = labels("ifHCInOctets");
        TreeMap<Long, Double> octets = stored("ifHCInOctets");
        Long mid = octets.keySet().stream().skip(octets.size() / 2).findFirst().orElseThrow();
        double original = octets.get(mid);
        backend.putSample(octetsLabels, mid, original + 1024);
        assertThat(stored("ifHCInOctets").get(mid)).isNotEqualTo(original);

        assertThat(new Verifier(client, OPENER, 0).verify(PlanFile.of(plan), f -> true).firstMismatches())
                .filteredOn(m -> m.kind().equals("delta") && "ifHCInOctets".equals(m.dsName())).isNotEmpty();
        assertThat(new Verifier(client, OPENER, 1e-11).verify(PlanFile.of(plan), f -> true).firstMismatches())
                .filteredOn(m -> "ifHCInOctets".equals(m.dsName())).isEmpty();
    }

    @Test
    void storedNaNCounterSampleIsADeltaMismatch() throws Exception {
        Map<String, String> octetsLabels = labels("ifHCInOctets");
        TreeMap<Long, Double> octets = stored("ifHCInOctets");
        Long mid = octets.keySet().stream().skip(octets.size() / 2).findFirst().orElseThrow();
        backend.putSample(octetsLabels, mid, Double.NaN);

        assertThat(new Verifier(client, OPENER, 1e-11).verify(PlanFile.of(plan), f -> true).firstMismatches())
                .filteredOn(m -> m.kind().equals("delta") && "ifHCInOctets".equals(m.dsName())).isNotEmpty();
    }

    @Test
    void reportKeepsTheFirstTwentyMismatchesAndCountsAll() throws Exception {
        backend.clearData();
        Verifier.Report r = new Verifier(client, OPENER, 0).verify(PlanFile.of(plan), f -> true);
        assertThat(r.firstMismatches()).hasSize(20);
        assertThat(r.mismatchCount()).isEqualTo(r.samples());
        assertThat(r.mismatchesByKind()).containsOnlyKeys("missing");
    }

    @Test
    void notOnlyMissingWhenALaterMismatchIsAValue() throws Exception {
        List<String> order = new java.util.ArrayList<>();
        PlanFile.of(plan).forEach(g -> order.add(g.file()));
        PlanEntry gauge = plan.entries().stream()
                .filter(e -> !e.file().equals(order.get(0)) && "gauge".equalsIgnoreCase(e.mtype())
                        && backend.data().containsKey(e.labels()))
                .findFirst().orElseThrow();
        backend.retainSeries(gauge.labels());
        TreeMap<Long, Double> kept = backend.data().get(gauge.labels());
        backend.putSample(gauge.labels(), kept.lastKey(), kept.lastEntry().getValue() + 1);

        Verifier.Report r = new Verifier(client, OPENER, 0).verify(PlanFile.of(plan), f -> true);

        assertThat(r.firstMismatches()).hasSize(20).allMatch(m -> m.kind().equals("missing"));
        assertThat(r.mismatchesByKind()).containsKeys("missing", "value");
        assertThat(r.onlyMissing()).isFalse();
    }

    @Test
    void ignoresSeriesWithExtraLabels() throws Exception {
        PlanEntry e = plan.entries().stream().filter(p -> "icmp".equals(p.dsName())).findFirst().orElseThrow();
        Map<String, String> superset = new TreeMap<>(e.labels());
        superset.put("node", "live");
        TreeMap<Long, Double> conflicting = new TreeMap<>();
        backend.data().get(e.labels()).keySet().forEach(t -> conflicting.put(t, -1.0));
        backend.putSeries(superset, conflicting);

        assertThat(new Verifier(client, OPENER, 0).verify(PlanFile.of(plan), f -> true).firstMismatches()).isEmpty();
    }

    @Test
    void selectionIncludesRetriedFiles() throws Exception {
        List<String> files = allFiles();
        Checkpoint empty = new Checkpoint(tmp.resolve("empty"));
        List<String> sampled = Verifier.select(PlanFile.of(plan), empty, 0, 1);
        assertThat(sampled).hasSize(1);
        assertThat(Verifier.select(PlanFile.of(plan), empty, 0, 1)).isEqualTo(sampled);
        String other = files.stream().filter(f -> !f.equals(sampled.get(0))).findFirst().orElseThrow();

        Checkpoint cp = new Checkpoint(tmp.resolve("retried"));
        cp.append(new Checkpoint.Entry(other, "OLDER", Checkpoint.Status.DONE, 1, 3, null));
        List<String> selected = Verifier.select(PlanFile.of(plan), cp, 0, 1);
        assertThat(selected).hasSize(2).contains(other, sampled.get(0));
        assertThat(Verifier.select(PlanFile.of(plan), cp, 0, 1)).isEqualTo(selected);

        Checkpoint same = new Checkpoint(tmp.resolve("same"));
        same.append(new Checkpoint.Entry(sampled.get(0), "OLDER", Checkpoint.Status.DONE, 1, 3, null));
        assertThat(Verifier.select(PlanFile.of(plan), same, 0, 1)).containsExactly(sampled.get(0));

        assertThat(Verifier.select(PlanFile.of(plan), empty, 150, 1)).containsExactlyInAnyOrderElementsOf(files);
    }

    @Test
    void commandExitsNonZeroOnMismatch() throws Exception {
        Path planFile = tmp.resolve("plan.json");
        plan.save(planFile);
        String[] args = {"verify", "--plan", planFile.toString(), "--read-url", backend.readUrl().toString(),
                "--state-dir", tmp.toString(), "--all"};
        assertThat(Main.run(args)).isZero();
        Map<String, String> speedLabels = labels("ifSpeed");
        backend.putSample(speedLabels, stored("ifSpeed").firstKey(), -42.0);
        assertThat(Main.run(args)).isEqualTo(1);
    }

    @Test
    void commandSaysHowManyMismatchesItDidNotPrint() throws Exception {
        Path planFile = tmp.resolve("plan.json");
        plan.save(planFile);
        backend.clearData();
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        PrintStream stdout = System.out;
        System.setOut(new PrintStream(out, true));
        try {
            Main.run("verify", "--plan", planFile.toString(), "--read-url", backend.readUrl().toString(),
                    "--state-dir", tmp.toString(), "--all");
        } finally {
            System.setOut(stdout);
        }
        long total = plan.entries().stream().filter(e -> e.labels() != null).mapToLong(PlanEntry::samples).sum();
        assertThat(out.toString()).contains("... and " + (total - 20) + " more not shown (missing " + total + ")");
    }

    @Test
    void commandWithoutReadUrlExitsWith64() throws Exception {
        Path planFile = tmp.resolve("plan.json");
        plan.save(planFile);
        assertThat(Main.run("verify", "--plan", planFile.toString(), "--state-dir", tmp.toString())).isEqualTo(64);
    }

    @Test
    void corruptFileBecomesReadMismatchAndVerificationContinues() throws Exception {
        String icmp = plan.entries().stream().filter(p -> "icmp".equals(p.dsName())).findFirst().orElseThrow().file();
        try (RandomAccessFile raf = new RandomAccessFile(icmp, "rw")) {
            raf.seek(24);
            raf.write(ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(-1L).array());
        }
        Verifier.Report r = new Verifier(client, OPENER, 0).verify(PlanFile.of(plan), f -> true);
        assertThat(r.firstMismatches()).filteredOn(m -> m.kind().equals("read")).isNotEmpty()
                .allMatch(m -> m.file().equals(icmp));
        assertThat(r.files()).isEqualTo(3);
    }

    @Test
    void staleLabelHashCountsAsNotDone() throws Exception {
        List<PlanEntry> entries = plan.entries().stream().map(e -> {
            if (!"icmp".equals(e.dsName()) || e.labels() == null) {
                return e;
            }
            Map<String, String> labels = new TreeMap<>(e.labels());
            labels.put("node", "renamed");
            return new PlanEntry(e.file(), e.resourceId(), e.dsName(), e.mtype(), e.entryClass(), labels, e.samples(),
                    e.note(), e.labelSources(), e.candidates());
        }).toList();
        Plan changed = new Plan(plan.rrdDir(), plan.createdAt(), plan.oldestSampleSec(), entries, plan.snapshot());
        String icmpFile = entries.stream().filter(e -> "icmp".equals(e.dsName())).findFirst().orElseThrow().file();

        assertThat(Verifier.completeness(PlanFile.of(plan), new Checkpoint(tmp)).notDone()).isZero();
        assertThat(Verifier.completeness(PlanFile.of(changed), new Checkpoint(tmp)).firstNotDone()).containsExactly(icmpFile);
    }

    private static PlanEntry writableEntry(String file) {
        return new PlanEntry(file, "r", "x", "gauge", EntryClass.MATCHED, Map.of("__name__", "x"), 1, null);
    }

    @Test
    void completenessListsTheFirstTwentyNotDoneSorted() throws Exception {
        List<PlanEntry> entries = new java.util.ArrayList<>();
        for (int i = 24; i >= 0; i--) {
            entries.add(writableEntry(String.format("f%02d", i)));
        }
        Checkpoint cp = new Checkpoint(tmp.resolve("state-sorted"));
        cp.append(new Checkpoint.Entry("f00", "RECENT", Checkpoint.Status.DONE, 1, 1, null));
        cp.append(new Checkpoint.Entry("f00", "OLDER", Checkpoint.Status.DONE, 1, 1, null));
        cp.append(new Checkpoint.Entry("f01", "RECENT", Checkpoint.Status.FAILED, 0, 1, "boom"));

        Verifier.Completeness c = Verifier.completeness(PlanFile.of(new Plan("rrd", 1, 0, entries)), cp);

        assertThat(c.writableFiles()).isEqualTo(25);
        assertThat(c.notDone()).isEqualTo(24);
        assertThat(c.firstNotDone()).hasSize(20).first().isEqualTo("f01");
        assertThat(c.firstNotDone()).isSorted().last().isEqualTo("f20");
        assertThat(c.failed()).isEqualTo(1);
    }

    @Test
    void completenessOfEmptyPlan() throws Exception {
        Verifier.Completeness c = Verifier.completeness(PlanFile.of(new Plan("rrd", 1, 0, List.of())),
                new Checkpoint(tmp.resolve("state-empty")));

        assertThat(c.writableFiles()).isZero();
        assertThat(c.notDone()).isZero();
        assertThat(c.firstNotDone()).isEmpty();
        assertThat(c.failed()).isZero();
        assertThat(c.notMigrated()).isEmpty();
    }

    @Test
    void verifyAllChecksEveryWritableFile() throws Exception {
        Verifier.Report r = new Verifier(client, OPENER, 0).verify(PlanFile.of(plan), f -> true);
        assertThat(r.files()).isEqualTo(allFiles().size());
    }

    @Test
    void verifySkipsFilesWithNothingToWrite() throws Exception {
        List<PlanEntry> entries = new java.util.ArrayList<>(plan.entries());
        entries.add(new PlanEntry(tmp.resolve("missing.rrd").toString(), "r", "x", "gauge", EntryClass.SKIPPED, null,
                0, null));
        Verifier.Report r = new Verifier(client, OPENER, 0)
                .verify(PlanFile.of(new Plan(plan.rrdDir(), plan.createdAt(), plan.oldestSampleSec(), entries)), f -> true);
        assertThat(r.files()).isEqualTo(allFiles().size());
        assertThat(r.mismatchCount()).isZero();
    }

    @Test
    void verifyOfEmptyPlanChecksNothing() throws Exception {
        Verifier.Report r = new Verifier(client, OPENER, 0).verify(PlanFile.of(new Plan("rrd", 1, 0, List.of())),
                f -> true);
        assertThat(r.files()).isZero();
        assertThat(r.mismatchCount()).isZero();
    }

    @Test
    void verifyChecksOnlyTheSelectedFilesFromAStreamedPlan() throws Exception {
        Path file = tmp.resolve("plan.json");
        plan.save(file);
        String one = allFiles().get(0);
        long planned = plan.entries().stream().filter(e -> one.equals(e.file()) && e.labels() != null).count();

        Verifier.Report r = new Verifier(client, OPENER, 0).verify(PlanFile.open(file), one::equals);

        assertThat(r.files()).isEqualTo(1);
        assertThat(r.series()).isEqualTo(planned);
        assertThat(r.firstMismatches()).isEmpty();
    }
}
