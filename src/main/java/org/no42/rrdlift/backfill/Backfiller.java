/*
 * Copyright 2026 Ronny Trommer <ronny@no42.org>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package org.no42.rrdlift.backfill;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.no42.rrdlift.plan.LabelHash;
import org.no42.rrdlift.plan.PlanEntry;
import org.no42.rrdlift.plan.PlanFile;
import org.no42.rrdlift.prom.PromClient;
import org.no42.rrdlift.prom.TimeSeries;
import org.no42.rrdlift.prom.WriteException;
import org.no42.rrdlift.rrd.RrdFile;
import org.no42.rrdlift.rrd.RrdOpener;
import org.no42.rrdlift.samples.Pass;
import org.no42.rrdlift.samples.SampleGenerator;
import org.no42.rrdlift.samples.Series;

/** Writes the planned history pass by pass, file by file, with retries, a rate limit and a checkpoint. */
public final class Backfiller {

    public record Outcome(boolean paused, int done, int failed, long samples, String pauseReason) {}

    /** The backend stayed unavailable through every retry. */
    static final class PauseException extends Exception {
        PauseException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    private final PromClient client;
    private final RrdOpener opener;
    private final Checkpoint checkpoint;
    private final RateLimiter limiter;
    private final int threads;
    private final int batchSamples;
    private final int maxRetries;
    private final RateLimiter.Sleeper backoff;
    private final PrintStream log;

    static final int IN_FLIGHT_PER_THREAD = 4;

    /** Runs before each pass; throwing stops the backfill before the pass writes anything. */
    public interface PassGuard {
        void beforePass(Pass pass) throws IOException;
    }

    private PassGuard passGuard = pass -> { };

    public void setPassGuard(PassGuard guard) {
        this.passGuard = guard;
    }

    public Backfiller(PromClient client, RrdOpener opener, Checkpoint checkpoint, RateLimiter limiter, int threads,
                      int batchSamples, int maxRetries, RateLimiter.Sleeper backoff, PrintStream log) {
        this.client = client;
        this.opener = opener;
        this.checkpoint = checkpoint;
        this.limiter = limiter;
        this.threads = threads;
        this.batchSamples = batchSamples;
        this.maxRetries = maxRetries;
        this.backoff = backoff;
        this.log = log;
    }

    /**
     * Writes both passes of every planned file, reading the plan one file at a time. Files already DONE in the
     * checkpoint are skipped unless their planned labels changed; with {@code retryFailed} only FAILED files run.
     */
    public Outcome run(PlanFile plan, boolean retryFailed) throws IOException, InterruptedException {
        int done = 0;
        int failed = 0;
        long samples = 0;
        for (Pass pass : List.of(Pass.RECENT, Pass.OLDER)) {
            passGuard.beforePass(pass);
            Map<String, Checkpoint.Entry> state = checkpoint.load(pass.name());
            AtomicReference<String> pause = new AtomicReference<>();
            AtomicReference<Throwable> error = new AtomicReference<>();
            AtomicInteger passDone = new AtomicInteger();
            AtomicInteger passFailed = new AtomicInteger();
            AtomicLong passSamples = new AtomicLong();
            long[] rewritten = {0};
            // A queue of every file would hold the plan in memory; a few files per thread keep the workers busy.
            Semaphore slots = new Semaphore(IN_FLIGHT_PER_THREAD * Math.max(1, threads));
            ExecutorService pool = Executors.newFixedThreadPool(Math.max(1, threads));
            try {
                plan.forEach(group -> {
                    if (pause.get() != null || error.get() != null) {
                        return false;
                    }
                    List<PlanEntry> writable = group.writable();
                    if (writable.isEmpty()) {
                        return true;
                    }
                    String file = group.file();
                    String hash = LabelHash.of(writable);
                    Checkpoint.Entry last = state.get(file);
                    boolean todo = retryFailed
                            ? last != null && last.status() == Checkpoint.Status.FAILED
                            : last == null || (last.status() == Checkpoint.Status.DONE && last.labelHash() != null
                                    && !last.labelHash().equals(hash));
                    if (!todo) {
                        return true;
                    }
                    if (last != null && last.status() == Checkpoint.Status.DONE) {
                        rewritten[0]++;
                    }
                    slots.acquire();
                    pool.execute(() -> {
                        try {
                            if (pause.get() != null || error.get() != null) {
                                return;
                            }
                            Checkpoint.Entry e = processFile(file, writable, pass, hash);
                            if (e.status() == Checkpoint.Status.DONE) {
                                passDone.incrementAndGet();
                                passSamples.addAndGet(e.samples());
                            } else {
                                passFailed.incrementAndGet();
                                log.println("backfill: FAILED " + e.file() + " (" + pass + "): " + e.error());
                            }
                        } catch (PauseException e) {
                            pause.compareAndSet(null, e.getMessage()); // before the next task on this thread starts
                        } catch (Throwable e) {
                            if (e instanceof InterruptedException) {
                                Thread.currentThread().interrupt();
                            }
                            error.compareAndSet(null, e); // stop starting files; not a backend outage
                        } finally {
                            slots.release();
                        }
                    });
                    return true;
                });
            } finally {
                pool.shutdown();
                pool.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS);
            }
            done += passDone.get();
            failed += passFailed.get();
            samples += passSamples.get();
            Throwable failure = error.get();
            if (failure != null) {
                String message = failure.getMessage() != null ? failure.getMessage() : failure.getClass().getSimpleName();
                throw new IOException("backfill aborted: " + message, failure);
            }
            if (rewritten[0] > 0) {
                log.println("backfill: " + rewritten[0] + " files rewritten because their planned labels changed;"
                        + " series under the old labels remain in the backend");
            }
            log.printf("backfill: pass %s: %d files done, %d failed so far%n", pass, done, failed);
            if (pause.get() != null) {
                log.println("backfill: paused: " + pause.get());
                return new Outcome(true, done, failed, samples, pause.get());
            }
        }
        return new Outcome(false, done, failed, samples, null);
    }

