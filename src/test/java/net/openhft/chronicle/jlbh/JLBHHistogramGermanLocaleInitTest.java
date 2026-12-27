/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.jlbh;

import net.openhft.chronicle.core.util.Histogram;
import org.junit.jupiter.api.Test;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.*;

class JLBHHistogramGermanLocaleInitTest {

    @Test
    void jlbhInitializesHistogramDecimalFormatsUnderRootLocaleAndRestoresCallerLocale() throws Exception {
        String javaBin = System.getProperty("java.home") + File.separator + "bin" + File.separator + "java";
        String cp = System.getProperty("java.class.path");
        ProcessBuilder pb = new ProcessBuilder(
                javaBin,
                "-Duser.language=de",
                "-Duser.country=DE",
                "-cp", cp,
                GermanLocaleProbe.class.getName()
        );
        pb.redirectErrorStream(true);
        Process p = pb.start();
        StringBuilder out = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                out.append(line).append('\n');
            }
        }
        boolean wasInterrupted = Thread.interrupted();
        int exit;
        try {
            exit = p.waitFor();
        } finally {
            if (wasInterrupted) {
                Thread.currentThread().interrupt();
            }
        }
        assertEquals(0, exit, () -> "Child JVM failed with exit " + exit + ":\n" + out);
        assertTrue(out.toString().contains("OK_ROOT_DECIMAL_FORMAT"), () -> "Unexpected output:\n" + out);
    }

    public static class GermanLocaleProbe {
        public static void main(String[] args) throws Exception {
            Locale before = Locale.getDefault(Locale.Category.FORMAT);
            if (!"de".equals(before.getLanguage())) {
                throw new AssertionError("Expected German FORMAT locale, got " + before);
            }
            // Trigger JLBH.<clinit> before touching Histogram directly.
            Class.forName(JLBH.class.getName());
            Locale after = Locale.getDefault(Locale.Category.FORMAT);
            if (!before.equals(after)) {
                throw new AssertionError("JLBH.<clinit> leaked FORMAT locale: " + before + " -> " + after);
            }
            Histogram h = new Histogram();
            for (int i = 0; i < 100; i++) {
                h.sampleNanos(8_070L);
            }
            String formatted = h.toMicrosFormat();
            if (!formatted.contains(".") || formatted.contains(",")) {
                throw new AssertionError("Expected dot decimal separator from Histogram.toMicrosFormat(), got: " + formatted);
            }
            System.out.println("OK_ROOT_DECIMAL_FORMAT " + formatted);
        }
    }
}
