/*
 * Copyright 2026 Ronny Trommer <ronny@no42.org>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package org.no42.rrdlift.plan;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.no42.rrdlift.labels.SnapshotInfo;

class PlanFileTest {

    private static PlanEntry entry(String file, String ds, EntryClass cls) {
        return new PlanEntry(file, "snmp/1/" + file, ds, "gauge", cls, Map.of("__name__", ds), 3, null);
    }

    private static List<PlanFile.FileEntries> groups(PlanFile plan) throws Exception {
        List<PlanFile.FileEntries> out = new ArrayList<>();
        plan.forEach(g -> out.add(g));
        return out;
    }

    private static Plan splitPlan() {
        return new Plan("rrd", 1, 2, List.of(
                entry("a.rrd", "x", EntryClass.MATCHED),
                entry("b.rrd", "x", EntryClass.MATCHED),
                entry("c.rrd", "x", EntryClass.ORPHAN_COMPLETE),
                entry("a.rrd", "y", EntryClass.ORPHAN_COMPLETE)));
    }

    @Test
    void groupsAFileSplitByOrphans(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("plan.json");
        splitPlan().save(file);

        List<PlanFile.FileEntries> groups = groups(PlanFile.open(file));

        assertThat(groups).extracting(PlanFile.FileEntries::file).containsExactly("b.rrd", "a.rrd", "c.rrd");
        assertThat(groups.get(1).entries()).extracting(PlanEntry::dsName).containsExactly("x", "y");
    }

    @Test
    void writesHeaderBeforeEntries(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("plan.json");
        SnapshotInfo snapshot = new SnapshotInfo(10, 9, "http://b", "h", List.of("node"));
        Plan plan = splitPlan().withSnapshot(snapshot);
        plan.save(file);

        String text = Files.readString(file);
        assertThat(text.indexOf("\"format\"")).isLessThan(text.indexOf("\"snapshot\""));
        assertThat(text.indexOf("\"snapshot\"")).isLessThan(text.indexOf("\"entries\""));
        assertThat(PlanFile.open(file).snapshot()).isEqualTo(snapshot);
        Plan loaded = Plan.load(file);
        assertThat(loaded.entries()).containsExactlyInAnyOrderElementsOf(plan.entries());
        assertThat(loaded.snapshot()).isEqualTo(snapshot);
    }

    @Test
    void readsFormatOneWhole(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("old.json");
        Files.writeString(file, """
                {"rrdDir":"rrd","createdAt":1,"oldestSampleSec":2,"entries":[
                 {"file":"a.rrd","resourceId":"r","dsName":"x","mtype":"gauge","entryClass":"MATCHED",
                  "labels":{"__name__":"x"},"samples":3,"note":null},
                 {"file":"b.rrd","resourceId":"r","dsName":"x","mtype":"gauge","entryClass":"MATCHED",
                  "labels":{"__name__":"x"},"samples":3,"note":null},
                 {"file":"a.rrd","resourceId":"r","dsName":"y","mtype":"gauge","entryClass":"MATCHED",
                  "labels":{"__name__":"y"},"samples":3,"note":null}],
                 "snapshot":{"snapshotSec":10,"cutoverSec":9,"backendUrl":"http://b","configHash":"h",
                  "expectedKeys":["node"]}}
                """);
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        PrintStream old = System.err;
        System.setErr(new PrintStream(err, true));
        PlanFile plan;
        try {
            plan = PlanFile.open(file);
        } finally {
            System.setErr(old);
        }

        assertThat(groups(plan)).extracting(PlanFile.FileEntries::file).containsExactly("a.rrd", "b.rrd");
        assertThat(groups(plan).get(0).entries()).hasSize(2);
        assertThat(plan.snapshot()).isNotNull();
        assertThat(err.toString()).contains("was written by an older rrdlift and is loaded whole");
    }

    @Test
    void refusesAPlanThatChanged(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("plan.json");
        splitPlan().save(file);
        PlanFile plan = PlanFile.open(file);
        new Plan("rrd", 2, 2, splitPlan().entries()).save(file);

        assertThatThrownBy(() -> plan.forEach(g -> true))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("changed since this run started");
    }

    @Test
    void refusesAPlanWhoseModificationTimeChanged(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("plan.json");
        splitPlan().save(file);
        PlanFile plan = PlanFile.open(file);
        Files.setLastModifiedTime(file, FileTime.fromMillis(Files.getLastModifiedTime(file).toMillis() + 1000));

        assertThatThrownBy(() -> plan.forEach(g -> true))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("changed since this run started");
    }

    @Test
    void namesTheFileWhenTheFormatIsNotANumber(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("plan.json");
        Files.writeString(file, "{\"format\":\"two\",\"rrdDir\":\"/x\",\"createdAt\":1,\"entries\":[]}");

        assertThatThrownBy(() -> PlanFile.open(file))
                .isInstanceOf(IOException.class)
                .hasMessage(file + " has plan format \"two\"; this rrdlift reads format 2");
    }

    @Test
    void namesTheFileWhenTheFormatDoesNotFitAnInt(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("plan.json");
        Files.writeString(file, "{\"format\":99999999999,\"rrdDir\":\"/x\",\"createdAt\":1,\"entries\":[]}");

        assertThatThrownBy(() -> PlanFile.open(file))
                .isInstanceOf(IOException.class)
                .hasMessage(file + " has plan format \"99999999999\"; this rrdlift reads format 2");
    }

    @Test
    void failedSaveRemovesTheTemporaryFile(@TempDir Path tmp) throws Exception {
        Path target = tmp.resolve("plan.json");
        Files.createDirectory(target);
        Files.writeString(target.resolve("keep"), "x");

        assertThatThrownBy(() -> splitPlan().save(target)).isInstanceOf(IOException.class);
        assertThat(tmp.resolve("plan.json.tmp")).doesNotExist();
    }

    @Test
    void stopsWhenTheVisitorSaysSo(@TempDir Path tmp) throws Exception {
        Path file = tmp.resolve("plan.json");
        splitPlan().save(file);
        List<String> visited = new ArrayList<>();

        PlanFile.open(file).forEach(g -> {
            visited.add(g.file());
            return false;
        });

        assertThat(visited).containsExactly("b.rrd");
    }

    @Test
    void saveLeavesNoTemporaryFile(@TempDir Path tmp) throws Exception {
        splitPlan().save(tmp.resolve("plan.json"));

        try (Stream<Path> files = Files.list(tmp)) {
            assertThat(files).extracting(p -> p.getFileName().toString()).containsExactly("plan.json");
        }
    }

    @Test
    void writableKeepsOnlyEntriesWithLabels() {
        PlanEntry skipped = new PlanEntry("a.rrd", "r", "z", "gauge", EntryClass.SKIPPED, null, 0, "n");
        PlanFile.FileEntries g = new PlanFile.FileEntries("a.rrd",
                List.of(entry("a.rrd", "x", EntryClass.MATCHED), skipped));

        assertThat(g.writable()).extracting(PlanEntry::dsName).containsExactly("x");
    }
}
