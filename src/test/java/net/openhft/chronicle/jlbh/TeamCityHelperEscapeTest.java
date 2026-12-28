/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.jlbh;

import net.openhft.chronicle.core.Jvm;
import net.openhft.chronicle.core.util.Histogram;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.OutputStream;
import java.io.PrintStream;

import static net.openhft.chronicle.jlbh.JLBHDeterministicFixtures.options;
import static org.junit.jupiter.api.Assertions.*;

class TeamCityHelperEscapeTest {

    private static final String EXTRA = Jvm.isAzulZing() ? ".zing" : Jvm.isJava15Plus() ? ".java17" : "";

    private static Histogram histogram() {
        Histogram h = new Histogram();
        for (int i = 1; i < 1000; i++)
            h.sampleNanos(i * 1000L);
        return h;
    }

    private static String[] histoLines(String name) {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (PrintStream ps = new PrintStream(baos)) {
            TeamCityHelper.histo(name, histogram(), ps);
        }
        return baos.toString().replace("\r\n", "\n").split("\n");
    }

    private static String keyOf(String line) {
        String start = "##teamcity[buildStatisticValue key='";
        assertTrue(line.startsWith(start), line);
        int end = line.indexOf("' value='");
        assertTrue(end > 0, line);
        return line.substring(start.length(), end);
    }

    @Test
    void plainNameIsUnchanged() {
        String[] lines = histoLines("Latency");
        assertEquals(4, lines.length);
        double medianMicros = histogram().getPercentiles()[0] / 1000.0;
        assertEquals("##teamcity[buildStatisticValue key='Latency.0.5" + EXTRA
                + "' value='" + medianMicros + "']", lines[0]);
    }

    @Test
    void histoEscapesSpecialCharactersInName() {
        String[] lines = histoLines("it's [x]|y\nz\rw");
        // one service message per percentile, each on its own line
        assertEquals(4, lines.length);
        for (String line : lines) {
            assertTrue(line.endsWith("']"), line);
            assertTrue(keyOf(line).startsWith("it|'s |[x|]||y|nz|rw."), line);
        }
        assertEquals("it|'s |[x|]||y|nz|rw.0.5" + EXTRA, keyOf(lines[0]));
    }

    @Test
    void histoEscapesUnicodeLineSeparators() {
        String[] lines = histoLines("a\u0085b\u2028c\u2029d");
        assertEquals("a|xb|lc|pd.0.5" + EXTRA, keyOf(lines[0]));
    }

    @Test
    void teamCityStatsLastRunEscapesPrefix() {
        JLBHOptions jlbhOptions = options();
        PrintStream sink = new PrintStream(new OutputStream() {
            @Override
            public void write(int b) {
            }
        });
        JLBH jlbh = new JLBH(jlbhOptions, sink, r -> {
        });
        jlbh.start();

        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (PrintStream ps = new PrintStream(baos)) {
            TeamCityHelper.teamCityStatsLastRun("run[size='64']", jlbh, jlbhOptions.iterations, ps);
        }
        String[] lines = baos.toString().replace("\r\n", "\n").split("\n");
        assertTrue(lines.length > 0);
        assertEquals("run|[size=|'64|'|].end-to-end.0.5" + EXTRA, keyOf(lines[0]));
        boolean sawProbeA = false;
        for (String line : lines) {
            String key = keyOf(line);
            assertTrue(key.startsWith("run|[size=|'64|'|]."), line);
            if (key.startsWith("run|[size=|'64|'|].A."))
                sawProbeA = true;
        }
        assertTrue(sawProbeA);
    }
}
