/*
 * Copyright 2026 Ronny Trommer <ronny@no42.org>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package org.no42.rrdlift.backfill;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Runs tasks on a fixed number of threads and holds at most {@code limit} of them, queued or running, so a caller
 * feeding it from a large source never holds more than {@code limit} tasks in memory. When the caller is interrupted
 * in {@link #submit} or {@link #close}, tasks that have not started are dropped, running tasks finish, and the
 * interrupt is thrown on.
 */
final class BoundedExecutor implements AutoCloseable {

    private final ThreadPoolExecutor pool;
    private final Semaphore slots;

    BoundedExecutor(int threads, int limit) {
        pool = new ThreadPoolExecutor(threads, threads, 0, TimeUnit.MILLISECONDS, new LinkedBlockingQueue<>());
        slots = new Semaphore(limit);
    }

    /** Hands {@code task} to the threads once fewer than {@code limit} tasks are queued or running; blocks until then. */
    void submit(Runnable task) throws InterruptedException {
        try {
            slots.acquire();
        } catch (InterruptedException e) {
            abort();
            throw e;
        }
        try {
            pool.execute(() -> {
                try {
                    task.run();
                } finally {
                    slots.release();
                }
            });
        } catch (RuntimeException e) {
            slots.release(); // rejected once an interrupt shut the pool down
            throw e;
        }
    }

    /** Waits until every submitted task has run. */
    @Override
    public void close() throws InterruptedException {
        pool.shutdown();
        try {
            pool.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS);
        } catch (InterruptedException e) {
            abort();
            throw e;
        }
    }

    /** Drops the tasks that have not started and waits for the running ones, even if interrupted again. */
    private void abort() {
        List<Runnable> dropped = new ArrayList<>();
        pool.getQueue().drainTo(dropped);
        slots.release(dropped.size());
        pool.shutdown();
        boolean interrupted = false;
        while (!pool.isTerminated()) {
            try {
                pool.awaitTermination(Long.MAX_VALUE, TimeUnit.NANOSECONDS);
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
