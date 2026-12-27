/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.jlbh;

import net.openhft.chronicle.core.threads.EventHandler;
import net.openhft.chronicle.core.threads.EventLoop;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.channels.FileLock;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class EventLoopWarmupFailureCleanupTest {
    @Test
    void failedEventLoopWarmupReleasesBothHostLeaseAndOsJitterMonitor(@TempDir Path tempDir) throws Exception {
        Path lockFile = tempDir.resolve("jlbh-host.lock");
        String prevLock = System.setProperty("jlbh.hostLock", "true");
        String prevFile = System.setProperty("jlbh.hostLock.file", lockFile.toString());
        String prevTimeout = System.setProperty("jlbh.hostLock.timeoutSecs", "2");
        try {
            JLBH jlbh = new JLBH(new JLBHOptions()
                    .warmUpIterations(500)
                    .iterations(500)
                    .runs(1)
                    .throughput(10_000)
                    .timeout(500)
                    .accountForCoordinatedOmission(true)
                    .jlbhTask(new JLBHTask() {
                        private JLBH lbh;
                        @Override public void init(JLBH lbh) { this.lbh = lbh; }
                        @Override public void run(long startTimeNS) { lbh.sampleNanos(System.nanoTime() - startTimeNS); }
                    }));

            EventLoop rejectingLoop = new EventLoop() {
                @Override public String name() { return "rejecting-loop"; }
                @Override public void addHandler(EventHandler handler) {
                    throw new IllegalStateException("loop rejecting warmup handler");
                }
                @Override public void start() { }
                @Override public void unpause() { }
                @Override public void stop() { }
                @Override public boolean isAlive() { return false; }
                @Override public boolean isStopped() { return true; }
                @Override public boolean isClosed() { return true; }
                @Override public void close() { }
            };

            IllegalStateException ex = assertThrows(IllegalStateException.class, () -> jlbh.eventLoopHandler(rejectingLoop));
            assertEquals("loop rejecting warmup handler", ex.getMessage());

            Field leaseField = JLBH.class.getDeclaredField("hostLease");
            leaseField.setAccessible(true);
            assertNull(leaseField.get(jlbh), "hostLease must be cleared on warmup failure");

            Field monitorField = JLBH.class.getDeclaredField("osJitterMonitor");
            monitorField.setAccessible(true);
            Thread monitor = (Thread) monitorField.get(jlbh);
            assertNotNull(monitor);
            monitor.join(TimeUnit.SECONDS.toMillis(2));
            assertFalse(monitor.isAlive(), "osJitterMonitor thread leaked alive after eventLoopHandler failure!");
        } finally {
            restore("jlbh.hostLock", prevLock);
            restore("jlbh.hostLock.file", prevFile);
            restore("jlbh.hostLock.timeoutSecs", prevTimeout);
        }
    }

    private static void restore(String key, String value) {
        if (value == null) System.clearProperty(key);
        else System.setProperty(key, value);
    }

    @Test
    void primaryWarmupExceptionPreservedWithCleanupFailureSuppressed(@TempDir Path tempDir) throws Exception {
        Path lockFile = tempDir.resolve("jlbh-host-suppressed.lock");
        String prevLock = System.setProperty("jlbh.hostLock", "true");
        String prevFile = System.setProperty("jlbh.hostLock.file", lockFile.toString());
        String prevTimeout = System.setProperty("jlbh.hostLock.timeoutSecs", "2");
        FileLock[] realLockHolder = new FileLock[1];
        try {
            JLBH jlbh = new JLBH(new JLBHOptions()
                    .warmUpIterations(500)
                    .iterations(500)
                    .runs(1)
                    .throughput(10_000)
                    .timeout(500)
                    .accountForCoordinatedOmission(true)
                    .jlbhTask(new JLBHTask() {
                        private JLBH lbh;
                        @Override public void init(JLBH lbh) { this.lbh = lbh; }
                        @Override public void run(long startTimeNS) { lbh.sampleNanos(System.nanoTime() - startTimeNS); }
                    }));

            EventLoop failingLoop = new EventLoop() {
                @Override public String name() { return "failing-loop"; }
                @Override public void addHandler(EventHandler handler) {
                    try {
                        Field leaseField = JLBH.class.getDeclaredField("hostLease");
                        leaseField.setAccessible(true);
                        Object lease = leaseField.get(jlbh);
                        Field flField = lease.getClass().getDeclaredField("fileLock");
                        flField.setAccessible(true);
                        FileLock realLock = (FileLock) flField.get(lease);
                        realLockHolder[0] = realLock;
                        FileLock throwingLock = new FileLock(realLock.channel(), realLock.position(), realLock.size(), realLock.isShared()) {
                            @Override public boolean isValid() { return realLock.isValid(); }
                            @Override public void release() throws IOException {
                                throw new IllegalStateException("lease-cleanup-failure");
                            }
                        };
                        flField.set(lease, throwingLock);
                    } catch (ReflectiveOperationException e) {
                        throw new AssertionError(e);
                    }
                    throw new IllegalStateException("loop rejecting warmup handler");
                }
                @Override public void start() { }
                @Override public void unpause() { }
                @Override public void stop() { }
                @Override public boolean isAlive() { return false; }
                @Override public boolean isStopped() { return true; }
                @Override public boolean isClosed() { return true; }
                @Override public void close() { }
            };

            IllegalStateException ex = assertThrows(IllegalStateException.class, () -> jlbh.eventLoopHandler(failingLoop));
            assertEquals("loop rejecting warmup handler", ex.getMessage(),
                    "cleanup failure must NOT mask primary warmup exception");
            assertEquals(1, ex.getSuppressed().length, "expected cleanup failure attached as suppressed");
            assertEquals("lease-cleanup-failure", ex.getSuppressed()[0].getMessage());

            Field monitorField = JLBH.class.getDeclaredField("osJitterMonitor");
            monitorField.setAccessible(true);
            Thread monitor = (Thread) monitorField.get(jlbh);
            monitor.join(TimeUnit.SECONDS.toMillis(2));
            assertFalse(monitor.isAlive(), "osJitterMonitor thread leaked alive!");
        } finally {
            if (realLockHolder[0] != null) {
                try { realLockHolder[0].release(); } catch (IOException ignored) { }
            }
            restore("jlbh.hostLock", prevLock);
            restore("jlbh.hostLock.file", prevFile);
            restore("jlbh.hostLock.timeoutSecs", prevTimeout);
        }
    }
}
