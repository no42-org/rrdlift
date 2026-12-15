/*
 * Copyright 2026 Ronny Trommer <ronny@no42.org>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package org.no42.rrdlift.backfill;

import java.io.IOException;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import org.no42.rrdlift.labels.Sanitizers;
import org.no42.rrdlift.labels.SnapshotInfo;
import org.no42.rrdlift.opennms.MetaTagConfig;
import org.no42.rrdlift.plan.EntryClass;
import org.no42.rrdlift.plan.PlanFile;
import org.no42.rrdlift.plan.PlanEntry;
import org.no42.rrdlift.prom.PromClient;
import org.no42.rrdlift.prom.Selectors;

/** Stops a backfill before it writes under labels that no longer match the live series. */
public final class DriftGuard {

    public static final class DriftException extends IOException {
        public DriftException(String message) {
            super(message);
        }
    }

    private final SnapshotInfo snapshot;
    private final PromClient client;
    private final int canary;
    private final PrintStream out;
    private final Sample matched;
    private final Sample pending;
    private final Sample orphans;

    public DriftGuard(PlanFile plan, PromClient client, int canary, long seed)
            throws IOException, InterruptedException {
        this(plan, client, canary, seed, System.out);
    }

    /** Reads the plan once to draw the canary samples; every {@link #checkLive} reuses them. */
    public DriftGuard(PlanFile plan, PromClient client, int canary, long seed, PrintStream out)
            throws IOException, InterruptedException {
        this.snapshot = plan.snapshot();
        this.client = client;
        this.canary = canary;
        this.out = out;
        this.matched = new Sample(canary, seed);
        this.pending = new Sample(canary, seed);
        this.orphans = new Sample(canary, seed);
        if (canary <= 0) {
            return;
        }
        plan.forEach(group -> {
            for (PlanEntry e : group.entries()) {
                if (e.entryClass() == EntryClass.MATCHED && e.labels() != null) {
                    matched.offer(e);
                } else if (e.entryClass() == EntryClass.PENDING) {
                    pending.offer(e); // PENDING entries carry no labels; the sample keeps the queries bounded
                } else if (e.entryClass().isOrphan() && e.labels() != null) {
                    orphans.offer(e);
                }
            }
            return true;
        });
    }

    /** A seeded uniform sample of at most {@code size} entries, drawn in one pass (reservoir sampling). */
    private static final class Sample {
        final List<PlanEntry> entries = new ArrayList<>();
        final int size;
        final Random random;
        long seen;

        Sample(int size, long seed) {
            this.size = Math.max(0, size);
            this.random = new Random(seed);
        }

        void offer(PlanEntry e) {
            seen++;
            if (entries.size() < size) {
                entries.add(e);
                return;
            }
            long j = random.nextLong(seen);
            if (j < size) {
                entries.set((int) j, e);
            }
        }
    }

    public static void checkConfig(SnapshotInfo snapshot, MetaTagConfig current, boolean skip) throws DriftException {
        if (snapshot == null || snapshot.configHash() == null || skip) {
            return;
        }
        if (current == null) {
            throw new DriftException("the snapshot recorded a meta-tag config hash; pass --opennms-home to check it"
                    + " or --skip-config-check");
        }
        if (!snapshot.configHash().equals(current.hash())) {
            throw new DriftException("meta-tag config changed since the snapshot; rerun snapshot-labels and plan");
        }
    }

    public void checkLive(long nowSec) throws IOException {
        if (canary <= 0) {
            return;
        }
        long start = snapshot != null ? snapshot.snapshotSec() - 86400 : nowSec - 7 * 86400L;
        List<String> differences = new ArrayList<>();
        for (PlanEntry e : matched.entries) {
            for (Map<String, String> live : series(e, start, nowSec)) {
                if (!live.equals(e.labels())) {
                    differences.add(e.resourceId() + " " + e.dsName() + ": planned " + new TreeMap<>(e.labels())
                            + ", live " + new TreeMap<>(live));
                    break;
                }
            }
        }
        if (!differences.isEmpty()) {
            throw new DriftException("live labels changed since the snapshot for " + differences.size()
                    + " sampled series; rerun snapshot-labels and plan\n  "
                    + String.join("\n  ", differences.subList(0, Math.min(20, differences.size()))));
        }
        int resolved = 0;
        for (PlanEntry e : pending.entries) {
            if (!series(e, start, nowSec).isEmpty()) {
                resolved++;
            }
        }
        if (resolved > 0) {
            out.println(resolved + " pending resources now have a live series;"
                    + " rerun snapshot-labels and plan after this backfill");
        }
        int late = 0;
        for (PlanEntry e : orphans.entries) {
            for (Map<String, String> live : liveSeries(e, start, nowSec)) {
                if (!live.equals(e.labels())) {
                    late++;
                    break;
                }
            }
        }
        if (late > 0) {
            throw new DriftException("live series appeared for " + late + " planned orphans; rerun snapshot-labels and plan");
        }
    }

    /**
     * Series OpenNMS still writes. rrdlift never writes after the cutover, so with a snapshot only series
     * with a sample newer than the cutover count; its own earlier writes under older labels do not.
     */
    private List<Map<String, String>> liveSeries(PlanEntry e, long start, long nowSec) throws IOException {
        if (snapshot == null || snapshot.cutoverSec() <= 0) {
            return series(e, start, nowSec); // no usable cutover: any series with a recent sample counts
        }
        long cutover = snapshot.cutoverSec();
        String selector = Selectors.exact(Map.of("resourceId", Sanitizers.sanitizeLabelValue(e.resourceId()),
                "__name__", Sanitizers.sanitizeMetricName(e.dsName())));
        List<Map<String, String>> live = new ArrayList<>();
        for (PromClient.QueryResult r : client.query(selector + "[" + Math.max(1, nowSec - cutover) + "s]", nowSec)) {
            for (long t : r.timesMs()) {
                if (t > cutover * 1000) {
                    live.add(r.metric());
                    break;
                }
            }
        }
        return live;
    }

    private List<Map<String, String>> series(PlanEntry e, long start, long end) throws IOException {
        return client.series(Selectors.exact(Map.of("resourceId", Sanitizers.sanitizeLabelValue(e.resourceId()),
                "__name__", Sanitizers.sanitizeMetricName(e.dsName()))), start, end + 1);
    }
}
