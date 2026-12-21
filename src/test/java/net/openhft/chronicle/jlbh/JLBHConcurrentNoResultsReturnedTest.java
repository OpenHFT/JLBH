/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.jlbh;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class JLBHConcurrentNoResultsReturnedTest {
    @Test
    void concurrentSampleDoesNotLoseNoResultsReturnedOrTimeoutCounters() throws Exception {
        final int threads = 4;
        final int perThread = 25_000;
        final long expected = (long) threads * perThread;

        JLBH jlbh = new JLBH(new JLBHOptions()
                .warmUpIterations((int) expected + 100)
                .iterations(100)
                .runs(1)
                .throughput(100_000)
                .timeout(1_000)
                .accountForCoordinatedOmission(true)
                .jlbhTask(new JLBHTask() {
                    @Override public void init(JLBH lbh) { }
                    @Override public void run(long startTimeNS) { }
                }));

        CyclicBarrier start = new CyclicBarrier(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CountDownLatch done = new CountDownLatch(threads);
            for (int t = 0; t < threads; t++) {
                pool.submit(() -> {
                    try {
                        start.await();
                        for (int i = 0; i < perThread; i++) {
                            jlbh.sample(1_000L);
                        }
                    } catch (Exception e) {
                        throw new RuntimeException(e);
                    } finally {
                        done.countDown();
                    }
                });
            }
            assertTrue(done.await(30, TimeUnit.SECONDS), "Timed out waiting for concurrent sample() calls");
        } finally {
            pool.shutdownNow();
        }

        Field rxField = JLBH.class.getDeclaredField("receivedWithTimeout");
        rxField.setAccessible(true);
        long received = ((AtomicLong) rxField.get(jlbh)).get();

        Field nrField = JLBH.class.getDeclaredField("noResultsReturned");
        nrField.setAccessible(true);
        Object nrVal = nrField.get(jlbh);
        long noResults = (nrVal instanceof AtomicLong) ? ((AtomicLong) nrVal).get() : nrField.getLong(jlbh);

        System.out.println("CORE96_SAMPLE_ATOMICITY receivedWithTimeout=" + received
                + " noResultsReturned=" + noResults
                + " lost=" + (expected - noResults)
                + " type=" + nrVal.getClass().getSimpleName());
        assertEquals(expected, received, "receivedWithTimeout must not lose increments");
        assertEquals(expected, noResults, "noResultsReturned must not lose increments under concurrent sample()!");
    }
}
