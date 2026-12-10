/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.jlbh;

import org.junit.jupiter.api.Test;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.locks.LockSupport;
import static org.junit.jupiter.api.Assertions.*;

class BenchmarkLifecycleBoundaryTest {
    @Test
    void bothTimingModesCompleteFastAndSlowRunsWithOrderedTimestamps() {
        for (boolean coordinated : new boolean[]{false, true}) {
            for (int throughput : new int[]{100, 1_000_000}) {
                List<Long> starts = new ArrayList<>();
                JLBHTask task = new JLBHTask() {
                    JLBH harness;
                    boolean warmed;
                    public void init(JLBH jlbh) { harness = jlbh; }
                    @Override
                    public void warmedUp() { warmed = true; }
                    public void run(long start) {
                        if (warmed) { starts.add(start); assertTrue(start <= System.nanoTime()); }
                        harness.sample(100);
                    }
                };
                new JLBH(options(task).throughput(throughput).accountForCoordinatedOmission(coordinated),
                        new PrintStream(new ByteArrayOutputStream()), null).start();
                assertEquals(20, starts.size());
                for (int i = 1; i < starts.size(); i++) assertTrue(starts.get(i) > starts.get(i - 1));
            }
        }
    }

    private JLBHOptions options(JLBHTask task) {
        JLBHOptions options = new JLBHOptions().warmUpIterations(1).iterations(20).runs(1)
                .throughput(400).accountForCoordinatedOmission(false).recordOSJitter(false).jlbhTask(task);
        options.acquireLock = () -> null;
        return options;
    }

    @Test
    void exactPacingPreservesDistributedIntervalsAndStartsANewWindow() {
        final List<Long> starts = new ArrayList<>();
        final long[] intervals = {100_000, 300_000, 200_000};
        final int[] draws = {0};
        JLBHTask task = new JLBHTask() {
            JLBH harness;
            boolean warmed;
            public void init(JLBH jlbh) { harness = jlbh; }
            public void warmedUp() { warmed = true; }
            public void run(long due) {
                if (warmed) {
                    starts.add(due);
                    if (starts.size() == 2)
                        pausePastDeadline();
                }
                harness.sample(100);
            }
            public void runComplete() {
                if (starts.size() == 4)
                    pausePastDeadline();
            }
        };
        JLBHOptions opts = options(task).runs(2).iterations(4)
                .accountForCoordinatedOmission(true).exactPacing(true)
                .latencyDistributor(ignored -> intervals[draws[0]++ % intervals.length]);
        new JLBH(opts, new PrintStream(new ByteArrayOutputStream()), null).start();
        assertEquals(8, starts.size());
        assertEquals(6, draws[0]);
        for (int window : new int[]{0, 4}) {
            for (int i = 0; i < intervals.length; i++)
                assertEquals(intervals[i], starts.get(window + i + 1) - starts.get(window + i));
        }
        assertTrue(starts.get(4) > starts.get(3) + intervals[0]);
    }

    private static void pausePastDeadline() {
        long deadline = System.nanoTime() + 4_000_000;
        long remaining;
        while ((remaining = deadline - System.nanoTime()) > 0)
            LockSupport.parkNanos(remaining);
    }

    @Test
    void exactPacingDefaultsOffAndCanBeDisabled() {
        JLBHOptions opts = options(new NothingBenchmark());
        assertFalse(opts.exactPacing);
        opts.exactPacing(true).exactPacing(false);
        new JLBH(opts, new PrintStream(new ByteArrayOutputStream()), null).start();
    }

    @Test
    void exactPacingRejectsIncompatibleModesBeforeStarting() {
        JLBHOptions opts = options(new NothingBenchmark()).exactPacing(true);
        JLBH benchmark = new JLBH(opts);
        assertThrows(IllegalArgumentException.class, benchmark::start);
        opts.accountForCoordinatedOmission(true);
        assertThrows(IllegalArgumentException.class, () -> benchmark.eventLoopHandler(null));
    }

    @Test
    void nonCoordinatedSlowRateWaitsUntilEachDeadline() {
        List<Long> timestamps = new ArrayList<>();
        JLBHTask task = new JLBHTask() {
            JLBH harness;
            boolean warmed;
            public void init(JLBH jlbh) { harness = jlbh; }
            @Override
            public void warmedUp() { warmed = true; }
            public void run(long start) {
                if (warmed) timestamps.add(start);
                harness.sample(100);
            }
        };
        new JLBH(options(task), new PrintStream(new ByteArrayOutputStream()), null).start();
        assertEquals(20, timestamps.size());
        for (int i = 1; i < timestamps.size(); i++)
            assertTrue(timestamps.get(i) - timestamps.get(i - 1) >= 2_500_000,
                    "task began before its 2.5 ms interval elapsed");
    }

    @Test
    void failingResultConsumerStillStopsJitterMonitor() throws Exception {
        JLBHTask task = new JLBHTask() {
            JLBH harness;
            public void init(JLBH jlbh) { harness = jlbh; }
            public void run(long start) { harness.sample(100); }
        };
        IllegalStateException failure = new IllegalStateException("consumer failed");
        JLBH harness = new JLBH(options(task).recordOSJitter(true),
                new PrintStream(new ByteArrayOutputStream()), result -> { throw failure; });
        Field field = JLBH.class.getDeclaredField("osJitterMonitor");
        field.setAccessible(true);
        Thread monitor = (Thread) field.get(harness);
        try {
            assertSame(failure, assertThrows(IllegalStateException.class, harness::start));
            monitor.join(2000);
            assertFalse(monitor.isAlive(), "failed reporting left jitter thread in " + java.util.Arrays.toString(monitor.getStackTrace()));
        } finally {
            Method terminate = monitor.getClass().getDeclaredMethod("terminate");
            terminate.setAccessible(true);
            terminate.invoke(monitor);
            monitor.join(2000);
        }
    }
}
