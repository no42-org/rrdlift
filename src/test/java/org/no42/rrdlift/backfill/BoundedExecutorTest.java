/*
 * Copyright 2026 Ronny Trommer <ronny@no42.org>
 * SPDX-License-Identifier: AGPL-3.0-or-later
 */
package org.no42.rrdlift.backfill;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

@Timeout(30)
class BoundedExecutorTest {

    /** A task that signals when it starts and runs until released. */
    static final class Blocker implements Runnable {
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicBoolean finished = new AtomicBoolean();

        @Override
        public void run() {
            started.countDown();
            try {
                release.await();
                finished.set(true);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** Runs {@code body} on a new thread and returns it, with any exception it threw in {@code thrown}. */
    static Thread start(ThrowingRunnable body, AtomicReference<Throwable> thrown) {
        Thread t = new Thread(() -> {
            try {
                body.run();
            } catch (Throwable e) {
                thrown.set(e);
            }
        });
        t.start();
        return t;
    }

    interface ThrowingRunnable {
        void run() throws Exception;
    }

    static void awaitBlocked(Thread t) throws InterruptedException {
        while (t.getState() != Thread.State.WAITING && t.getState() != Thread.State.TIMED_WAITING) {
            Thread.sleep(5);
        }
    }

    @Test
    void submitBlocksWhileTheLimitIsReached() throws Exception {
        BoundedExecutor executor = new BoundedExecutor(1, 2);
        Blocker running = new Blocker();
        executor.submit(running);
        executor.submit(() -> { });
        running.started.await();

        AtomicReference<Throwable> thrown = new AtomicReference<>();
        Thread third = start(() -> executor.submit(() -> { }), thrown);
        third.join(200);
        assertThat(third.isAlive()).isTrue();

        running.release.countDown();
        third.join(5000);
        assertThat(third.isAlive()).isFalse();
        assertThat(thrown.get()).isNull();
        executor.close();
    }

    @Test
    void interruptDuringCloseDropsQueuedTasksAndRunningOnesFinish() throws Exception {
        BoundedExecutor executor = new BoundedExecutor(1, 3);
        Blocker running = new Blocker();
        AtomicBoolean queuedRan = new AtomicBoolean();
        executor.submit(running);
        executor.submit(() -> queuedRan.set(true));
        executor.submit(() -> queuedRan.set(true));
        running.started.await();

        AtomicReference<Throwable> thrown = new AtomicReference<>();
        Thread closer = start(executor::close, thrown);
        awaitBlocked(closer);
        closer.interrupt();
        TimeUnit.MILLISECONDS.sleep(500); // lets the interrupted thread drop the queue before the running task ends
        running.release.countDown();
        closer.join(5000);

        assertThat(closer.isAlive()).isFalse();
        assertThat(thrown.get()).isInstanceOf(InterruptedException.class);
        assertThat(running.finished).isTrue();
        assertThat(queuedRan).isFalse();
    }

    @Test
    void interruptDuringSubmitDropsQueuedTasksAndRunningOnesFinish() throws Exception {
        BoundedExecutor executor = new BoundedExecutor(1, 2);
        Blocker running = new Blocker();
        AtomicBoolean queuedRan = new AtomicBoolean();
        executor.submit(running);
        executor.submit(() -> queuedRan.set(true));
        running.started.await();

        AtomicReference<Throwable> thrown = new AtomicReference<>();
        Thread submitter = start(() -> executor.submit(() -> queuedRan.set(true)), thrown);
        awaitBlocked(submitter);
        submitter.interrupt();
        TimeUnit.MILLISECONDS.sleep(500); // lets the interrupted thread drop the queue before the running task ends
        running.release.countDown();
        submitter.join(5000);

        assertThat(submitter.isAlive()).isFalse();
        assertThat(thrown.get()).isInstanceOf(InterruptedException.class);
        assertThat(running.finished).isTrue();
        assertThat(queuedRan).isFalse();
    }

    @Test
    void aFailingTaskReleasesItsSlot() throws Exception {
        BoundedExecutor executor = new BoundedExecutor(1, 1);
        executor.submit(() -> {
            throw new IllegalStateException("boom");
        });
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        Thread second = start(() -> executor.submit(() -> { }), thrown);
        second.join(5000);

        assertThat(second.isAlive()).isFalse();
        assertThat(thrown.get()).isNull();
        executor.close();
    }

    @Test
    void submitAfterAnInterruptIsRejectedWithoutBlocking() throws Exception {
        BoundedExecutor executor = new BoundedExecutor(1, 1);
        Blocker running = new Blocker();
        executor.submit(running);
        running.started.await();
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        Thread submitter = start(() -> executor.submit(() -> { }), thrown);
        awaitBlocked(submitter);
        submitter.interrupt();
        TimeUnit.MILLISECONDS.sleep(500);
        running.release.countDown();
        submitter.join(5000);

        for (int i = 0; i < 3; i++) {
            assertThatThrownBy(() -> executor.submit(() -> { })).isInstanceOf(RejectedExecutionException.class);
        }
    }
}
