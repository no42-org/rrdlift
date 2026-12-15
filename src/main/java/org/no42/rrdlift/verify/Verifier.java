/*
 * Copyright 2026 Ronny Trommer <ronny@no42.org>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package org.no42.rrdlift.verify;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;
import org.no42.rrdlift.backfill.Checkpoint;
import org.no42.rrdlift.plan.EntryClass;
import org.no42.rrdlift.plan.PlanFile;
import org.no42.rrdlift.plan.LabelHash;
import org.no42.rrdlift.plan.PlanEntry;
import org.no42.rrdlift.prom.PromClient;
import org.no42.rrdlift.prom.Selectors;
import org.no42.rrdlift.rrd.RrdFile;
import org.no42.rrdlift.rrd.RrdOpener;
import org.no42.rrdlift.samples.Pass;
import org.no42.rrdlift.samples.SampleGenerator;
import org.no42.rrdlift.samples.Series;

/** Regenerates samples from the RRD files and compares them with what the backend returns. */
public final class Verifier {

    public record Mismatch(String file, String dsName, long timeMs, String kind, double expected, double actual) {}

    /**
     * The result of {@link #verify}. {@code mismatchesByKind} counts every mismatch by kind ({@code missing},
     * {@code value}, {@code delta}, {@code read}); {@code firstMismatches} holds the first {@value #FIRST_MISMATCHES}
     * in plan order, so a backend missing most of the history does not fill the heap.
     */
    public record Report(int files, int series, long samples, Map<String, Long> mismatchesByKind,
                         List<Mismatch> firstMismatches) {

        public long mismatchCount() {
            return mismatchesByKind.values().stream().mapToLong(Long::longValue).sum();
        }

        /**
         * True when there are mismatches and every one is a sample the backend did not return. Wrong values point at
         * the data; only missing samples point at a backend that accepted writes it cannot serve yet.
         */
        public boolean onlyMissing() {
            return mismatchesByKind.keySet().equals(Set.of("missing"));
        }
    }

    static final int FIRST_MISMATCHES = 20;

    /** Counts mismatches by kind and keeps the first few. */
    private static final class Mismatches {
        final Map<String, Long> byKind = new TreeMap<>();
        final List<Mismatch> first = new ArrayList<>();

        void add(Mismatch m) {
            byKind.merge(m.kind(), 1L, Long::sum);
            if (first.size() < FIRST_MISMATCHES) {
                first.add(m);
            }
        }
    }

    /**
     * Checkpoint state against the plan. {@code notDone} counts the writable files that are not DONE in both passes;
     * {@code firstNotDone} holds the first 20 of them in sorted order, {@code failed} those whose last attempt in
     * either pass failed. {@code notMigrated} counts the plan entries without labels per class.
     */
    public record Completeness(int writableFiles, int notDone, List<String> firstNotDone, int failed,
                               Map<EntryClass, Integer> notMigrated) {}

    static final int NOT_DONE_SHOWN = 20;

    private final PromClient client;
    private final RrdOpener opener;
    private final double tolerance;

    public Verifier(PromClient client, RrdOpener opener, double tolerance) {
        this.client = client;
        this.opener = opener;
        this.tolerance = tolerance;
    }

    public static Completeness completeness(PlanFile plan, Checkpoint checkpoint)
            throws IOException, InterruptedException {
        Map<String, Checkpoint.Entry> recent = checkpoint.load(Pass.RECENT.name());
        Map<String, Checkpoint.Entry> older = checkpoint.load(Pass.OLDER.name());
        int[] counts = new int[3]; // writable, not done, failed
        TreeSet<String> first = new TreeSet<>();
        Map<EntryClass, Integer> notMigrated = new EnumMap<>(EntryClass.class);
        plan.forEach(group -> {
            for (PlanEntry e : group.entries()) {
                if (e.labels() == null) {
                    notMigrated.merge(e.entryClass(), 1, Integer::sum);
                }
            }
            List<PlanEntry> writable = group.writable();
            if (writable.isEmpty()) {
                return true;
            }
            counts[0]++;
            String hash = LabelHash.of(writable);
            Checkpoint.Entry r = recent.get(group.file());
            Checkpoint.Entry o = older.get(group.file());
            if (!done(r, hash) || !done(o, hash)) {
                counts[1]++;
                if (isFailed(r) || isFailed(o)) {
                    counts[2]++;
                }
                first.add(group.file());
                if (first.size() > NOT_DONE_SHOWN) {
                    first.pollLast();
                }
            }
            return true;
        });
        return new Completeness(counts[0], counts[1], List.copyOf(first), counts[2], notMigrated);
    }

    private static boolean isFailed(Checkpoint.Entry e) {
        return e != null && e.status() == Checkpoint.Status.FAILED;
    }

    private static boolean done(Checkpoint.Entry e, String hash) {
        return e != null && e.status() == Checkpoint.Status.DONE && (e.labelHash() == null || e.labelHash().equals(hash));
    }

