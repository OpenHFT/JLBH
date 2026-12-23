/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.jlbh;
import net.openhft.chronicle.core.Jvm;
import net.openhft.chronicle.threads.MediumEventLoop;
import net.openhft.chronicle.threads.Pauser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

class LeaseInterruptProbeTest {
    @Test
    @Timeout(15)
    void interruptedCallerLetsOtherLoopUsersContinueAndReleasesLease(@TempDir Path dir) throws Exception {
        Path lease = dir.resolve("test.lock");
        String previous = System.setProperty(JLBHHostLock.FILE_PROPERTY, lease.toString());
        AtomicInteger issued = new AtomicInteger(), interruptions = new AtomicInteger();
        CountDownLatch started = new CountDownLatch(1);
        try (MediumEventLoop loop = new MediumEventLoop(null, "interrupt-lease", Pauser.millis(1), true, "none");
             PrintStream log = new PrintStream(new OutputStream() { public void write(int b) { } })) {
            loop.addHandler(() -> {
                if (Thread.currentThread().isInterrupted()) interruptions.incrementAndGet();
                return false;
            });
            loop.start();
            JLBH jlbh = new JLBH(new JLBHOptions().hostLock(true).hostLockTimeoutMillis(0)
                    .warmUpIterations(1_000_000).throughput(10_000).recordOSJitter(false)
                    .iterations(50).runs(1).jlbhTask(new JLBHTask() {
                        public void init(JLBH harness) { }
                        public void run(long start) {
                            issued.incrementAndGet();
                            started.countDown();
                            Jvm.pause(1);
                        }
                    }), log, null);
            FutureTask<Void> work = new FutureTask<>(() -> { jlbh.eventLoopHandler(loop); return null; });
            Thread t = new Thread(work, "lease-caller");
            t.setDaemon(true);
            t.start();
            assertTrue(started.await(3, TimeUnit.SECONDS));
            t.interrupt();
            t.join(1500);
            CountDownLatch alive = new CountDownLatch(2);
            loop.addHandler(() -> { alive.countDown(); return false; });
            assertTrue(alive.await(3, TimeUnit.SECONDS), "unrelated loop work stalled");
            int before = issued.get();
            Jvm.pause(120);
            boolean available;
            try (JLBHHostLock next = JLBHHostLock.acquire(lease, "new-run", 0, 100, log)) {
                available = !next.isReleased();
            } catch (IllegalStateException busy) {
                available = false;
            }
            System.out.println("callerAlive=" + t.isAlive() + " available=" + available
                    + " extraTasks=" + (issued.get() - before) + " loopInterrupts=" + interruptions.get());
            assertTrue(available, "lease retained after caller interruption");
            assertFalse(t.isAlive());
            assertTrue(assertThrows(ExecutionException.class, work::get).getCause() instanceof IllegalStateException);
            assertEquals(before, issued.get());
            assertEquals(0, interruptions.get());
        } finally {
            if (previous == null)
                System.clearProperty(JLBHHostLock.FILE_PROPERTY);
            else
                System.setProperty(JLBHHostLock.FILE_PROPERTY, previous);
        }
    }
}
