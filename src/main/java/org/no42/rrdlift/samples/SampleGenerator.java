/*
 * Copyright 2026 Ronny Trommer <ronny@no42.org>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Derived from OpenNMS NewtsConverter, Copyright The OpenNMS Group, Inc.
 */
package org.no42.rrdlift.samples;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.no42.rrdlift.rrd.Archive;
import org.no42.rrdlift.rrd.DataSource;
import org.no42.rrdlift.rrd.RrdFile;

/** Turns RRD archives into gauge samples or synthetic raw counter samples. */
public final class SampleGenerator {

    /**
     * At one PDP per row these CFs all store the PDP itself, so the longest of them is the finest history. FIRST and
     * TOTAL are JRobin's. Anything else, such as the Holt-Winters HWPREDICT or FAILURES archives, is derived data and
     * never history.
     */
    private static final Set<String> MEASURED_CFS = Set.of("AVERAGE", "MIN", "MAX", "LAST", "FIRST", "TOTAL");

    private SampleGenerator() {}

    /**
     * One consolidated interval (end - span, end]. A partial interval is the part of a coarse row that a finer
     * archive does not cover: it keeps the row's values but ends at the finer archive's start.
     */
    private record Interval(long end, long span, double[] values, boolean partial) {}

    public static boolean supported(DataSource ds) {
        return switch (ds.type()) {
            case "GAUGE", "COUNTER", "DERIVE" -> true;
            default -> false;
        };
    }

    public static List<Series> generate(RrdFile rrd, Pass pass) {
        List<Interval> intervals = stitch(rrd);
        List<Series> out = new ArrayList<>();
        for (int i = 0; i < rrd.dataSources().size(); i++) {
            DataSource ds = rrd.dataSources().get(i);
            if (!supported(ds)) {
                continue;
            }
            Points points = ds.isCounter()
                    ? counter(rrd, ds, i, intervals)
                    : gauge(i, intervals);
            out.add(toSeries(ds, points, pass, rrd.lastUpdate()));
        }
        return out;
    }

    static List<Archive> selectArchives(RrdFile rrd) {
        Optional<Archive> finest = rrd.archives().stream()
                .filter(a -> a.pdpPerRow() == 1 && MEASURED_CFS.contains(a.cf()))
                .max(Comparator.comparingInt(a -> a.rows().length));
        List<Archive> selected = new ArrayList<>();
        finest.ifPresent(selected::add);
        rrd.archives().stream()
                .filter(a -> a.cf().equals("AVERAGE"))
                .sorted(Comparator.comparingLong(Archive::pdpPerRow))
                .filter(a -> selected.stream().noneMatch(s -> s.pdpPerRow() == a.pdpPerRow()))
                .forEach(selected::add);
        selected.sort(Comparator.comparingLong(Archive::pdpPerRow));
        return selected;
    }

    /** Earliest row end time among the archives the generator uses; Long.MAX_VALUE if there are none. */
    public static long oldestRowTime(RrdFile rrd) {
        long oldest = Long.MAX_VALUE;
        for (Archive a : selectArchives(rrd)) {
            if (a.rows().length > 0) {
                oldest = Math.min(oldest, a.rowTime(0, rrd.step(), rrd.lastUpdate()));
            }
        }
        return oldest;
    }

    /** Non-overlapping intervals, newest first. */
    private static List<Interval> stitch(RrdFile rrd) {
        List<Interval> out = new ArrayList<>();
        long coverageStart = Long.MAX_VALUE;
        for (Archive a : selectArchives(rrd)) {
            long span = rrd.step() * a.pdpPerRow();
            for (int j = a.rows().length - 1; j >= 0; j--) {
                long t = a.rowTime(j, rrd.step(), rrd.lastUpdate());
                if (t <= coverageStart) {
                    out.add(new Interval(t, span, a.rows()[j], false));
                } else if (t - span < coverageStart) {
                    out.add(new Interval(coverageStart, coverageStart - (t - span), a.rows()[j], true));
                }
            }
            if (a.rows().length > 0) {
                coverageStart = Math.min(coverageStart, a.rowTime(0, rrd.step(), rrd.lastUpdate()) - span);
            }
        }
        return out;
    }

    private static Points gauge(int ds, List<Interval> intervals) {
        Points points = new Points(intervals.size());
        for (Interval iv : intervals) {
            double v = iv.values()[ds];
            if (!iv.partial() && !Double.isNaN(v)) {
                points.add(iv.end(), v);
            }
        }
        return points;
    }

    private static Points counter(RrdFile rrd, DataSource d, int ds, List<Interval> intervals) {
        Points points = new Points(2 * intervals.size() + 1);
        if (intervals.isEmpty()) {
            return points;
        }
        double c;
        if (Double.isNaN(d.lastValue())) {
            c = 0;
        } else {
            points.add(rrd.lastUpdate(), d.lastValue());
            c = d.lastValue() - (Double.isNaN(d.pdpValue()) ? 0 : d.pdpValue());
        }
        for (Interval iv : intervals) {
            double rate = iv.values()[ds];
            if (!Double.isNaN(rate)) {
                points.add(iv.end(), c);
                c -= rate * iv.span();
                points.add(iv.end() - iv.span(), c);
            }
        }
        return points;
    }

    private static Series toSeries(DataSource ds, Points points, Pass pass, long lastUpdate) {
        long[] times = new long[points.size];
        double[] values = new double[points.size];
        int n = 0;
        for (int i = points.size - 1; i >= 0; i--) {
            if (pass.includes(points.timesSec[i], lastUpdate)) {
                times[n] = points.timesSec[i] * 1000;
                values[n] = points.values[i];
                n++;
            }
        }
        return new Series(ds.name(), ds.isCounter(), Arrays.copyOf(times, n), Arrays.copyOf(values, n));
    }

    /**
     * Samples in the order the generator produces them: newest first, because the stitched intervals are newest
     * first and do not overlap. A repeated time keeps the last value written, as a sorted map would.
     */
    private static final class Points {
        long[] timesSec;
        double[] values;
        int size;

        Points(int capacity) {
            timesSec = new long[capacity];
            values = new double[capacity];
        }

        void add(long timeSec, double value) {
            if (size > 0 && timeSec >= timesSec[size - 1]) {
                if (timeSec > timesSec[size - 1]) {
                    throw new IllegalStateException("sample at " + timeSec + " after " + timesSec[size - 1]);
                }
                values[size - 1] = value;
                return;
            }
            if (size == timesSec.length) {
                timesSec = Arrays.copyOf(timesSec, Math.max(1, size * 2));
                values = Arrays.copyOf(values, timesSec.length);
            }
            timesSec[size] = timeSec;
            values[size] = value;
            size++;
        }
    }
}
