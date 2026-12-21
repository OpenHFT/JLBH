/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.jlbh;

import net.openhft.chronicle.threads.MediumEventLoop;
import net.openhft.chronicle.threads.Pauser;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.concurrent.*;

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
}
