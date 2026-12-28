/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.jlbh;

import net.openhft.chronicle.threads.MediumEventLoop;
import net.openhft.chronicle.threads.Pauser;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class EventLoopJitterLifetimeTest {
    @Test
    void completedBenchmarkReleasesItsWorkerWhileTheLoopRemainsOpen() throws Exception {
        exercise(false, false);
    }

    @Test
    void stoppedLoopReleasesTheMeasuredWorker() throws Exception {
        exercise(true, false);
    }

    @Test
    void retriedTaskKeepsMonitoringUntilTheHandlerFinishes() throws Exception {
        exercise(false, true);
    }

    private static void exercise(boolean stopEarly, boolean transientFailure) throws Exception {
        CountDownLatch measured = new CountDownLatch(1);
        CountDownLatch completed = new CountDownLatch(1);
        AtomicBoolean monitoringDuringRetry = new AtomicBoolean();
        class Task implements JLBHTask {
            JLBH benchmark;
            AtomicBoolean running;
            int calls;

            public void init(JLBH jlbh) {
                benchmark = jlbh;
            }

            public void run(long start) {
                ++calls;
                if (calls == 2 && transientFailure)
                    throw new IllegalStateException("transient benchmark task failure");
                if (calls == 3 && transientFailure)
                    monitoringDuringRetry.set(running.get());
                if (calls > 1)
                    measured.countDown();
                if (calls == 1 || !stopEarly)
                    benchmark.sample(10);
            }

            public void complete() {
                completed.countDown();
            }
        }
        Task task = new Task();
        JLBH benchmark = new JLBH(new JLBHOptions().warmUpIterations(1).iterations(3).runs(2)
                .throughput(1000).jlbhTask(task));
        Thread worker = (Thread) field(benchmark, "osJitterMonitor");
        task.running = (AtomicBoolean) field(worker, "running");
        try (MediumEventLoop loop = new MediumEventLoop(null, "measured-jitter", Pauser.millis(1), true, "none")) {
            loop.start();
            benchmark.eventLoopHandler(loop);
            assertTrue(measured.await(5, TimeUnit.SECONDS));
            if (stopEarly) {
                loop.stop();
                assertEquals(1, completed.getCount());
            } else {
                assertTrue(completed.await(5, TimeUnit.SECONDS));
                assertFalse(loop.isStopped());
                if (transientFailure)
                    assertTrue(monitoringDuringRetry.get(), "a retried task still owns its jitter monitor");
            }
            worker.join(2000);
            assertFalse(worker.isAlive(), "the measured handler has finished");
        } finally {
            task.running.set(false);
            worker.join(5000);
        }
    }

    private static Object field(Object object, String name) throws ReflectiveOperationException {
        Field field = object.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(object);
    }
}
