/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.jlbh;

import net.openhft.chronicle.core.Jvm;
import net.openhft.chronicle.core.util.Histogram;
import org.jetbrains.annotations.NotNull;

import java.io.PrintStream;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * Utilities for emitting JLBH latency results as TeamCity build statistics.
 * <p>
 * TeamCity parses log lines of the form
 * {@code ##teamcity[buildStatisticValue key='someKey' value='someValue']}. The
 * methods in this class produce such lines so that percentiles measured by JLBH
 * can be consumed by a TeamCity build configuration. The output is usually
 * written to {@link System#out} but any {@link PrintStream} may be supplied.
 * <p>
 * A typical pattern is to invoke {@link #teamCityStatsLastRun(String, JLBH, long, PrintStream)}
 * once a benchmark has completed:
 *
 * <pre>{@code
 * JLBH jlbh = ...;
 * TeamCityHelper.teamCityStatsLastRun("myBenchmark", jlbh,
 *         options.iterations(), System.out);
 * }</pre>
 * <p>
 * Names and prefixes are escaped using the TeamCity service message rules
 * ({@code |} becomes {@code ||}, {@code '} becomes {@code |'}, {@code [} and
 * {@code ]} become {@code |[} and {@code |]}, and line breaks become {@code |n}
 * or {@code |r}), so probe names containing these characters still yield one
 * well-formed message per statistic. The Unicode next-line, line-separator and
 * paragraph-separator characters are encoded as {@code |x}, {@code |l} and {@code |p}.
 */
public final class TeamCityHelper {

    // Suppresses default constructor, ensuring non-instantiability.
    private TeamCityHelper() {
    }

    /**
     * Print the contents of a {@link Histogram} in a TeamCity friendly format.
     *
     * <p>For a histogram sampled in nanoseconds, each statistic value is in microseconds.
     * The median uses the fraction 0.5, for example:</p>
     * <pre>
     * ##teamcity[buildStatisticValue key='Latency.0.5.java17' value='123.0']
     * </pre>
     *
     * @param name        base name for the generated TeamCity statistic keys
     * @param histo       the histogram whose percentiles will be printed
     * @param printStream the stream to write the output to
     */
    public static void histo(@NotNull String name, @NotNull Histogram histo, @NotNull PrintStream printStream) {
        double[] percentages = Histogram.percentilesFor(histo.totalCount());
        printPercentiles(name, printStream, percentages, histo.getPercentiles());
    }

    /**
     * Prints end to end and probe specific statistics for the last benchmark
     * run in a TeamCity friendly manner.
     *
     * <p>For each percentile a {@code buildStatisticValue} service message is
     * emitted so that TeamCity can record the values as build statistics.</p>
     *
     * @param prefix     prefix used to construct the TeamCity statistic key. The
     *                   generated key has the form
     *                   {@code prefix.probe.fraction}, for example {@code bench.read.0.5}
     *                   for the median, followed by the optional JVM suffix {@code .zing} or {@code .java17}.
     * @param jlbh       benchmark instance providing access to the percentile
     *                   data for the last run
     * @param iterations total number of iterations executed in the run; used to
     *                   derive the set of percentiles that will be output
     * @param printStream destination to which the TeamCity service messages are
     *                    written
     */
    public static void teamCityStatsLastRun(@NotNull String prefix, @NotNull JLBH jlbh,
                                            long iterations, @NotNull PrintStream printStream) {
        double[] percentages = Histogram.percentilesFor(iterations);
        printPercentiles(prefix + ".end-to-end", printStream, percentages, jlbh.percentileRuns());
        for (Map.Entry<String, List<double[]>> entry : jlbh.additionalPercentileRuns().entrySet()) {
            printPercentiles(prefix + "." + entry.getKey(), printStream, percentages, entry.getValue());
        }
    }

    /**
     * Helper that prints the percentile values for the most recent run.
     *
     * <p>The {@code valuesList} parameter is a list of percentile arrays, one
     * for each run that was executed. The last element in the list represents
     * the latest run and its values are used when printing.</p>
     */
    private static void printPercentiles(@NotNull String s,
                                         @NotNull PrintStream printStream,
                                         double[] percentages,
                                         @NotNull List<double[]> valuesList) {
        double[] values = valuesList.get(valuesList.size() - 1);
        printPercentiles(s, printStream, percentages, values);
    }

    private static void printPercentiles(@NotNull String s, @NotNull PrintStream printStream, double[] percentages, double[] values) {
        PercentileSummary summary = new PercentileSummary(false, Collections.singletonList(values), percentages);
        String extra = Jvm.isAzulZing() ? ".zing" : Jvm.isJava15Plus() ? ".java17" : "";
        summary.forEachRow(((percentile, rowValues, variance) ->
                printStream.println("##teamcity[buildStatisticValue key='" + tcEscape(s + "." + percentile + extra) + "' value='" + rowValues[0] + "']")));
    }

    /**
     * Escapes a value for use inside a TeamCity service message attribute.
     * <p>
     * The characters {@code | ' [ ]}, carriage return, line feed and the Unicode
     * line separators U+0085, U+2028 and U+2029 are prefixed or replaced as
     * required by the TeamCity service message grammar, so that names containing
     * them still produce a single, well-formed message.
     */
    static String tcEscape(@NotNull String value) {
        StringBuilder sb = null;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            String replacement;
            switch (c) {
                case '|':
                    replacement = "||";
                    break;
                case '\'':
                    replacement = "|'";
                    break;
                case '\n':
                    replacement = "|n";
                    break;
                case '\r':
                    replacement = "|r";
                    break;
                case '[':
                    replacement = "|[";
                    break;
                case ']':
                    replacement = "|]";
                    break;
                case '\u0085':
                    replacement = "|x";
                    break;
                case '\u2028':
                    replacement = "|l";
                    break;
                case '\u2029':
                    replacement = "|p";
                    break;
                default:
                    if (sb != null)
                        sb.append(c);
                    continue;
            }
            if (sb == null)
                sb = new StringBuilder(value.length() + 8).append(value, 0, i);
            sb.append(replacement);
        }
        return sb == null ? value : sb.toString();
    }
}
