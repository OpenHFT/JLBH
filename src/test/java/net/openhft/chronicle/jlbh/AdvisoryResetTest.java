/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.jlbh;

import net.openhft.chronicle.core.util.Histogram;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;

import static org.junit.jupiter.api.Assertions.*;

class AdvisoryResetTest {
    @Test
    void histogramAndAdvisoryStartFresh() {
        Histogram samples = new Histogram();
        for (int i = 0; i < 10000; i++)
            samples.sample(i < 9700 ? 100 : i < 9999 ? 900 : 1200);
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        PrintStream output = new PrintStream(buffer);
        TailLatencyAdvisory.report(samples, 1, output);
        String first = buffer.toString();
        assertTrue(first.contains("run=1 samples=10000 P99/P50="));
        assertTrue(first.contains("numerator=" + samples.percentile(0.99) + " ns"));
        assertTrue(first.contains("denominator=" + samples.percentile(0.5) + " ns"));
        assertEquals(first.indexOf("advisory:"), first.lastIndexOf("advisory:"));
        samples.reset();
        for (int i = 0; i < 10000; i++)
            samples.sample(250);
        TailLatencyAdvisory.report(samples, 2, output);
        assertEquals(first, buffer.toString());
        assertEquals(10000, samples.totalCount());
    }

    @Test
    void sampleCountAndPlateauBoundariesAreExact() {
        // 0 samples -> no advisory
        assertEquals("", capture(new Histogram(), 0));

        // 99 samples with numerator == worst (plateau at max) -> suppressed
        Histogram plateau99 = new Histogram();
        for (int i = 0; i < 99; i++)
            plateau99.sample(i < 90 ? 100 : 5_000);
        assertEquals("", capture(plateau99, 1));

        // 100 samples with numerator == worst (plateau at max) -> suppressed
        Histogram plateau100 = new Histogram();
        for (int i = 0; i < 100; i++)
            plateau100.sample(i < 90 ? 100 : 5_000);
        assertEquals("", capture(plateau100, 2));

        // 100 samples with numerator < worst and P99/P50 > 5 -> advisory emitted
        Histogram nonPlateau100 = new Histogram();
        for (int i = 0; i < 100; i++)
            nonPlateau100.sample(i < 90 ? 100 : i < 99 ? 5_000 : 6_000);
        String out100 = capture(nonPlateau100, 3);
        assertTrue(out100.contains("run=3 samples=100 P99/P50="), out100);

        // 500 samples flat plateau -> suppressed
        Histogram flat500 = new Histogram();
        for (int i = 0; i < 500; i++)
            flat500.sample(250);
        assertEquals("", capture(flat500, 4));

        // 500 samples skewed non-plateau -> advisory emitted
        Histogram skewed500 = new Histogram();
        for (int i = 0; i < 500; i++)
            skewed500.sample(i < 480 ? 100 : i < 499 ? 2_000 : 3_000);
        String out500 = capture(skewed500, 5);
        assertTrue(out500.contains("run=5 samples=500 P99/P50="), out500);
    }

    @Test
    void endToEndBenchmarkPreservesLegacyPercentileParserWithAdvisoryToggled() {
        String disabled = runEndToEnd(false);
        String enabled = runEndToEnd(true);
        String header = "Percentile   run1         run2      % Variation";
        assertTrue(disabled.contains(header), disabled);
        assertTrue(enabled.contains(header), enabled);
        assertFalse(disabled.contains("Tail-latency advisory:"), disabled);
        assertTrue(enabled.contains("Tail-latency advisory:"), "expected advisory when enabled:\n" + enabled);
        // Verify legacy percentile rows appear identically in both outputs.
        for (String prefix : new String[]{"50.0:", "90.0:", "99.0:", "worst:", "end to end"}) {
            assertTrue(disabled.contains(prefix), "missing row " + prefix + " when disabled:\n" + disabled);
            assertTrue(enabled.contains(prefix), "missing row " + prefix + " when enabled:\n" + enabled);
        }
        // Advisory lines must never corrupt the percentile table rows.
        for (String line : enabled.split("\\R")) {
            if (line.startsWith("50.0:") || line.startsWith("90.0:") || line.startsWith("99.0:") || line.startsWith("worst:")) {
                assertFalse(line.contains("advisory"), "advisory leaked into table row: " + line);
            }
        }
    }

    private static String runEndToEnd(boolean advisory) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        JLBHTask task = new JLBHTask() {
            private JLBH lbh;
            private int i;
            @Override public void init(JLBH lbh) { this.lbh = lbh; }
            @Override public void run(long start) {
                int n = i++;
                lbh.sampleNanos(n % 100 == 98 ? 50_000L : n % 100 == 99 ? 80_000L : 500L);
            }
        };
        JLBHOptions opts = new JLBHOptions()
                .warmUpIterations(50)
                .iterations(200)
                .runs(2)
                .throughput(100_000)
                .accountForCoordinatedOmission(false)
                .disableTailLatencyAdvisory(!advisory)
                .jlbhTask(task);
        opts.acquireLock = () -> null;
        new JLBH(opts, new PrintStream(out), r -> { }).start();
        return out.toString();
    }

    private static String capture(Histogram samples, int run) {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        TailLatencyAdvisory.report(samples, run, new PrintStream(buffer));
        return buffer.toString();
    }
}
