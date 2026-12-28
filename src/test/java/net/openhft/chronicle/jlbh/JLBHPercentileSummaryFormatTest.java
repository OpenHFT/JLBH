/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.jlbh;

import net.openhft.chronicle.core.util.Histogram;
import net.openhft.chronicle.core.util.NanoSampler;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression tests for the layout of the table written by
 * {@link JLBH#printPercentilesSummary(String, List, Appendable)}.
 */
class JLBHPercentileSummaryFormatTest {

    /**
     * Percentiles finer than 99.9999 (emitted for 300 million iterations or more)
     * must keep their significant digits instead of being rounded to {@code 100.0}.
     */
    @Test
    void percentileLabelsKeepSignificantDigitsForLargeIterationCounts() {
        String summary = summary(1_000_000_000, 2);

        assertTrue(summary.contains("\n99.9999:  "), summary);
        assertTrue(summary.contains("\n99.99997: "), summary);
        assertTrue(summary.contains("\n99.99999: "), summary);
        assertFalse(summary.contains("\n100.0:"), summary);
        assertTrue(summary.contains("\nworst:    "), summary);
    }

    /**
     * Every label keeps its colon and the value columns start at the same offset.
     */
    @Test
    void percentileLabelsArePaddedToTheSameWidth() {
        for (String row : rows(summary(1_000_000_000, 2))) {
            String label = row.substring(0, 9);
            assertTrue(label.trim().endsWith(":"), row);
            assertEquals(' ', row.charAt(9), row);
        }
    }

    /**
     * Values must use '.' as the decimal separator whatever the default locale.
     */
    @Test
    void valuesUseDotDecimalSeparatorInAnyLocale() {
        Locale saved = Locale.getDefault(Locale.Category.FORMAT);
        String summary;
        try {
            Locale.setDefault(Locale.Category.FORMAT, Locale.GERMANY);
            summary = summary(10_000, 3);
        } finally {
            Locale.setDefault(Locale.Category.FORMAT, saved);
        }
        assertTrue(summary.contains("\n50.0:            1.50         1.51         1.52 "), summary);
        assertFalse(summary.contains("1,50"), summary);
    }

    /**
     * Each run header ends in the same column as its values, and so does
     * the variation header, for a single digit and a multi digit number of runs.
     */
    @Test
    void headerColumnsAlignWithValueColumns() {
        for (int runs : new int[]{1, 3, 9, 12, 15}) {
            List<String> lines = lines(summary(10_000, runs));
            String header = lines.get(1);
            assertTrue(header.startsWith("Percentile "), header);
            String row = lines.get(2);
            List<Integer> headerEnds = tokenEnds(header.substring("Percentile".length()), "Percentile".length());
            List<Integer> valueEnds = tokenEnds(row.substring(9), 9);
            // the header "% Variation" is two tokens; its end is the last token's end
            assertEquals(runs + 2, headerEnds.size(), header);
            assertEquals(runs + 1, valueEnds.size(), row);
            for (int i = 0; i < runs; i++)
                assertEquals(valueEnds.get(i), headerEnds.get(i), "run" + (i + 1) + " in\n" + header + "\n" + row);
            assertEquals(valueEnds.get(runs), headerEnds.get(runs + 1), "% Variation in\n" + header + "\n" + row);
        }
    }

    @Test
    void debugSummaryUsesTheSameDecimalSeparatorInBothLocales() throws Exception {
        Locale savedLocale = Locale.getDefault();
        Locale savedFormat = Locale.getDefault(Locale.Category.FORMAT);
        Locale savedDisplay = Locale.getDefault(Locale.Category.DISPLAY);
        PrintStream savedOut = System.out;
        PercentileSummary summary = new PercentileSummary(false,
                java.util.Collections.singletonList(new double[] {1500}), new double[] {0.5});
        List<String> outputs = new ArrayList<>();
        try {
            for (Locale locale : new Locale[] {Locale.US, Locale.GERMANY}) {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                try (PrintStream capture = new PrintStream(bytes, true, "UTF-8")) {
                    Locale.setDefault(locale);
                    System.setOut(capture);
                    summary.printSummary();
                } finally {
                    System.setOut(savedOut);
                }
                outputs.add(bytes.toString("UTF-8"));
            }
        } finally {
            Locale.setDefault(savedLocale);
            Locale.setDefault(Locale.Category.FORMAT, savedFormat);
            Locale.setDefault(Locale.Category.DISPLAY, savedDisplay);
        }
        assertEquals(outputs.get(0), outputs.get(1));
        assertTrue(outputs.get(0).contains("1.500000"));
    }

    @Test
    void completedRunUsesStableThousandsSeparatorsForEndToEndAndProbe() throws Exception {
        Locale saved = Locale.getDefault(Locale.Category.FORMAT);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (PrintStream capture = new PrintStream(bytes, true, "UTF-8")) {
            Locale.setDefault(Locale.Category.FORMAT, Locale.GERMANY);
            JLBHTask task = new JLBHTask() {
                private JLBH jlbh;
                private NanoSampler probe;

                public void init(JLBH benchmark) {
                    jlbh = benchmark;
                    probe = benchmark.addProbe("prices");
                }

                public void run(long startTimeNS) {
                    probe.sampleNanos(200);
                    jlbh.sample(200);
                }
            };
            new JLBH(new JLBHOptions().warmUpIterations(1).iterations(1234)
                    .throughput(1000000).runs(1).recordOSJitter(false)
                    .acquireLock(() -> null).jlbhTask(task), capture, null).start();
        } finally {
            Locale.setDefault(Locale.Category.FORMAT, saved);
        }
        String result = bytes.toString("UTF-8");
        assertTrue(result.contains("End to End: (1,234)"), result);
        assertTrue(result.contains("prices (1,234)"), result);
    }

    private static String summary(int iterations, int runs) {
        JLBHOptions options = new JLBHOptions()
                .iterations(iterations)
                .throughput(10_000)
                .runs(runs)
                .skipFirstRun(false)
                .recordOSJitter(false)
                .jlbhTask(new NoOpTask());
        JLBH jlbh = new JLBH(options, new PrintStream(new ByteArrayOutputStream()), null);
        int count = Histogram.percentilesFor(iterations).length;
        List<double[]> percentileRuns = new ArrayList<>();
        for (int r = 0; r < runs; r++) {
            double[] values = new double[count];
            for (int i = 0; i < count; i++)
                values[i] = 1500 + 10 * r + i;
            percentileRuns.add(values);
        }
        StringBuilder sb = new StringBuilder();
        jlbh.printPercentilesSummary("e2e", percentileRuns, sb);
        return sb.toString().replace("\r", "");
    }

    private static List<String> lines(String summary) {
        List<String> lines = new ArrayList<>();
        for (String line : summary.split("\n"))
            lines.add(line);
        return lines;
    }

    private static List<String> rows(String summary) {
        List<String> lines = lines(summary);
        return lines.subList(2, lines.size() - 1);
    }

    private static List<Integer> tokenEnds(String s, int offset) {
        List<Integer> ends = new ArrayList<>();
        for (int i = 0; i < s.length(); i++) {
            if (s.charAt(i) != ' ' && (i + 1 == s.length() || s.charAt(i + 1) == ' '))
                ends.add(offset + i + 1);
        }
        return ends;
    }

    private static final class NoOpTask implements JLBHTask {
        @Override
        public void init(JLBH jlbh) {
        }

        @Override
        public void run(long startTimeNS) {
        }
    }
}