    /**
     * Picks the files a sampled verify checks: every planned file that took more than one attempt, then a
     * {@code percent} sample of the writable files, at least one, repeatable for the same {@code seed}. Reads the
     * plan twice and holds only the selected names.
     */
    public static List<String> select(PlanFile plan, Checkpoint checkpoint, double percent, long seed)
            throws IOException, InterruptedException {
        Set<String> retried = new HashSet<>();
        for (String pass : List.of(Pass.RECENT.name(), Pass.OLDER.name())) {
            checkpoint.load(pass).values().stream().filter(e -> e.attempts() > 1).map(Checkpoint.Entry::file)
                    .forEach(retried::add);
        }
        int[] writable = {0};
        plan.forEach(group -> {
            if (!group.writable().isEmpty()) {
                writable[0]++;
            }
            return true;
        });
        int n = writable[0] == 0 ? 0
                : Math.min(writable[0], Math.max(1, (int) Math.ceil(writable[0] * percent / 100)));
        Set<String> selected = new LinkedHashSet<>();
        String[] sample = new String[n];
        Random random = new Random(seed);
        int[] seen = {0};
        plan.forEach(group -> {
            if (group.writable().isEmpty()) {
                return true;
            }
            if (retried.contains(group.file())) {
                selected.add(group.file());
            }
            int i = seen[0]++; // reservoir sampling (algorithm R): each file ends up in the sample with p = n / total
            if (i < n) {
                sample[i] = group.file();
            } else {
                int j = random.nextInt(i + 1);
                if (j < n) {
                    sample[j] = group.file();
                }
            }
            return true;
        });
        selected.addAll(Arrays.asList(sample));
        return List.copyOf(selected);
    }

    /** Checks the planned files that {@code wanted} accepts, in plan order. */
    public Report verify(PlanFile plan, Predicate<String> wanted) throws IOException, InterruptedException {
        Mismatches mismatches = new Mismatches();
        long[] totals = new long[3]; // files, series, samples
        plan.forEach(group -> {
            List<PlanEntry> writable = group.writable();
            if (!writable.isEmpty() && wanted.test(group.file())) {
                totals[0]++;
                check(group.file(), writable, mismatches, totals);
            }
            return true;
        });
        return new Report((int) totals[0], (int) totals[1], totals[2], Map.copyOf(mismatches.byKind),
                List.copyOf(mismatches.first));
    }

    private void check(String file, List<PlanEntry> writable, Mismatches mismatches, long[] totals) {
        RrdFile rrd;
        Map<String, Series> byDs = new HashMap<>();
        try {
            rrd = opener.open(Path.of(file));
            for (Series s : SampleGenerator.generate(rrd, Pass.ALL)) {
                byDs.put(s.dsName(), s);
            }
        } catch (IOException | RuntimeException e) {
            mismatches.add(new Mismatch(file, null, 0, "read", Double.NaN, Double.NaN));
            return;
        }
        for (PlanEntry entry : writable) {
            Series s = byDs.get(entry.dsName());
            if (s == null || s.size() == 0) {
                continue;
            }
            totals[1]++;
            totals[2] += s.size();
            Map<Long, Double> actual;
            try {
                actual = readBack(entry.labels(), s.timesMs()[0] / 1000, rrd.lastUpdate());
            } catch (IOException | RuntimeException e) {
                mismatches.add(new Mismatch(file, entry.dsName(), 0, "read", Double.NaN, Double.NaN));
                continue;
            }
            compare(file, s, actual, mismatches);
        }
    }

    private Map<Long, Double> readBack(Map<String, String> labels, long firstSec, long lastUpdate) throws IOException {
        String query = Selectors.exact(labels) + "[" + (lastUpdate - firstSec + 1) + "s]";
        Map<Long, Double> out = new HashMap<>();
        for (PromClient.QueryResult r : client.query(query, lastUpdate)) {
            if (!r.metric().equals(labels)) {
                continue; // a series with extra labels, not ours
            }
            for (int i = 0; i < r.timesMs().length; i++) {
                out.put(r.timesMs()[i], r.values()[i]);
            }
        }
        return out;
    }

    private void compare(String file, Series s, Map<Long, Double> actual, Mismatches mismatches) {
        for (int i = 0; i < s.size(); i++) {
            long t = s.timesMs()[i];
            Double a = actual.get(t);
            if (a == null) {
                mismatches.add(new Mismatch(file, s.dsName(), t, "missing", s.values()[i], Double.NaN));
                continue;
            }
            if (!s.counter() && !close(s.values()[i], a)) {
                mismatches.add(new Mismatch(file, s.dsName(), t, "value", s.values()[i], a));
            }
            if (s.counter() && i > 0) {
                Double prev = actual.get(s.timesMs()[i - 1]);
                if (prev != null) {
                    double expected = s.values()[i] - s.values()[i - 1];
                    double got = a - prev;
                    double magnitude = Math.max(Math.max(Math.abs(a), Math.abs(prev)),
                            Math.max(Math.abs(s.values()[i]), Math.abs(s.values()[i - 1])));
                    if (!(Math.abs(got - expected) <= tolerance * magnitude)) {
                        mismatches.add(new Mismatch(file, s.dsName(), t, "delta", expected, got));
                    }
                }
            }
        }
    }

    private boolean close(double expected, double actual) {
        return expected == actual || Math.abs(expected - actual) <= tolerance * Math.max(Math.abs(expected), Math.abs(actual));
    }
}
