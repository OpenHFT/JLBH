/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.jlbh;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link JLBHOptions#iterations(long)} accepts more than {@code Integer.MAX_VALUE} iterations, so the run loop must
 * count them with a {@code long}. With an {@code int} counter the run never ends.
 * <p>
 * This takes about 40 seconds on its own (longer after other JLBH tests in the same JVM), so it only runs with
 * {@code -Djlbh.slowTests=true}. A {@code @Timeout} would interrupt the run, after which {@code endOfRun} waits for
 * samples that never come, so the task aborts the run itself at a deadline instead.
 */
@EnabledIfSystemProperty(named = "jlbh.slowTests", matches = "true")
class JLBHLongIterationsTest {

    private static final int WARM_UP = 1_000;
    private static final long ITERATIONS = Integer.MAX_VALUE + 1L;

    private static final long DEADLINE_NS = TimeUnit.MINUTES.toNanos(15);

    @Test
    void runWithMoreThanIntegerMaxValueIterationsEnds() {
        CountingTask task = new CountingTask();
        AtomicReference<JLBHResult> result = new AtomicReference<>();
        JLBH jlbh = new JLBH(new JLBHOptions()
                .warmUpIterations(WARM_UP)
                .iterations(ITERATIONS)
                .runs(1)
                .throughput(1_000_000_000)
                .accountForCoordinatedOmission(false)
                .recordOSJitter(false)
                .acquireLock(() -> null)
                .jlbhTask(task),
                new PrintStream(new ByteArrayOutputStream()), result::set);
        jlbh.start();

        assertFalse(task.timedOut, "run did not finish within the deadline, after " + task.calls + " calls");
        assertFalse(task.overran, "task.run called more than warm-up + iterations: the iteration counter wrapped");
        assertEquals(WARM_UP + ITERATIONS, task.calls);
        assertNotNull(result.get());
        assertEquals(1, result.get().endToEnd().eachRunSummary().size());
    }

    private static final class CountingTask implements JLBHTask {
        private final long deadline = System.nanoTime() + DEADLINE_NS;
        private JLBH jlbh;
        long calls;
        boolean overran;
        boolean timedOut;

        @Override
        public void init(JLBH jlbh) {
            this.jlbh = jlbh;
        }

        @Override
        public void run(long startTimeNS) {
            if (++calls > WARM_UP + ITERATIONS && !overran) {
                // stop instead of running forever
                overran = true;
                jlbh.abort();
            }
            if ((calls & ((1 << 24) - 1)) == 0 && !timedOut && System.nanoTime() > deadline) {
                timedOut = true;
                jlbh.abort();
            }
            // This latency counts each iteration while keeping it below the 100 ns histogram floor.
            jlbh.sample(1);
        }
    }
}
