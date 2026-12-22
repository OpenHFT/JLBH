/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.jlbh;

import net.openhft.chronicle.core.Jvm;
import net.openhft.chronicle.threads.MediumEventLoop;
import net.openhft.chronicle.threads.Pauser;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class StalledEventLoopWarmupWatchdogTest {
    @Test
    void stalledEventLoopWarmupTriggersSampleTimeoutWatchdogAndStopsJitterMonitor() throws Exception {
        JLBH jlbh = new JLBH(new JLBHOptions()
                .warmUpIterations(50)
                .iterations(50)
                .runs(1)
                .throughput(10_000)
                .timeout(150)
                .accountForCoordinatedOmission(true)
                .jlbhTask(new JLBHTask() {
                    @Override public void init(JLBH lbh) { }
                    @Override public void run(long startTimeNS) { /* stalled async reply: never calls sampleNanos */ }
                }));

        ExecutorService callerExec = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "stalled-warmup-caller");
            t.setDaemon(true);
            return t;
        });
        try (MediumEventLoop loop = new MediumEventLoop(null, "jlbh-stalled-warmup", Pauser.millis(1), true, "none")) {
            loop.start();
            Future<Throwable> outcome = callerExec.submit(() -> {
                try {
                    jlbh.eventLoopHandler(loop);
                    return null;
                } catch (Throwable t) {
                    return t;
                }
            });
            Throwable thrown = outcome.get(3, TimeUnit.SECONDS);
            assertNotNull(thrown, "Stalled warmup must abort rather than returning normally");
            assertTrue(thrown instanceof IllegalStateException, "Expected IllegalStateException, got: " + thrown);

            Field monitorField = JLBH.class.getDeclaredField("osJitterMonitor");
            monitorField.setAccessible(true);
            Thread monitor = (Thread) monitorField.get(jlbh);
            assertNotNull(monitor);
            monitor.join(TimeUnit.SECONDS.toMillis(2));
            assertFalse(monitor.isAlive(), "osJitterMonitor must terminate after stalled warmup watchdog aborts!");

            Field checkerField = JLBH.class.getDeclaredField("sampleTimeoutChecker");
            checkerField.setAccessible(true);
            assertNull(checkerField.get(jlbh), "sampleTimeoutChecker must be cleared on warmup failure!");
        } finally {
            callerExec.shutdownNow();
        }
    }

    @Test
    void interruptingTheCallerDuringWarmupStopsIssuingTasksOnTheLoop() throws Exception {
        AtomicInteger issued = new AtomicInteger();
        CountDownLatch warmingUp = new CountDownLatch(1);
        JLBH jlbh = new JLBH(new JLBHOptions()
                .warmUpIterations(1_000_000)
                .iterations(50)
                .runs(1)
                .throughput(10_000)
                .accountForCoordinatedOmission(true)
                .jlbhTask(new JLBHTask() {
                    @Override public void init(JLBH lbh) { }
                    @Override public void run(long startTimeNS) {
                        issued.incrementAndGet();
                        warmingUp.countDown();
                        Jvm.pause(1);
                    }
                }));

        try (MediumEventLoop loop = new MediumEventLoop(null, "jlbh-interrupted-warmup", Pauser.millis(1), true, "none")) {
            loop.start();
            AtomicReference<Throwable> outcome = new AtomicReference<>();
            Thread caller = new Thread(() -> {
                try {
                    jlbh.eventLoopHandler(loop);
                } catch (Throwable t) {
                    outcome.set(t);
                }
            }, "interrupted-warmup-caller");
            caller.setDaemon(true);
            caller.start();
            assertTrue(warmingUp.await(5, TimeUnit.SECONDS), "warm-up did not start");
            caller.interrupt();
            caller.join(TimeUnit.SECONDS.toMillis(5));
            assertFalse(caller.isAlive(), "caller did not return after the interrupt");
            assertTrue(outcome.get() instanceof IllegalStateException, "Expected IllegalStateException, got: " + outcome.get());

            // The handler was added after the warm-up handler, so once it has run twice the
            // loop has passed the warm-up handler at least once since the caller returned.
            CountDownLatch passes = new CountDownLatch(2);
            loop.addHandler(() -> {
                passes.countDown();
                return false;
            });
            assertTrue(passes.await(5, TimeUnit.SECONDS), "event loop is not running");
            int afterFailure = issued.get();
            Jvm.pause(200);
            assertEquals(afterFailure, issued.get(), "warm-up tasks still run after eventLoopHandler failed");
        }
    }

    @Test
    void interruptingTheCallerDuringWarmupLeavesOtherWorkOnTheLoopRunning() throws Exception {
        CountDownLatch warmingUp = new CountDownLatch(1);
        CountDownLatch otherWarmingUp = new CountDownLatch(1);
        CountDownLatch otherComplete = new CountDownLatch(1);
        AtomicInteger otherIssued = new AtomicInteger();
        JLBH interrupted = benchmark(1_000_000, new AtomicInteger(), warmingUp, new CountDownLatch(1), 1);
        JLBH other = benchmark(300, otherIssued, otherWarmingUp, otherComplete, 0);

        try (MediumEventLoop loop = new MediumEventLoop(null, "jlbh-shared-warmup", Pauser.millis(1), true, "none")) {
            AtomicInteger interruptsSeen = new AtomicInteger();
            loop.addHandler(() -> {
                if (Thread.currentThread().isInterrupted())
                    interruptsSeen.incrementAndGet();
                return false;
            });
            loop.start();
            FutureTask<Void> interruptedCall = callEventLoopHandler(interrupted, loop);
            FutureTask<Void> otherCall = callEventLoopHandler(other, loop);
            Thread caller = startDaemon(interruptedCall, "interrupted-warmup-caller");
            startDaemon(otherCall, "other-warmup-caller");
            assertTrue(warmingUp.await(5, TimeUnit.SECONDS), "warm-up did not start");
            assertTrue(otherWarmingUp.await(5, TimeUnit.SECONDS), "other warm-up did not start");

            caller.interrupt();
            ExecutionException failure = assertThrows(ExecutionException.class, () -> interruptedCall.get(5, TimeUnit.SECONDS));
            assertTrue(failure.getCause() instanceof IllegalStateException, "Expected IllegalStateException, got: " + failure.getCause());

            otherCall.get(10, TimeUnit.SECONDS);
            assertTrue(otherComplete.await(10, TimeUnit.SECONDS), "the other benchmark on the loop did not finish");
            assertEquals(300 + 2 * 50, otherIssued.get(), "tasks issued by the other benchmark");
            assertEquals(0, interruptsSeen.get(), "the caller's event loop thread was interrupted");
        }
    }

    @Test
    void failureInInitBeforeWarmupAllowsAnotherAttempt() throws Exception {
        AtomicInteger inits = new AtomicInteger();
        CountDownLatch complete = new CountDownLatch(1);
        JLBH jlbh = new JLBH(new JLBHOptions()
                .warmUpIterations(10)
                .iterations(50)
                .runs(1)
                .throughput(10_000)
                .recordOSJitter(false)
                .accountForCoordinatedOmission(true)
                .jlbhTask(new JLBHTask() {
                    private JLBH lbh;

                    @Override public void init(JLBH lbh) {
                        if (inits.getAndIncrement() == 0)
                            throw new IllegalArgumentException("first init fails");
                        this.lbh = lbh;
                    }
                    @Override public void run(long startTimeNS) { lbh.sampleNanos(100); }
                    @Override public void complete() { complete.countDown(); }
                }));

        try (MediumEventLoop loop = new MediumEventLoop(null, "jlbh-init-retry", Pauser.millis(1), true, "none")) {
            loop.start();
            assertThrows(IllegalArgumentException.class, () -> jlbh.eventLoopHandler(loop));
            jlbh.eventLoopHandler(loop);
            assertTrue(complete.await(10, TimeUnit.SECONDS), "second attempt did not finish");
        }
    }

    private static JLBH benchmark(int warmUpIterations, AtomicInteger issued, CountDownLatch started,
                                  CountDownLatch complete, int pauseMillis) {
        return new JLBH(new JLBHOptions()
                .warmUpIterations(warmUpIterations)
                .iterations(50)
                .runs(2)
                .throughput(5_000)
                .recordOSJitter(false)
                .accountForCoordinatedOmission(true)
                .jlbhTask(new JLBHTask() {
                    private JLBH lbh;

                    @Override public void init(JLBH lbh) { this.lbh = lbh; }
                    @Override public void run(long startTimeNS) {
                        issued.incrementAndGet();
                        started.countDown();
                        if (pauseMillis > 0)
                            Jvm.pause(pauseMillis);
                        lbh.sampleNanos(100);
                    }
                    @Override public void complete() { complete.countDown(); }
                }));
    }

    private static FutureTask<Void> callEventLoopHandler(JLBH jlbh, MediumEventLoop loop) {
        return new FutureTask<>(() -> {
            jlbh.eventLoopHandler(loop);
            return null;
        });
    }

    private static Thread startDaemon(Runnable task, String name) {
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }
}
