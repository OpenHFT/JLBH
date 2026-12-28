/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.jlbh;

import net.openhft.chronicle.threads.MediumEventLoop;
import net.openhft.chronicle.threads.Pauser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class EventLoopLifecycleAndLeaseIntegrationTest {

    /** Separate child JVM verifier proving cross-process fcntl lock release on the exact lock file. */
    public static final class ChildLockProbe {
        public static void main(String[] args) {
            Path lockFile = Paths.get(args[0]);
            try (JLBHHostLock lease = JLBHHostLock.acquire(lockFile, "child-probe", 0L, 1_000L, System.err)) {
                if (lease.isReleased())
                    System.exit(2);
            }
        }
    }

    private static void assertChildJvmCanImmediatelyAcquireLock(Path lockFile) throws Exception {
        String javaBin = Paths.get(System.getProperty("java.home"), "bin", "java").toString();
        List<String> cmd = new ArrayList<>();
        cmd.add(javaBin);
        cmd.add("-cp");
        cmd.add(System.getProperty("java.class.path"));
        cmd.add(ChildLockProbe.class.getName());
        cmd.add(lockFile.toAbsolutePath().toString());
        Process proc = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        try {
            assertTrue(proc.waitFor(5, TimeUnit.SECONDS), "Child lock probe timed out");
            assertEquals(0, proc.exitValue(), "Child JVM failed to immediately acquire released JLBHHostLock");
        } finally {
            if (proc.isAlive())
                proc.destroyForcibly();
        }
    }

    private static void assertAllThreeResourcesCleanedUp(JLBH jlbh, Path lockFile) throws Exception {
        Field leaseField = JLBH.class.getDeclaredField("hostLease");
        leaseField.setAccessible(true);
        assertNull(leaseField.get(jlbh), "hostLease must be null after cleanup");

        Field checkerField = JLBH.class.getDeclaredField("sampleTimeoutChecker");
        checkerField.setAccessible(true);
        assertNull(checkerField.get(jlbh), "sampleTimeoutChecker must be null after cleanup");

        Field monitorField = JLBH.class.getDeclaredField("osJitterMonitor");
        monitorField.setAccessible(true);
        Thread monitor = (Thread) monitorField.get(jlbh);
        assertNotNull(monitor);
        monitor.join(TimeUnit.SECONDS.toMillis(2));
        assertFalse(monitor.isAlive(), "osJitterMonitor must not remain alive after cleanup");

        assertChildJvmCanImmediatelyAcquireLock(lockFile);
    }

    @Test
    void normalCompletionOnOpenEventLoopReleasesLeaseTimeoutAndJitterWhileLoopStaysOpen(@TempDir Path tempDir) throws Exception {
        Path lockFile = tempDir.resolve("normal-open-loop.lock");
        String prevFile = System.setProperty(JLBHHostLock.FILE_PROPERTY, lockFile.toString());
        try {
            CountDownLatch completedLatch = new CountDownLatch(1);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            JLBH jlbh = new JLBH(new JLBHOptions()
                    .warmUpIterations(20)
                    .iterations(30)
                    .runs(2)
                    .throughput(20_000)
                    .timeout(2_000)
                    .hostLock(true)
                    .hostLockTimeoutMillis(1_000)
                    .accountForCoordinatedOmission(true)
                    .jlbhTask(new JLBHTask() {
                        private JLBH lbh;
                        @Override public void init(JLBH lbh) { this.lbh = lbh; }
                        @Override public void run(long startTimeNS) { lbh.sampleNanos(System.nanoTime() - startTimeNS); }
                        @Override public void complete() { completedLatch.countDown(); }
                    }), new PrintStream(out), res -> {});

            AtomicInteger backgroundTicks = new AtomicInteger();
            try (MediumEventLoop loop = new MediumEventLoop(null, "jlbh-open-loop", Pauser.millis(1), true, "none")) {
                loop.addHandler(() -> {
                    backgroundTicks.incrementAndGet();
                    return false;
                });
                loop.start();
                jlbh.eventLoopHandler(loop);
                assertTrue(completedLatch.await(5, TimeUnit.SECONDS), "Benchmark must complete on EventLoop");

                // EventLoop is STILL OPEN: verify all 3 JLBH resources are already cleaned up & lock re-acquirable!
                assertFalse(loop.isStopped(), "External EventLoop must still be open");
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                Field leaseField = JLBH.class.getDeclaredField("hostLease");
                leaseField.setAccessible(true);
                while (leaseField.get(jlbh) != null && System.nanoTime() < deadline) {
                    Thread.sleep(10);
                }
                assertAllThreeResourcesCleanedUp(jlbh, lockFile);

                int before = backgroundTicks.get();
                long tickDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (backgroundTicks.get() <= before && System.nanoTime() < tickDeadline) {
                    Thread.sleep(5);
                }
                assertTrue(backgroundTicks.get() > before, "Open EventLoop must continue servicing sibling handlers");
            }
        } finally {
            restore(JLBHHostLock.FILE_PROPERTY, prevFile);
        }
    }

    @Test
    void earlyEventLoopStopDuringWarmupAndDuringMeasurementCleansUpAllResources(@TempDir Path tempDir) throws Exception {
        Path warmupLock = tempDir.resolve("early-stop-warmup.lock");
        Path measureLock = tempDir.resolve("early-stop-measure.lock");
        String prevFile = System.getProperty(JLBHHostLock.FILE_PROPERTY);
        try {
            // 1. Early loop.stop() during warm-up
            System.setProperty(JLBHHostLock.FILE_PROPERTY, warmupLock.toString());
            CountDownLatch enteredWarmup = new CountDownLatch(1);
            JLBH warmupJlbh = new JLBH(new JLBHOptions()
                    .warmUpIterations(500)
                    .iterations(100)
                    .runs(1)
                    .throughput(10_000)
                    .timeout(5_000)
                    .hostLock(true)
                    .hostLockTimeoutMillis(1_000)
                    .accountForCoordinatedOmission(true)
                    .jlbhTask(new JLBHTask() {
                        @Override public void init(JLBH lbh) { }
                        @Override public void run(long startTimeNS) {
                            enteredWarmup.countDown();
                            /* never completes warmup samples */
                        }
                    }), new PrintStream(new ByteArrayOutputStream()), null);

            ExecutorService exec = Executors.newSingleThreadExecutor();
            try (MediumEventLoop loop1 = new MediumEventLoop(null, "jlbh-early-stop-warmup", Pauser.millis(1), true, "none")) {
                loop1.start();
                Future<Throwable> f = exec.submit(() -> {
                    try {
                        warmupJlbh.eventLoopHandler(loop1);
                        return null;
                    } catch (Throwable t) {
                        return t;
                    }
                });
                assertTrue(enteredWarmup.await(3, TimeUnit.SECONDS), "Must enter warmup handler");
                loop1.stop();
                Throwable thrown = f.get(3, TimeUnit.SECONDS);
                assertTrue(thrown instanceof IllegalStateException, "Expected IllegalStateException on warmup loop stop, got: " + thrown);
                assertAllThreeResourcesCleanedUp(warmupJlbh, warmupLock);
            } finally {
                exec.shutdownNow();
            }

            // 2. Early loop.close() mid-measurement
            System.setProperty(JLBHHostLock.FILE_PROPERTY, measureLock.toString());
            CountDownLatch enteredMeasuredRun = new CountDownLatch(1);
            AtomicBoolean warmupDone = new AtomicBoolean(false);
            JLBH measureJlbh = new JLBH(new JLBHOptions()
                    .warmUpIterations(10)
                    .iterations(100_000)
                    .runs(2)
                    .throughput(2_000)
                    .timeout(10_000)
                    .hostLock(true)
                    .hostLockTimeoutMillis(1_000)
                    .accountForCoordinatedOmission(true)
                    .jlbhTask(new JLBHTask() {
                        private JLBH lbh;
                        @Override public void init(JLBH lbh) { this.lbh = lbh; }
                        @Override public void warmedUp() { warmupDone.set(true); }
                        @Override public void run(long startTimeNS) {
                            lbh.sampleNanos(System.nanoTime() - startTimeNS);
                            if (warmupDone.get())
                                enteredMeasuredRun.countDown();
                        }
                    }), new PrintStream(new ByteArrayOutputStream()), null);

            MediumEventLoop loop2 = new MediumEventLoop(null, "jlbh-early-stop-measure", Pauser.millis(1), true, "none");
            loop2.start();
            measureJlbh.eventLoopHandler(loop2);
            assertTrue(enteredMeasuredRun.await(5, TimeUnit.SECONDS), "Must enter measured run");
            loop2.close();
            assertAllThreeResourcesCleanedUp(measureJlbh, measureLock);
        } finally {
            restore(JLBHHostLock.FILE_PROPERTY, prevFile);
        }
    }

    @Test
    void transientTaskExceptionOnEventLoopKeepsMonitorAndLeaseActiveUntilCompletion(@TempDir Path tempDir) throws Exception {
        Path lockFile = tempDir.resolve("retried-task.lock");
        String prevFile = System.setProperty(JLBHHostLock.FILE_PROPERTY, lockFile.toString());
        try {
            AtomicBoolean warmupDone = new AtomicBoolean(false);
            AtomicBoolean threwOnce = new AtomicBoolean(false);
            CountDownLatch threwLatch = new CountDownLatch(1);
            CountDownLatch resumeAfterInspect = new CountDownLatch(1);
            CountDownLatch completedLatch = new CountDownLatch(1);

            JLBH jlbh = new JLBH(new JLBHOptions()
                    .warmUpIterations(10)
                    .iterations(25)
                    .runs(1)
                    .throughput(10_000)
                    .timeout(5_000)
                    .hostLock(true)
                    .hostLockTimeoutMillis(1_000)
                    .accountForCoordinatedOmission(true)
                    .jlbhTask(new JLBHTask() {
                        private JLBH lbh;
                        @Override public void init(JLBH lbh) { this.lbh = lbh; }
                        @Override public void warmedUp() { warmupDone.set(true); }
                        @Override public void run(long startTimeNS) {
                            if (warmupDone.get() && threwOnce.compareAndSet(false, true)) {
                                threwLatch.countDown();
                                throw new IllegalStateException("transient-task-glitch");
                            }
                            if (warmupDone.get()) {
                                try {
                                    resumeAfterInspect.await(2, TimeUnit.SECONDS);
                                } catch (InterruptedException ie) {
                                    Thread.currentThread().interrupt();
                                }
                            }
                            lbh.sampleNanos(System.nanoTime() - startTimeNS);
                        }
                        @Override public void complete() { completedLatch.countDown(); }
                    }), new PrintStream(new ByteArrayOutputStream()), null);

            try (MediumEventLoop loop = new MediumEventLoop(null, "jlbh-retry-task", Pauser.millis(1), true, "none")) {
                loop.start();
                jlbh.eventLoopHandler(loop);
                assertTrue(threwLatch.await(3, TimeUnit.SECONDS));

                // While benchmark is still in progress after transient failure, jitter monitor & lease MUST remain active!
                Field monitorField = JLBH.class.getDeclaredField("osJitterMonitor");
                monitorField.setAccessible(true);
                Thread monitor = (Thread) monitorField.get(jlbh);
                assertTrue(monitor.isAlive(), "osJitterMonitor must stay alive across retried transient task exception");

                Field leaseField = JLBH.class.getDeclaredField("hostLease");
                leaseField.setAccessible(true);
                assertNotNull(leaseField.get(jlbh), "hostLease must remain held until handler actually finishes");

                resumeAfterInspect.countDown();
                assertTrue(completedLatch.await(5, TimeUnit.SECONDS));
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (leaseField.get(jlbh) != null && System.nanoTime() < deadline) {
                    Thread.sleep(10);
                }
                assertAllThreeResourcesCleanedUp(jlbh, lockFile);
            }
        } finally {
            restore(JLBHHostLock.FILE_PROPERTY, prevFile);
        }
    }

    @Test
    void faultInjectedCleanupAndResultConsumerExceptionsNeverSkipRemainingCleanupsOrRunExtraRun(@TempDir Path tempDir) throws Exception {
        // Part A: Throwing resultConsumer inside endOfAllRuns() must still clean up all 3 resources AND not run runs+1
        Path lockFileA = tempDir.resolve("fault-consumer.lock");
        String prevFile = System.setProperty(JLBHHostLock.FILE_PROPERTY, lockFileA.toString());
        try {
            AtomicInteger runCompletes = new AtomicInteger();
            CountDownLatch consumerThrew = new CountDownLatch(1);
            JLBH jlbhA = new JLBH(new JLBHOptions()
                    .warmUpIterations(10)
                    .iterations(20)
                    .runs(1)
                    .throughput(20_000)
                    .timeout(3_000)
                    .hostLock(true)
                    .hostLockTimeoutMillis(1_000)
                    .accountForCoordinatedOmission(true)
                    .jlbhTask(new JLBHTask() {
                        private JLBH lbh;
                        @Override public void init(JLBH lbh) { this.lbh = lbh; }
                        @Override public void run(long startTimeNS) { lbh.sampleNanos(System.nanoTime() - startTimeNS); }
                        @Override public void runComplete() { runCompletes.incrementAndGet(); }
                    }), new PrintStream(new ByteArrayOutputStream()), result -> {
                        consumerThrew.countDown();
                        throw new RuntimeException("injected-result-consumer-boom");
                    });

            try (MediumEventLoop loop = new MediumEventLoop(null, "jlbh-fault-consumer", Pauser.millis(1), true, "none")) {
                loop.start();
                jlbhA.eventLoopHandler(loop);
                assertTrue(consumerThrew.await(5, TimeUnit.SECONDS));
                Thread.sleep(100); // allow subsequent loop ticks to confirm completed=true removes handler without extra run
                assertEquals(1, runCompletes.get(), "Must not execute an extra run after resultConsumer throws");
                assertAllThreeResourcesCleanedUp(jlbhA, lockFileA);
            }

            // Part B: Direct fault-injected exception in step 1 (stopTimeoutChecker) AND step 3 (fileLock.release)
            // proving cleanupEventLoopResources() isolates all 3 steps and chains suppressed exceptions!
            Path lockFileB = tempDir.resolve("fault-cleanup-steps.lock");
            System.setProperty(JLBHHostLock.FILE_PROPERTY, lockFileB.toString());
            JLBH jlbhB = new JLBH(new JLBHOptions()
                    .warmUpIterations(10)
                    .iterations(10)
                    .runs(1)
                    .throughput(10_000)
                    .timeout(5_000)
                    .hostLock(true)
                    .hostLockTimeoutMillis(1_000)
                    .accountForCoordinatedOmission(true)
                    .jlbhTask(new JLBHTask() {
                        @Override public void init(JLBH lbh) { }
                        @Override public void run(long startTimeNS) { }
                    }), new PrintStream(new ByteArrayOutputStream()), null);

            Method acquireM = JLBH.class.getDeclaredMethod("acquireHostLeaseIfEnabled");
            acquireM.setAccessible(true);
            acquireM.invoke(jlbhB);

            Method initJitterM = JLBH.class.getDeclaredMethod("initStartOSJitterMonitor", AffinityReport.Source.class);
            initJitterM.setAccessible(true);
            initJitterM.invoke(jlbhB, AffinityReport.Source.REGISTERING);

            // Inject a Thread subclass into sampleTimeoutChecker whose interrupt() throws RuntimeException
            Field checkerField = JLBH.class.getDeclaredField("sampleTimeoutChecker");
            checkerField.setAccessible(true);
            Thread throwingChecker = new Thread("throwing-timeout-checker") {
                @Override
                public void interrupt() {
                    super.interrupt();
                    throw new RuntimeException("injected-checker-interrupt-boom");
                }
            };
            checkerField.set(jlbhB, throwingChecker);

            // Also wrap JLBHHostLock.fileLock with a FileLock whose release() throws RuntimeException while closing real lock first
            Field leaseField = JLBH.class.getDeclaredField("hostLease");
            leaseField.setAccessible(true);
            Object leaseObj = leaseField.get(jlbhB);
            Field fileLockField = JLBHHostLock.class.getDeclaredField("fileLock");
            fileLockField.setAccessible(true);
            FileLock realLock = (FileLock) fileLockField.get(leaseObj);
            FileLock throwingLock = new FileLock((FileChannel) realLock.acquiredBy(), realLock.position(), realLock.size(), realLock.isShared()) {
                @Override public boolean isValid() { return realLock.isValid(); }
                @Override public void release() throws IOException {
                    realLock.release();
                    throw new RuntimeException("injected-filelock-release-boom");
                }
            };
            fileLockField.set(leaseObj, throwingLock);

            Method cleanupM = JLBH.class.getDeclaredMethod("cleanupEventLoopResources");
            cleanupM.setAccessible(true);
            Throwable unwrapped = assertThrows(RuntimeException.class, () -> {
                try {
                    cleanupM.invoke(jlbhB);
                } catch (java.lang.reflect.InvocationTargetException ite) {
                    throw ite.getTargetException();
                }
            });
            assertEquals("injected-checker-interrupt-boom", unwrapped.getMessage());
            assertEquals(1, unwrapped.getSuppressed().length, "Second cleanup exception must be preserved as suppressed");
            assertEquals("injected-filelock-release-boom", unwrapped.getSuppressed()[0].getMessage());

            // Even though BOTH step 1 and step 3 threw RuntimeExceptions, all 3 resources MUST be cleaned up!
            assertAllThreeResourcesCleanedUp(jlbhB, lockFileB);
        } finally {
            restore(JLBHHostLock.FILE_PROPERTY, prevFile);
        }
    }

    private static void restore(String key, String value) {
        if (value == null) System.clearProperty(key);
        else System.setProperty(key, value);
    }
}
