/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.jlbh;

import net.openhft.chronicle.threads.MediumEventLoop;
import net.openhft.chronicle.threads.Pauser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class InFlightWarmupTest {
    @Test
    @Timeout(15)
    void interruptMustNotFreeLeaseInsideWarmupCallback(@TempDir Path dir) throws Exception {
        Path lease = dir.resolve("private.lock");
        String key = JLBHHostLock.FILE_PROPERTY;
        String old = System.setProperty(key, lease.toString());
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        CountDownLatch exited = new CountDownLatch(1);
        try (MediumEventLoop loop = new MediumEventLoop(null, "lease-test", Pauser.millis(1), true, "none")) {
            loop.start();
            JLBH jlbh = new JLBH(new JLBHOptions().hostLock(true).hostLockTimeoutMillis(0)
                    .warmUpIterations(2).recordOSJitter(false).iterations(10).runs(1)
                    .jlbhTask(new JLBHTask() {
                        public void init(JLBH harness) { }
                        public void run(long start) {
                            entered.countDown();
                            try {
                                finish.await(8, TimeUnit.SECONDS);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            } finally {
                                exited.countDown();
                            }
                        }
                    }));
            FutureTask<Void> work = new FutureTask<>(() -> { jlbh.eventLoopHandler(loop); return null; });
            Thread caller = new Thread(work, "lease-caller");
            caller.setDaemon(true);
            caller.start();
            boolean overlap = false;
            try {
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                assertThrows(IllegalStateException.class, () ->
                        JLBHHostLock.acquire(lease, "blocked", 0, 100, System.out));
                caller.interrupt();
                caller.join(1200);
                assertEquals(1, exited.getCount());
                try (JLBHHostLock next = JLBHHostLock.acquire(lease, "second-run", 0, 100, System.out)) {
                    overlap = !next.isReleased() && exited.getCount() == 1;
                } catch (IllegalStateException correct) {
                    // The lease still belongs to the active callback.
                }
                System.out.println("callerAlive=" + caller.isAlive() + " inWarmup=" + exited.getCount()
                        + " secondLeaseObtained=" + overlap);
            } finally {
                finish.countDown();
            }
            caller.join(2000);
            assertTrue(exited.await(2, TimeUnit.SECONDS));
            assertFalse(caller.isAlive());
            try (JLBHHostLock next = JLBHHostLock.acquire(lease, "after", 1500, 100, System.out)) {
                assertFalse(next.isReleased());
            }
            assertFalse(overlap, "Second owner obtained host lease while first callback was still executing");
        } finally {
            if (old == null) System.clearProperty(key);
            else System.setProperty(key, old);
        }
    }
}
