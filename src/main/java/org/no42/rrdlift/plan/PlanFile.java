/*
 * Copyright 2026 Ronny Trommer <ronny@no42.org>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package org.no42.rrdlift.plan;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.no42.rrdlift.labels.SnapshotInfo;

/**
 * A plan read one file at a time, so a caller never holds more of the plan than one file's entries.
 *
 * <p>{@link #forEach} visits the entries grouped by file, files without orphan entries first: the order backfill
 * works in. On disk each call reads {@code plan.json} again and fails if the file changed since {@link #open}.
 * Plans written before format 2 are loaded whole, as before.
 */
public final class PlanFile {

    /** One RRD file and every plan entry for it, labelled or not, in plan order. */
    public record FileEntries(String file, List<PlanEntry> entries) {
        /** The entries that will be written: those with labels. */
        public List<PlanEntry> writable() {
            return entries.stream().filter(e -> e.labels() != null).toList();
        }
    }

    @FunctionalInterface
    public interface Visitor {
        /** Returns false to stop reading. */
        boolean visit(FileEntries group) throws IOException, InterruptedException;
    }

    static final int FORMAT = 2;
    private static final ObjectMapper JSON = new ObjectMapper();

    private final Path file;
    private final long createdAt;
    private final Stamp stamp;
    private final SnapshotInfo snapshot;
    private final List<FileEntries> groups;

    private PlanFile(Path file, long createdAt, Stamp stamp, SnapshotInfo snapshot, List<FileEntries> groups) {
        this.file = file;
        this.createdAt = createdAt;
        this.stamp = stamp;
        this.snapshot = snapshot;
        this.groups = groups;
    }

    /** Reads the header of {@code file}; a plan from an older rrdlift is loaded whole, with a note on stderr. */
    public static PlanFile open(Path file) throws IOException {
        Stamp stamp = Stamp.of(file);
        try (JsonParser parser = JSON.createParser(file.toFile())) {
            Header header = readHeader(parser, file);
            if (header != null) {
                return new PlanFile(file, header.createdAt, stamp, header.snapshot, null);
            }
        }
        System.err.println("plan: " + file + " was written by an older rrdlift and is loaded whole;"
                + " rerun plan to lower memory use");
        return of(Plan.load(file));
    }

    /** A plan already in memory. */
    public static PlanFile of(Plan plan) {
        return new PlanFile(null, plan.createdAt(), null, plan.snapshot(), group(plan.entries()));
    }

    public SnapshotInfo snapshot() {
        return snapshot;
    }

    public void forEach(Visitor visitor) throws IOException, InterruptedException {
        if (groups != null) {
            for (FileEntries g : groups) {
                if (!visitor.visit(g)) {
                    return;
                }
            }
            return;
        }
        try (JsonParser parser = JSON.createParser(file.toFile())) {
            // Checked after opening, so a replacement just before the open cannot slip past.
            if (!Stamp.of(file).equals(stamp)) {
                throw changed();
            }
            Header header = readHeader(parser, file);
            if (header == null || header.createdAt != createdAt) {
                throw changed();
            }
            String current = null;
            List<PlanEntry> entries = new ArrayList<>();
            while (parser.nextToken() == JsonToken.START_OBJECT) {
                PlanEntry e = JSON.readValue(parser, PlanEntry.class);
                if (current != null && !current.equals(e.file())) {
                    if (!visitor.visit(new FileEntries(current, entries))) {
                        return;
                    }
                    entries = new ArrayList<>();
                }
                current = e.file();
                entries.add(e);
            }
            if (current != null) {
                visitor.visit(new FileEntries(current, entries));
            }
        }
    }

    /** Groups entries by file in first-appearance order, then moves files with a labelled orphan entry last. */
    static List<FileEntries> group(List<PlanEntry> entries) {
        Map<String, List<PlanEntry>> byFile = new LinkedHashMap<>();
        for (PlanEntry e : entries) {
            byFile.computeIfAbsent(e.file(), k -> new ArrayList<>()).add(e);
        }
        List<FileEntries> live = new ArrayList<>();
        List<FileEntries> orphans = new ArrayList<>();
        byFile.forEach((f, list) -> {
            FileEntries g = new FileEntries(f, List.copyOf(list));
            (g.writable().stream().anyMatch(e -> e.entryClass().isOrphan()) ? orphans : live).add(g);
        });
        live.addAll(orphans);
        return live;
    }

    private IOException changed() {
        return new IOException(file + " changed since this run started; rerun the command");
    }

    private record Header(long createdAt, SnapshotInfo snapshot) {}

    /**
     * Size and modification time. Rerunning plan replaces the file, which changes the time even at equal size where
     * the file system keeps sub-second times; with whole-second times a same-size plan written in the same second
     * still goes unnoticed.
     */
    private record Stamp(long size, long modifiedMs) {
        static Stamp of(Path file) throws IOException {
            return new Stamp(Files.size(file), Files.getLastModifiedTime(file).toMillis());
        }
    }

    /** Reads up to the start of the entries array; null when the plan has no format field (format 1). */
    private static Header readHeader(JsonParser parser, Path file) throws IOException {
        if (parser.nextToken() != JsonToken.START_OBJECT || parser.nextToken() != JsonToken.FIELD_NAME
                || !"format".equals(parser.currentName())) {
            return null;
        }
        if (parser.nextToken() != JsonToken.VALUE_NUMBER_INT || parser.getNumberType() != JsonParser.NumberType.INT) {
            throw new IOException(file + " has plan format \"" + parser.getText() + "\"; this rrdlift reads format "
                    + FORMAT);
        }
        if (parser.getIntValue() != FORMAT) {
            throw new IOException(file + " has plan format " + parser.getIntValue() + "; this rrdlift reads format "
                    + FORMAT);
        }
        long created = 0;
        SnapshotInfo snapshot = null;
        while (parser.nextToken() == JsonToken.FIELD_NAME) {
            String name = parser.currentName();
            parser.nextToken();
            switch (name) {
                case "entries" -> {
                    return new Header(created, snapshot);
                }
                case "createdAt" -> created = parser.getLongValue();
                case "snapshot" -> snapshot = JSON.readValue(parser, SnapshotInfo.class);
                default -> parser.skipChildren();
            }
        }
        throw new IOException(file + " has no entries");
    }
}
