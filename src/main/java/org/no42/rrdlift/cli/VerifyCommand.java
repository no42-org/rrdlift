/*
 * Copyright 2026 Ronny Trommer <ronny@no42.org>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package org.no42.rrdlift.cli;

import java.nio.file.Path;
import java.util.Set;
import java.util.StringJoiner;
import java.util.TreeMap;
import java.util.concurrent.Callable;
import java.util.function.Predicate;
import org.no42.rrdlift.backfill.Checkpoint;
import org.no42.rrdlift.plan.PlanFile;
import org.no42.rrdlift.prom.PromClient;
import org.no42.rrdlift.verify.Verifier;
import picocli.CommandLine.Command;
import picocli.CommandLine.Mixin;
import picocli.CommandLine.Option;

@Command(name = "verify", mixinStandardHelpOptions = true,
        description = "Checks that every planned file is backfilled and compares a sample with the RRD files. "
                + "Exit 1 on any mismatch or any file not done.")
public final class VerifyCommand implements Callable<Integer> {

    private static final int USAGE = 64;

    @Option(names = "--plan", required = true)
    Path plan;

    @Mixin
    Connection connection;

    @Mixin
    ReaderOptions readerOptions;

    @Option(names = "--state-dir", defaultValue = ".")
    Path stateDir;

    @Option(names = "--sample", defaultValue = "1", description = "Percent of files to check (plus every retried file)")
    double percent;

    @Option(names = "--all", description = "Check every file")
    boolean all;

    @Option(names = "--seed", defaultValue = "1")
    long seed;

    @Option(names = "--tolerance", defaultValue = "0", description = "Relative tolerance; 0 means exact")
    double tolerance;

    @Override
    public Integer call() {
        if (connection.readUrl == null) {
            System.err.println("verify: --read-url is required");
            return USAGE;
        }
        try {
            PlanFile p = PlanFile.open(plan);
            Checkpoint checkpoint = new Checkpoint(stateDir);
            Verifier.Completeness c = Verifier.completeness(p, checkpoint);
            System.out.printf("verify: %d files planned, %d done in both passes, %d not done%n",
                    c.writableFiles(), c.writableFiles() - c.notDone(), c.notDone());
            c.firstNotDone().forEach(f -> System.out.println("NOT DONE " + f));
            if (c.notDone() > c.firstNotDone().size()) {
                System.out.printf("... and %d more; rerun backfill, with --retry-failed for failed files%n",
                        c.notDone() - c.firstNotDone().size());
            }
            if (!c.notMigrated().isEmpty()) {
                System.out.println("NOT MIGRATED (by plan):");
                c.notMigrated().forEach((cls, n) -> System.out.printf("  %s %d%n", cls, n));
                System.out.println("  see not-migrated.txt from plan for the list");
            }
            Predicate<String> wanted = all ? f -> true : Set.copyOf(Verifier.select(p, checkpoint, percent, seed))::contains;
            Verifier.Report r = new Verifier(connection.client(), readerOptions.opener(), tolerance).verify(p, wanted);
            r.firstMismatches().forEach(m -> System.out.printf(
                    "MISMATCH %s %s at %d: %s expected=%s actual=%s%n",
                    m.file(), m.dsName(), m.timeMs(), m.kind(), m.expected(), m.actual()));
            if (r.mismatchCount() > r.firstMismatches().size()) {
                StringJoiner byKind = new StringJoiner(", ", "(", ")");
                new TreeMap<>(r.mismatchesByKind()).forEach((kind, n) -> byKind.add(kind + " " + n));
                System.out.printf("... and %d more not shown %s%n", r.mismatchCount() - r.firstMismatches().size(),
                        byKind);
            }
            System.out.printf("verify: %d files, %d series, %d samples, %d mismatches%n",
                    r.files(), r.series(), r.samples(), r.mismatchCount());
            if (r.onlyMissing()) {
                System.out.println("verify: every mismatch is a missing sample. " + PromClient.READBACK_HINT);
            }
            return r.mismatchCount() == 0 && c.notDone() == 0 ? 0 : 1;
        } catch (Exception e) {
            System.err.println("verify: " + e.getMessage());
            return 1;
        }
    }
}
