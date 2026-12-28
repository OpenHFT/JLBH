/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.jlbh;

import net.openhft.chronicle.threads.MediumEventLoop;
import net.openhft.chronicle.threads.Pauser;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class JLBHSchedulingIntervalsTest {

    @Test
    void eventLoopAppliesDistributorWithinRunsAndRedrawsOnRestartMatchingSyncMode() throws InterruptedException {
        AtomicInteger eventDraws = new AtomicInteger();
        RecordingTask eventTask = new RecordingTask(eventDraws);
        JLBHOptions eventOptions = new JLBHOptions()
                .jlbhTask(eventTask)
                .recordOSJitter(false)
                .warmUpIterations(1)
                .iterations(4)
                .runs(2)
                .timeout(0)
                .pauseAfterWarmupMS(0)
                .throughput(1_000_000)
                .latencyDistributor(mean -> 100L + eventDraws.incrementAndGet());
        eventTask.benchmark = new JLBH(eventOptions, silentOut(), null);
        try (MediumEventLoop loop = new MediumEventLoop(null, "jlbh-sched-test", Pauser.millis(1), true, "none")) {
            loop.start();
            eventTask.benchmark.eventLoopHandler(loop);
            assertTrue(eventTask.complete.await(10, TimeUnit.SECONDS), "event-loop benchmark did not finish");
        }

        // Synchronous control with the exact same configuration
        AtomicInteger syncDraws = new AtomicInteger();
        RecordingTask syncTask = new RecordingTask(syncDraws);
        JLBHOptions syncOptions = new JLBHOptions()
                .jlbhTask(syncTask)
                .recordOSJitter(false)
                .warmUpIterations(1)
                .iterations(4)
                .runs(2)
                .timeout(0)
                .pauseAfterWarmupMS(0)
                .throughput(1_000_000)
                .latencyDistributor(mean -> 100L + syncDraws.incrementAndGet());
        syncTask.benchmark = new JLBH(syncOptions, silentOut(), null);
        syncTask.benchmark.start();

        assertEquals(2, eventTask.runs.size());
        assertEquals(7, syncDraws.get(), "sync mode should take 7 draws for 2 runs of 4 tasks");
        assertEquals(syncDraws.get(), eventDraws.get(), "event-loop mode should match sync mode total draw count");
        assertEquals(syncTask.drawsBeforeRunStart, eventTask.drawsBeforeRunStart,
                "event-loop restart must redraw the first interval just like synchronous mode");
        assertEquals(Arrays.asList(0, 4), eventTask.drawsBeforeRunStart);

        // Within run 0: draws 1, 2, 3 -> gaps 101, 102, 103
        assertEquals(Arrays.asList(101L, 102L, 103L), gaps(eventTask.runs.get(0)));
        // Restart draws 4 (104 ns) before run 1 task 0; within run 1: draws 5, 6, 7 -> gaps 105, 106, 107
        assertEquals(Arrays.asList(105L, 106L, 107L), gaps(eventTask.runs.get(1)));
    }

    @Test
    void randomEnforces1000NsMinimumAndDeterministicBoundary() {
        assertEquals(1_000L, LatencyDistributors.RANDOM.apply(1_000L));
        assertThrows(IllegalArgumentException.class, () -> LatencyDistributors.RANDOM.apply(999L));
        assertThrows(IllegalArgumentException.class, () -> LatencyDistributors.RANDOM.apply(0L));
        assertThrows(IllegalArgumentException.class, () -> LatencyDistributors.RANDOM.apply(-100L));
        assertThrows(IllegalArgumentException.class,
                () -> LatencyDistributors.RANDOM.apply(Long.MAX_VALUE / 2 + 501L));

        for (int i = 0; i < 500; i++) {
            long value = LatencyDistributors.RANDOM.apply(5_000L);
            assertTrue(value >= 1_000L && value < 9_000L, "out-of-range RANDOM value: " + value);
        }

        JLBHOptions tooFast = new JLBHOptions()
                .jlbhTask(new NoopTask())
                .throughput(2_000_000)
                .latencyDistributor(LatencyDistributors.RANDOM);
        assertThrows(IllegalArgumentException.class, () -> new JLBH(tooFast, silentOut(), null));
    }

    @Test
    void random2Enforces1000NsMinimumAndEliminatesNegativeIntervals() {
        assertEquals(1_000L, LatencyDistributors.RANDOM2.apply(1_000L));
        assertThrows(IllegalArgumentException.class, () -> LatencyDistributors.RANDOM2.apply(999L));
        assertThrows(IllegalArgumentException.class, () -> LatencyDistributors.RANDOM2.apply(100L));
        assertThrows(IllegalArgumentException.class, () -> LatencyDistributors.RANDOM2.apply(0L));
        assertThrows(IllegalArgumentException.class, () -> LatencyDistributors.RANDOM2.apply(-100L));
        assertThrows(IllegalArgumentException.class,
                () -> LatencyDistributors.RANDOM2.apply(Long.MAX_VALUE / 4 + 1_001L));

        for (int i = 0; i < 500; i++) {
            long value = LatencyDistributors.RANDOM2.apply(5_000L);
            assertTrue(value >= 1_000L, "RANDOM2 returned interval below 1000 ns: " + value);
        }

        JLBHOptions tooFast = new JLBHOptions()
                .jlbhTask(new NoopTask())
                .throughput(2_000_000)
                .latencyDistributor(LatencyDistributors.RANDOM2);
        assertThrows(IllegalArgumentException.class, () -> new JLBH(tooFast, silentOut(), null));
    }

    private static List<Long> gaps(List<Long> timestamps) {
        List<Long> out = new ArrayList<>();
        for (int i = 1; i < timestamps.size(); i++)
            out.add(timestamps.get(i) - timestamps.get(i - 1));
        return out;
    }

    private static PrintStream silentOut() {
        return new PrintStream(new ByteArrayOutputStream());
    }

    private static final class NoopTask implements JLBHTask {
        private JLBH jlbh;

        @Override
        public void init(JLBH jlbh) {
            this.jlbh = jlbh;
        }

        @Override
        public void run(long startTimeNS) {
            jlbh.sample(1L);
        }
    }

    private static final class RecordingTask implements JLBHTask {
        final CountDownLatch complete = new CountDownLatch(1);
        final List<List<Long>> runs = new ArrayList<>();
        final List<Integer> drawsBeforeRunStart = new ArrayList<>();
        final AtomicInteger drawCounter;
        List<Long> arrivals;
        JLBH benchmark;

        RecordingTask(AtomicInteger drawCounter) {
            this.drawCounter = drawCounter;
        }

        @Override
        public void init(JLBH jlbh) {
            this.benchmark = jlbh;
        }

        @Override
        public void warmedUp() {
            this.arrivals = new ArrayList<>();
        }

        @Override
        public void run(long startTimeNS) {
            if (arrivals != null) {
                if (arrivals.isEmpty())
                    drawsBeforeRunStart.add(drawCounter.get());
                arrivals.add(startTimeNS);
            }
            benchmark.sample(1L);
        }

        @Override
        public void runComplete() {
            runs.add(arrivals);
            arrivals = new ArrayList<>();
        }

        @Override
        public void complete() {
            complete.countDown();
        }
    }
}
