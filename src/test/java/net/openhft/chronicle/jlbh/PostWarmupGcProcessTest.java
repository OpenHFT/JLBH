/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.jlbh;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

// The longest case starts four JVMs; each has a separate startup/exit budget.
@Timeout(300)
class PostWarmupGcProcessTest {
    @ParameterizedTest
    @ValueSource(strings = {"-XX:+UseG1GC", "-XX:+UseSerialGC", "-XX:+UseParallelGC"})
    void waitsForRealGcBeforePauseAndMeasurement(String collector) throws Exception {
        for (boolean eventLoop : new boolean[]{false, true}) {
            String output = run(0, eventLoop, false, collector);
            assertTrue(output.indexOf("LAST_WARMUP_COMPLETED") < output.indexOf("Requesting post-warmup"), output);
            int completed = output.indexOf("Post-warmup GC marker reclamation observed");
            int pause = output.indexOf("Pausing after warmup for 100 ms");
            assertTrue(completed >= 0 && completed < pause, output);
            assertTrue(pause < output.indexOf("WARMED_UP_CALLBACK"), output);
            assertTrue(output.contains("MEASURED=20"), output);
            assertEquals(1, output.split("Requesting post-warmup", -1).length - 1, output);
        }
    }

    @Test
    void zgcReclaimsMarkerBeforePauseAndMeasurement() throws Exception {
        assumeTrue(supports("-XX:+UseZGC"), "this JVM does not offer ZGC as a product option");
        waitsForRealGcBeforePauseAndMeasurement("-XX:+UseZGC");
    }

    @Test
    void defaultCollectorReclaimsMarkerInBothExecutionModes() throws Exception {
        for (boolean eventLoop : new boolean[]{false, true})
            assertTrue(run(0, eventLoop, false).contains("MEASURED=20"));
    }

    @Test
    void disabledExplicitGcRefusesMeasurementUnlessOptedOut() throws Exception {
        for (boolean eventLoop : new boolean[]{false, true}) {
            String failed = run(1, eventLoop, false, "-XX:+DisableExplicitGC");
            assertTrue(failed.contains("GC completion not observed"), failed);
            assertTrue(failed.contains("REFUSED measured=0 results=0 published=0"), failed);
            assertFalse(failed.contains("WARMED_UP_CALLBACK"), failed);
            assertFalse(failed.contains("Pausing after warmup"), failed);
            String optedOut = run(0, eventLoop, true, "-XX:+DisableExplicitGC");
            assertFalse(optedOut.contains("Requesting post-warmup"), optedOut);
            assertTrue(optedOut.contains("Pausing after warmup for 100 ms"), optedOut);
            assertTrue(optedOut.contains("MEASURED=20"), optedOut);
        }
    }

    @Test
    void concurrentG1AlsoReclaimsTheMarker() throws Exception {
        // With a small initial heap on JDK 17 the concurrent-start pause can fill
        // survivor space and retain the weak marker through this collection.
        // Give this positive control room for the live startup objects. Still
        // require one request, observed reclamation and all measured samples.
        String output = run(0, false, false, "-XX:+UseG1GC", "-XX:+ExplicitGCInvokesConcurrent",
                "-XX:SurvivorRatio=2");
        assertEquals(1, output.split("Requesting post-warmup", -1).length - 1, output);
        assertTrue(output.contains("Post-warmup GC marker reclamation observed"), output);
        assertTrue(output.contains("MEASURED=20"), output);
    }

    private static boolean supports(String flag) throws Exception {
        Process process = new ProcessBuilder(
                Paths.get(System.getProperty("java.home"), "bin", "java").toString(), flag, "-version")
                .redirectErrorStream(true)
                .start();
        try {
            assertTrue(process.waitFor(60, TimeUnit.SECONDS), "JVM did not report support for " + flag);
            return process.exitValue() == 0;
        } finally {
            process.destroyForcibly();
        }
    }

    private static String run(int expected, boolean eventLoop, boolean optOut, String... flags) throws Exception {
        List<String> command = new ArrayList<>();
        command.add(Paths.get(System.getProperty("java.home"), "bin", "java").toString());
        command.addAll(Arrays.asList(flags));
        command.add("-Djvm.resource.tracing=false");
        if (!System.getProperty("java.specification.version").startsWith("1.")) {
            command.add("--add-opens=java.base/java.lang=ALL-UNNAMED");
            command.add("--add-opens=java.base/java.nio=ALL-UNNAMED");
            command.add("--add-exports=java.base/jdk.internal.ref=ALL-UNNAMED");
        }
        command.add("-cp");
        command.add(System.getProperty("surefire.test.class.path", System.getProperty("java.class.path")));
        command.add(WarmupGcProcess.class.getName());
        command.add(Boolean.toString(eventLoop));
        command.add(Boolean.toString(optOut));
        command.add(Boolean.toString(expected != 0));
        Path logDirectory = Paths.get("target", "gc-process-logs");
        Files.createDirectories(logDirectory);
        Path log = Files.createTempFile(logDirectory, "jlbh-gc-", ".log");
        Process process = new ProcessBuilder(command).redirectErrorStream(true).redirectOutput(log.toFile()).start();
        boolean passed = false;
        try {
            // The probe can legitimately spend 10 s observing GC and 5 s waiting
            // for the event loop, in addition to JVM startup and shutdown.
            boolean exited = process.waitFor(60, TimeUnit.SECONDS);
            assertTrue(exited, () -> "child timed out; retained log: " + log + "\n" + readOutput(log));
            String output = new String(Files.readAllBytes(log), StandardCharsets.UTF_8);
            assertEquals(expected, process.exitValue(), output);
            passed = true;
            return output;
        } finally {
            process.destroyForcibly();
            assertTrue(process.waitFor(5, TimeUnit.SECONDS), "child did not stop; log: " + log);
            if (passed)
                Files.deleteIfExists(log);
            else
                System.err.println("GC child output retained at " + log + "\n" + readOutput(log));
        }
    }

    private static String readOutput(Path log) {
        try {
            return new String(Files.readAllBytes(log), StandardCharsets.UTF_8);
        } catch (java.io.IOException failure) {
            return "Unable to read child output: " + failure;
        }
    }
}
