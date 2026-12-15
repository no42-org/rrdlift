/*
 * Copyright 2026 Ronny Trommer <ronny@no42.org>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package org.no42.rrdlift.plan;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.JsonEncoding;
import com.fasterxml.jackson.core.JsonGenerator;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.no42.rrdlift.labels.SnapshotInfo;

/**
 * The output of {@link Planner}: one entry per data source or skipped file. {@code rrdDir} and every entry's
 * {@code file} are absolute, so backfill and verify can open them from any working directory.
 */
@JsonIgnoreProperties({"format"})
public record Plan(String rrdDir, long createdAt, long oldestSampleSec, List<PlanEntry> entries,
                   SnapshotInfo snapshot) {

    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    public Plan(String rrdDir, long createdAt, long oldestSampleSec, List<PlanEntry> entries) {
        this(rrdDir, createdAt, oldestSampleSec, entries, null);
    }

    public Plan withSnapshot(SnapshotInfo info) {
        return new Plan(rrdDir, createdAt, oldestSampleSec, entries, info);
    }

    /**
     * Writes plan format 2, which {@link PlanFile} streams: the header before the entries, the entries grouped by
     * file. The file is replaced in one rename, so a reader never sees a half-written plan; a failed save leaves
     * no temporary file behind.
     */
    public void save(Path file) throws IOException {
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        try {
            write(tmp);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException cleanup) {
                e.addSuppressed(cleanup);
            }
            throw e;
        }
    }

    private void write(Path tmp) throws IOException {
        try (JsonGenerator g = JSON.createGenerator(tmp.toFile(), JsonEncoding.UTF8)) {
            g.writeStartObject();
            g.writeNumberField("format", PlanFile.FORMAT);
            g.writeStringField("rrdDir", rrdDir);
            g.writeNumberField("createdAt", createdAt);
            g.writeNumberField("oldestSampleSec", oldestSampleSec);
            g.writeObjectField("snapshot", snapshot);
            g.writeArrayFieldStart("entries");
            for (PlanFile.FileEntries group : PlanFile.group(entries)) {
                for (PlanEntry e : group.entries()) {
                    g.writeObject(e);
                }
            }
            g.writeEndArray();
            g.writeEndObject();
        }
    }

    public static Plan load(Path file) throws IOException {
        return JSON.readValue(file.toFile(), Plan.class);
    }

    public Map<String, List<PlanEntry>> writableByFile() {
        Map<String, List<PlanEntry>> out = new LinkedHashMap<>();
        for (PlanEntry e : entries) {
            if (e.labels() != null) {
                out.computeIfAbsent(e.file(), k -> new ArrayList<>()).add(e);
            }
        }
        return out;
    }
}
