/*
 * Copyright 2026 Ronny Trommer <ronny@no42.org>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 * Derived from OpenNMS NewtsConverter, Copyright The OpenNMS Group, Inc.
 */
package org.no42.rrdlift.samples;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.no42.rrdlift.rrd.Archive;
import org.no42.rrdlift.rrd.DataSource;
import org.no42.rrdlift.rrd.RrdFile;

/**
 * Turns RRD archives into gauge samples or synthetic raw counter samples. A row coarser than the base step is written
 * once per base step across its interval. OpenNMS reads gauges with a 5-minute lookback and counters with rate() over
 * 2.1 steps, so one sample per hour or day would not show in graphs at a fine step.
 */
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
    private record Interval(long end, long span, double[] values) {}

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
                    : gauge(i, rrd.step(), intervals);
            out.add(toSeries(ds, points, pass, rrd.lastUpdate()));
        }
        return out;
    }

    /** How many samples generate(rrd, Pass.ALL) yields for one data source, and the oldest one's epoch second. */
    public record SampleCount(long samples, long firstSec) {}

    /**
     * Per supported data source, by name: what generate(rrd, Pass.ALL) would yield, without building the samples.
     * firstSec is Long.MAX_VALUE when there are none.
     */
    public static Map<String, SampleCount> count(RrdFile rrd) {
        List<Interval> intervals = stitch(rrd);
        long step = rrd.step();
        Map<String, SampleCount> out = new LinkedHashMap<>();
        for (int i = 0; i < rrd.dataSources().size(); i++) {
            DataSource ds = rrd.dataSources().get(i);
            if (!supported(ds)) {
                continue;
            }
            long n = 0;
            long oldest = Long.MAX_VALUE;
            if (ds.isCounter() && !intervals.isEmpty() && !Double.isNaN(ds.lastValue())) {
                n = 1;
                oldest = rrd.lastUpdate();
            }
            for (Interval iv : intervals) {
                if (Double.isNaN(iv.values()[i])) {
                    continue;
                }
                long perStep = (iv.span() + step - 1) / step;
                if (ds.isCounter()) {
                    // the row end is the sample the newer row (or the last update) already wrote, if they meet
                    n += perStep + 1 - (iv.end() == oldest ? 1 : 0);
                    oldest = iv.end() - iv.span();
                } else {
                    n += perStep;
                    oldest = iv.end() - (perStep - 1) * step;
                }
            }
            out.put(ds.name(), new SampleCount(n, n == 0 ? Long.MAX_VALUE : oldest));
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

    /**
     * Earliest time a generated sample can have, in epoch seconds: the start of the oldest row among the archives the
     * generator uses. Counters write a sample there. Long.MAX_VALUE if there are no rows.
     */
    public static long oldestSampleTime(RrdFile rrd) {
        long oldest = Long.MAX_VALUE;
        for (Archive a : selectArchives(rrd)) {
            if (a.rows().length > 0) {
                oldest = Math.min(oldest, a.rowTime(0, rrd.step(), rrd.lastUpdate()) - rrd.step() * a.pdpPerRow());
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
                    out.add(new Interval(t, span, a.rows()[j]));
                } else if (t - span < coverageStart) {
                    out.add(new Interval(coverageStart, coverageStart - (t - span), a.rows()[j]));
                }
            }
            if (a.rows().length > 0) {
                coverageStart = Math.min(coverageStart, a.rowTime(0, rrd.step(), rrd.lastUpdate()) - span);
            }
        }
        return out;
    }

    private static Points gauge(int ds, long step, List<Interval> intervals) {
        long capacity = 0;
        for (Interval iv : intervals) {
            capacity += iv.span() / step;
        }
        Points points = new Points(Math.toIntExact(capacity));
        for (Interval iv : intervals) {
            double v = iv.values()[ds];
            if (!Double.isNaN(v)) {
                for (long t = iv.end(); t > iv.end() - iv.span(); t -= step) {
                    points.add(t, v);
                }
            }
        }
        return points;
    }

    private static Points counter(RrdFile rrd, DataSource d, int ds, List<Interval> intervals) {
        long step = rrd.step();
        long capacity = 1;
        for (Interval iv : intervals) {
            capacity += iv.span() / step + 1;
        }
        Points points = new Points(Math.toIntExact(capacity));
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
                // From the row end, not by repeated subtraction, so rounding does not accumulate across the row.
                for (long t = iv.end(); t > iv.end() - iv.span(); t -= step) {
                    points.add(t, c - rate * (iv.end() - t));
                }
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
     * first and do not overlap. A repeated time keeps the last value written, as a sorted map would. The capacity
     * is fixed: callers size it to the most samples they can add.
     */
    private static final class Points {
        final long[] timesSec;
        final double[] values;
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
            timesSec[size] = timeSec;
            values[size] = value;
            size++;
        }
    }
}