    private Checkpoint.Entry processFile(String file, List<PlanEntry> entries, Pass pass, String labelHash)
            throws Exception {
        Map<String, Series> byDs = new HashMap<>();
        try {
            RrdFile rrd = opener.open(Path.of(file));
            for (Series s : SampleGenerator.generate(rrd, pass)) {
                byDs.put(s.dsName(), s);
            }
        } catch (IOException | RuntimeException e) {
            String message = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
            return record(file, pass, Checkpoint.Status.FAILED, 0, 1, "read: " + message, labelHash);
        }
        for (PlanEntry e : entries) {
            if (!byDs.containsKey(e.dsName())) {
                return record(file, pass, Checkpoint.Status.FAILED, 0, 1,
                        "planned data source " + e.dsName() + " missing from file", labelHash);
            }
        }
        List<TimeSeries> batch = new ArrayList<>();
        int inBatch = 0;
        long written = 0;
        int attempts = 1;
        try {
            for (PlanEntry e : entries) {
                Series s = byDs.get(e.dsName());
                for (int from = 0; from < s.size(); from += batchSamples) {
                    int to = Math.min(s.size(), from + batchSamples);
                    if (inBatch + (to - from) > batchSamples && !batch.isEmpty()) {
                        attempts = Math.max(attempts, send(batch, inBatch));
                        written += inBatch;
                        batch = new ArrayList<>();
                        inBatch = 0;
                    }
                    batch.add(new TimeSeries(e.labels(), Arrays.copyOfRange(s.timesMs(), from, to),
                            Arrays.copyOfRange(s.values(), from, to)));
                    inBatch += to - from;
                }
            }
            if (!batch.isEmpty()) {
                attempts = Math.max(attempts, send(batch, inBatch));
                written += inBatch;
            }
        } catch (WriteException e) {
            return record(file, pass, Checkpoint.Status.FAILED, written, attempts, "HTTP " + e.status() + ": " + e.body(), labelHash);
        }
        return record(file, pass, Checkpoint.Status.DONE, written, attempts, null, labelHash);
    }

    /**
     * Returns the attempt number that succeeded. Throws WriteException for permanent errors.
     * Charges the rate limiter for every attempt, so retries count against {@code --rate}.
     */
    private int send(List<TimeSeries> batch, int samples) throws WriteException, PauseException, InterruptedException {
        IOException last = null;
        for (int attempt = 1; attempt <= maxRetries + 1; attempt++) {
            limiter.acquire(samples);
            try {
                client.write(batch);
                return attempt;
            } catch (WriteException e) {
                if (e.credentialsRejected()) {
                    // Every later file would fail the same way, so stop instead of marking them all FAILED.
                    throw new PauseException("the backend refused the credentials (" + e.getMessage() + "). Check "
                            + "the backend credentials and their permissions.", e);
                }
                if (!e.retryable()) {
                    throw e;
                }
                last = e;
            } catch (IOException e) {
                last = e;
            }
            if (attempt <= maxRetries) {
                backoff.sleepNanos(TimeUnit.SECONDS.toNanos(backoffSeconds(attempt)));
            }
        }
        throw new PauseException("backend unavailable after " + (maxRetries + 1) + " attempts: " + last.getMessage(), last);
    }

    /** 1 s, 2 s, 4 s ... capped at 60 s; the shift is capped first so large attempts cannot overflow. */
    static long backoffSeconds(int attempt) {
        return Math.min(60L, 1L << Math.min(attempt - 1, 6));
    }

    private Checkpoint.Entry record(String file, Pass pass, Checkpoint.Status status, long samples, int attempts,
                                    String error, String labelHash) throws IOException {
        Checkpoint.Entry e = new Checkpoint.Entry(file, pass.name(), status, samples, attempts, error, labelHash);
        checkpoint.append(e);
        return e;
    }
}
