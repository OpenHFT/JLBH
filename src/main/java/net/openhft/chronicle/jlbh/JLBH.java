/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.jlbh;

import net.openhft.affinity.Affinity;
import net.openhft.affinity.AffinityLock;
import net.openhft.chronicle.core.Jvm;
import net.openhft.chronicle.core.annotation.SingleThreaded;
import net.openhft.chronicle.core.io.IORuntimeException;
import net.openhft.chronicle.core.threads.EventHandler;
import net.openhft.chronicle.core.threads.EventLoop;
import net.openhft.chronicle.core.threads.InvalidEventHandlerException;
import net.openhft.chronicle.core.util.Histogram;
import net.openhft.chronicle.core.util.NanoSampler;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.io.PrintStream;
import java.util.*;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static java.lang.String.format;

/**
 * Java Latency Benchmark Harness (JLBH).
 * <p>
 * JLBH is designed to measure end to end latency of a workload under a
 * configured throughput.  It is intended for benchmarks where coordinated
 * omission matters, typically producer/consumer style tests where the start of
 * an iteration may be executed on a different thread than its completion.
 * <p>
 * This tool was inspired by JMH.
 * <p>
 * The harness itself is not thread safe and should be run from a single
 * thread.  Implementations of {@link JLBHTask} must expect {@link JLBHTask#run(long)}
 * to be invoked by only one thread at a time.  To safely retrieve results from
 * another thread use {@link ThreadSafeJLBHResultConsumer}.
 * <p>
 * Typical usage:
 * <pre>{@code
 * JLBHOptions options = new JLBHOptions()
 *         .throughput(50_000)
 *         .runs(3)
 *         .iterations(100_000)
 *         .jlbhTask(new MyJLBHTask());
 * new JLBH(options).start();
 * }</pre>
 */
@SingleThreaded
@SuppressWarnings({"unused", "this-escape"})
public class JLBH implements NanoSampler {
    public static final int TIME_CALL_NANO_TIME = 18;
    // summary table layout: a padded percentile label, then one VALUE_FORMAT column per run
    // and one for the variation, each followed by a space
    private static final int PERCENTILE_LABEL_WIDTH = 9;
    private static final int VALUE_WIDTH = 12;
    private static final String VALUE_FORMAT = "%" + VALUE_WIDTH + ".2f";

    // Ensure Chronicle-Core Histogram static DecimalFormat symbols initialize under Locale.ROOT
    // before any caller or test runs under a non-root FORMAT locale such as de_DE.
    static {
        Locale saved = Locale.getDefault(Locale.Category.FORMAT);
        try {
            Locale.setDefault(Locale.Category.FORMAT, Locale.ROOT);
            new Histogram().toMicrosFormat();
        } finally {
            Locale.setDefault(Locale.Category.FORMAT, saved);
        }
    }
    private final SortedMap<String, Histogram> additionHistograms = new ConcurrentSkipListMap<>();
    // wait time between invocations in nanoseconds
    private final long latencyBetweenTasks;
    private final LatencyDistributor latencyDistributor;
    @NotNull
    private final JLBHOptions jlbhOptions;
    @NotNull
    private final PrintStream printStream;
    private final Consumer<JLBHResult> resultConsumer;
    @NotNull
    private final List<double[]> percentileRuns;
    @NotNull
    private final Map<String, List<double[]>> additionalPercentileRuns;
    @NotNull
    private final OSJitterMonitor osJitterMonitor = new OSJitterMonitor();
    @NotNull
    private final Histogram endToEndHistogram = createHistogram();
    @NotNull
    private final Histogram osJitterHistogram = createHistogram();
    @NotNull
    private final AtomicBoolean warmUpComplete = new AtomicBoolean();
    private final AtomicBoolean abortTestRun = new AtomicBoolean();
    private final long mod;
    private final long length;
    // Todo: Remove all concurrent constructs such as volatile and AtomicBoolean
    private final AtomicLong noResultsReturned = new AtomicLong();
    // Cumulative across warm-up and measurement so histogram resets cannot hide outstanding work.
    private final AtomicLong issuedWithTimeout = new AtomicLong();
    private final AtomicLong receivedWithTimeout = new AtomicLong();
    //Use non-atomic when so thread synchronisation is necessary
    private boolean warmedUp;
    private volatile boolean warmupSchedulingComplete;
    private volatile Thread testThread;
    // Incremented by endOfRun so the sample-timeout watchdog sees the per-run reset of
    // noResultsReturned as progress rather than as a stall.
    private volatile int runsCompleted;
    private final Object sampleTimeoutLock = new Object();
    // Guarded by sampleTimeoutLock; once set the watchdog no longer aborts.
    private boolean sampleTimeoutStopped;
    @Nullable
    private Thread sampleTimeoutChecker;
    private volatile JLBHHostLock hostLease;

    /**
     * Creates a benchmark instance using the supplied options.  The provided
     * {@link JLBHOptions} defines how the benchmark will be executed including
     * run count, iteration count, warm-up iterations, throughput and jitter
     * recording settings.  If this convenience constructor is used the textual
     * benchmark output will be sent to {@code System.out}. Results are printed
     * once {@link #start()} completes.
     *
     * @param jlbhOptions options controlling the benchmark execution
     * @throws IllegalStateException if {@code jvm.resource.tracing} is empty or parses as
     *                               {@code true}, or no benchmark task is configured
     */
    public JLBH(@NotNull JLBHOptions jlbhOptions) {
        this(jlbhOptions, System.out, null);
    }

    /**
     * Use this constructor if you want to test the latencies in a more automated fashion. The
     * {@link JLBHResult} produced after {@link #start()} completes is passed to the supplied
     * {@code resultConsumer}.  If you need to access the result from another thread consider using
     * {@link JLBHResultConsumer#newThreadSafeInstance()} to obtain a suitable consumer.
     *
     * @param jlbhOptions    options that control how the benchmark is executed
     * @param printStream    stream used for textual output, e.g. {@link System#out}
     * @param resultConsumer consumer that receives the {@link JLBHResult} once the benchmark has
     *                       finished; may be {@code null} if no programmatic result is required
     * @throws IllegalArgumentException if {@link LatencyDistributors#RANDOM} or
     *                                  {@link LatencyDistributors#RANDOM2} cannot represent the nominal interval
     * @throws IllegalStateException if {@code jvm.resource.tracing} is empty or parses as
     *                               {@code true}, or no benchmark task is configured
     */
    public JLBH(@NotNull JLBHOptions jlbhOptions, @NotNull PrintStream printStream, Consumer<JLBHResult> resultConsumer) {

        final String resourceTracing = System.getProperty("jvm.resource.tracing");

        if (resourceTracing != null && (resourceTracing.isEmpty() || Boolean.parseBoolean(resourceTracing))) {
            throw new IllegalStateException("Cannot run JLBH with jvm.resource.tracing=" + resourceTracing
                    + "; disable resource tracing to avoid distorting benchmark measurements");
        }

        this.jlbhOptions = jlbhOptions;
        this.printStream = printStream;
        this.resultConsumer = resultConsumer;
        if (jlbhOptions.jlbhTask == null) throw new IllegalStateException("jlbhTask must be set");
        latencyBetweenTasks = jlbhOptions.throughputTimeUnit.toNanos(1) / jlbhOptions.throughput;
        percentileRuns = new ArrayList<>();
        additionalPercentileRuns = new TreeMap<>();
        latencyDistributor = jlbhOptions.latencyDistributor;
        if (latencyDistributor == LatencyDistributors.RANDOM)
            LatencyDistributors.validateRandomInterval(latencyBetweenTasks);
        else if (latencyDistributor == LatencyDistributors.RANDOM2)
            LatencyDistributors.validateRandom2Interval(latencyBetweenTasks);

        this.length = jlbhOptions.iterations > 200_000_000 ? 60_000_000_000L
                : jlbhOptions.iterations > 50_000_000 ? 20_000_000_000L
                : jlbhOptions.iterations > 10_000_000 ? 10_000_000_000L
                : 5_000_000_000L;
        long mod2;
        for (mod2 = 1000; mod2 <= jlbhOptions.iterations / 200; mod2 *= 10) {
        }
        this.mod = mod2;
    }

    static CharSequence padUntil(CharSequence cs, int length, char ch) {
        StringBuilder sb = new StringBuilder(cs);
        while (sb.length() < length)
            sb.append(ch);
        return sb;
    }

    /**
     * Add a named probe to measure a sub-stage of the benchmark.
     * <p>
     * A probe is sampled whenever the returned {@link NanoSampler}'s
     * {@code sampleNanos(long)} (or {@link #sample(long)}) method is invoked.
     * Samples gathered during the warmup phase are discarded when warmup
     * completes and each probe histogram is reset after every run
     * before collecting the next run's data.
     * Typical usage is to create probes in {@link JLBHTask#init(JLBH)} and
     * record durations inside {@link JLBHTask#run(long)}.
     *
     * @param name Name of probe
     * @return a {@code NanoSampler} to record timings for the named probe
     */
    public NanoSampler addProbe(String name) {
        return additionHistograms.computeIfAbsent(name, n -> createHistogram());
    }

    /**
     * Returns the percentile runs that have been recorded for any additional probes.
     *
     * @return a map of probe name to a list of percentile arrays for each run
     */
    @NotNull
    public Map<String, List<double[]>> additionalPercentileRuns() {
        return additionalPercentileRuns;
    }

    /**
     * Request the currently executing benchmark to stop.
     * <p>
     * This method sets an internal flag that causes the running loop in
     * {@link #start()} to exit. The thread executing the benchmark is also
     * interrupted, so any code waiting or blocking on that thread may fail with
     * {@link InterruptedException}. The interrupted status of the test thread is
     * cleared when {@link #start()} finishes. Calling it before {@link #start()} is safe;
     * no measured run is then executed.
     */
    public void abort() {
        abortTestRun.set(true);
        final Thread thread = testThread;
        if (thread != null)
            thread.interrupt();
    }

    /**
     * Start benchmark.
     *
     * <p>The start method performs an initial warm up phase before collecting
     * any timings. {@link #warmup()} runs the configured number of warm-up
     * iterations. The thread then waits in {@link #waitForWarmupToComplete(long)}
     * until {@link #sample(long)} signals that the histograms have been reset
     * and the warm up is finished.</p>
     *
     * <p>Once warmed up, the benchmark executes the configured number of runs.
     * For each run the method loops over all iterations invoking
     * {@link JLBHTask#run(long)} at the calculated start time. After every run
     * {@link #endOfRun(int, long, AffinityReport.Source, AffinityLock)} prints run statistics and resets the histograms
     * in preparation for the next run.
     * After the final run {@link #endOfAllRuns()} outputs the summary and calls
     * the result consumer.</p>
     *
     * <p>When {@link JLBHOptions#hostLock(boolean)} is enabled, the host lock is acquired first, before the
     * sample timeout watchdog starts, and released after the run, including when the run throws.</p>
     *
     * @throws IllegalStateException if the host lock is enabled and cannot be acquired in time
     */
    public void start() {
        if (jlbhOptions.exactPacing && !jlbhOptions.accountForCoordinatedOmission)
            throw new IllegalArgumentException("exactPacing requires accountForCoordinatedOmission(true)");
        this.testThread = Thread.currentThread();
        acquireHostLeaseIfEnabled();
        try {
            startTimeoutCheckerIfRequired();
            try {
                runBenchmark();
            } finally {
                // also covers an exception from init or warm-up
                stopTimeoutChecker();
            }
        } finally {
            releaseHostLease();
        }
    }

    private void acquireHostLeaseIfEnabled() {
        if (jlbhOptions.hostLock)
            hostLease = JLBHHostLock.acquire("JLBH " + jlbhOptions.jlbhTask.getClass().getName(),
                    jlbhOptions.hostLockTimeoutMillis, printStream);
    }

    // may be called from any thread, more than once; the lease releases only once
    private void releaseHostLease() {
        JLBHHostLock lease = hostLease;
        if (lease != null) {
            hostLease = null;
            lease.close();
        }
    }
    // Preserve the existing pacing loop: extracting watchdog cleanup must not change benchmark timing.
    @SuppressWarnings("java:S3776")
    private void runBenchmark() {
        initStartOSJitterMonitor(AffinityReport.Source.BEFORE_ACQUIRE);
        long warmupStart = warmup();
        int interruptCheckThrottle = 0;
        int interruptCheckThrottleMask = 1024 - 1;
        AffinityLock lock = jlbhOptions.acquireLock.get();
        boolean measurementStarted = false;
        try {
            for (int run = 0; run < jlbhOptions.runs && !abortTestRun.get(); run++) {

                long runStart = System.currentTimeMillis();
                long startTimeNs = System.nanoTime(), lastPrint = startTimeNs;

                final long iterations = jlbhOptions.iterations;

                for (long i = 0; i < iterations; i++) {

                    if (i % 16 == 0 && i % mod == 0 && startTimeNs > lastPrint + length) {
                        printStream.printf("... run %,d out of %,d%n", i, iterations);
                        lastPrint = startTimeNs;
                        if (!jlbhOptions.exactPacing)
                            startTimeNs = System.nanoTime();
                    }

                    if (i == 0 && run == 0) {
                        waitForWarmupToComplete(warmupStart);
                        measurementStarted = true;
                        runStart = System.currentTimeMillis();
                        startTimeNs = System.nanoTime();

                    } else if (i > 0 || !jlbhOptions.exactPacing) {
                        final long latencyBetweenTasks = latencyDistributor.apply(this.latencyBetweenTasks);
                        startTimeNs = nextTaskStartTime(startTimeNs, latencyBetweenTasks);
                    }

                    if ((interruptCheckThrottle = (interruptCheckThrottle + 1) & interruptCheckThrottleMask) == 0
                            && testThread.isInterrupted()) {
                        abortTestRun.set(true);
                        break;
                    }

                    issueTask(startTimeNs);
                }

                endOfRun(run, runStart, AffinityReport.Source.SUPPLIER, lock);
            }
        } finally {
            // no timeout abort while results are reported or after start() returns
            stopTimeoutChecker();
            try {
                if (measurementStarted)
                    endOfAllRuns();
            } finally {
                osJitterMonitor.terminate();
                //noinspection ResultOfMethodCallIgnored
                Thread.interrupted(); // Reset thread interrupted status.
                Jvm.pause(5);
                if (lock != null)
                    lock.release();
                Jvm.pause(5);
            }
        }
    }

    // Keep pacing decisions outside the iteration loop so both timing modes have explicit deadlines.
    private long nextTaskStartTime(long previousStart, long interval) {
        if (jlbhOptions.accountForCoordinatedOmission) {
            long deadline = previousStart + interval;
            long now = System.nanoTime();
            if (now >= deadline)
                return deadline;
            long millis = (deadline - now) / 1_000_000 - 2;
            if (millis > 0)
                Jvm.pause(millis);
            long actual = busyWaitUntil(deadline);
            return jlbhOptions.exactPacing ? deadline : actual;
        }
        if (interval > 2_000_000) {
            long deadline = System.nanoTime() + interval;
            Jvm.pause(interval / 1_000_000 - 1);
            return busyWaitUntil(deadline);
        }
        long deadline = previousStart + interval - 14;
        long now = System.nanoTime();
        return deadline < now + TIME_CALL_NANO_TIME ? now : busyWaitUntil(deadline);
    }

    /**
     * Spin until the provided time is reached.
     *
     * <p>We repeatedly invoke {@link System#nanoTime()} in a tight loop
     * and compare the result to {@code startTimeNs}. This busy wait avoids
     * a context switch so the benchmark can begin as close as possible to the
     * requested start time. The method returns the last value obtained from
     * {@code nanoTime} so the caller knows the exact timestamp at which the
     * wait completed.</p>
     *
     * @param startTimeNs the target time, in nanoseconds, to wait until
     * @return the actual timestamp returned from {@code nanoTime} once the
     *         wait is over
     */
    private static long busyWaitUntil(long startTimeNs) {
        long nanoTime;
        do {
            nanoTime = System.nanoTime();
        } while (startTimeNs > nanoTime);
        startTimeNs = nanoTime;
        return startTimeNs;
    }

    private void startTimeoutCheckerIfRequired() {
        if (jlbhOptions.timeout > 0) {
            synchronized (sampleTimeoutLock) {
                sampleTimeoutStopped = false;
            }
            Thread checker = new Thread(this::checkSampleTimeout, "jlbh-sample-timeout");
            checker.setDaemon(true);
            sampleTimeoutChecker = checker;
            checker.start();
        }
    }

    /**
     * Stop the sample-timeout watchdog, if running. After this returns the watchdog can no
     * longer abort the benchmark or interrupt the test thread. Safe to call more than once.
     */
    private void stopTimeoutChecker() {
        final Thread checker = sampleTimeoutChecker;
        if (checker == null)
            return;
        sampleTimeoutChecker = null;
        synchronized (sampleTimeoutLock) {
            sampleTimeoutStopped = true;
        }
        checker.interrupt();
    }

    private void waitForWarmupToComplete(long warmupStart) {
        waitForWarmupToComplete(warmupStart, null);
    }

    private void checkLeaseHandover(@Nullable EventLoop loop) {
        // Until the run handler takes ownership, no loopFinished callback can free the lease.
        if (hostLease != null && loop != null && (loop.isStopped() || loop.isClosed()))
            throw new IllegalStateException("Event loop stopped before host lease handover");
    }

    private void checkWarmupCaller(@Nullable EventLoop loop) {
        checkLeaseHandover(loop);
        if (hostLease != null && loop != null && Thread.currentThread().isInterrupted())
            throw new IllegalStateException("Caller interrupted before host lease handover");
    }

    private void waitForWarmupToComplete(long warmupStart, @Nullable EventLoop eventLoop) {
        while (!warmUpComplete.get() || !warmupSchedulingComplete) {
            Jvm.pause(100);
            checkWarmupCaller(eventLoop);
            printStream.println("Complete: " + noResultsReturned.get());
            final Thread worker = testThread;
            if (abortTestRun.get()
                    || Thread.currentThread().isInterrupted()
                    || (worker != null && worker.isInterrupted())
                    || (eventLoop != null && (eventLoop.isStopped() || eventLoop.isClosed()))) {
                return;
            }
        }
        printStream.println("Warm up complete (" + jlbhOptions.warmUpIterations + " iterations took " +
                ((System.currentTimeMillis() - warmupStart) / 1000.0) + " s)");
        if (!jlbhOptions.disableGcAfterWarmup)
            PostWarmupGc.await(printStream, jlbhOptions.gcAfterWarmupTimeoutMS);
        if (jlbhOptions.pauseAfterWarmupMS != 0) {
            printStream.println("Pausing after warmup for " + jlbhOptions.pauseAfterWarmupMS + " ms");
            SettlingPause.await(jlbhOptions.pauseAfterWarmupMS);
        }
        jlbhOptions.jlbhTask.warmedUp();
    }

    /**
     * Initialise the configured {@link JLBHTask} and start jitter monitoring.
     * <p>
     * The task's {@link JLBHTask#init(JLBH)} method is invoked giving it an
     * opportunity to create any additional probes via {@link #addProbe(String)}.
     * If {@link JLBHOptions#recordOSJitter} is enabled a background
     * {@link OSJitterMonitor} thread is started to record operating system
     * scheduling jitter.
     */
    private void initStartOSJitterMonitor(AffinityReport.Source source) {
        recordHostInfo("before-init", 0, source, null);
        // An empty warm-up cannot publish completion through sample().
        if (jlbhOptions.warmUpIterations == 0) {
            warmedUp = true;
            warmUpComplete.set(true);
        }
        jlbhOptions.jlbhTask.init(this);
        if (jlbhOptions.recordOSJitter) {
            osJitterMonitor.running.set(true);
            osJitterMonitor.setDaemon(true);
            osJitterMonitor.start();
        }
    }

    private long warmup() {
        long warmupStart = System.currentTimeMillis();
        for (int i = 0; i < jlbhOptions.warmUpIterations; i++) {
            issueTask(System.nanoTime());
        }
        warmupSchedulingComplete = true;
        return warmupStart;
    }

    private void recordHostInfo(String phase, int run, AffinityReport.Source source, AffinityLock lock) {
        if (jlbhOptions.recordHostInfo) {
            printStream.println(HostSnapshot.capture().line(phase, run));
            printStream.println(AffinityReport.line(phase, run, source, lock));
        }
    }

    private void issueTask(long start) {
        if (jlbhOptions.timeout > 0)
            issuedWithTimeout.incrementAndGet();
        jlbhOptions.jlbhTask.run(start);
    }

    private void endOfAllRuns() {
        printPercentilesSummary("end to end", percentileRuns, printStream);
        if (additionalPercentileRuns.size() > 0) {
            additionalPercentileRuns.forEach((label, percentileRuns1) -> printPercentilesSummary(label, percentileRuns1, printStream));
        }

        consumeResults();

        jlbhOptions.jlbhTask.complete();
    }

    public List<double[]> percentileRuns() {
        return percentileRuns;
    }

    /**
     * Print statistics for a single run and reset state for the next run.
     *
     * <p>The method waits until all samples for the run have been recorded.
     * It then calculates the run duration and prints the end-to-end histogram
     * along with any additional probe histograms. OS jitter information is
     * included if recording is enabled.</p>
     *
     * <p>The percentile data from the end-to-end histogram is stored in
     * {@link #percentileRuns} so that a summary can be produced once all runs
     * complete. After invoking {@link JLBHTask#runComplete()}, all histograms
     * and counters are cleared ready for the next run.</p>
     *
     * @param run      index of the run to finish (zero based)
     * @param runStart wall clock time when the run started, used to measure the
     *                 total run duration
     */
    // Only the benchmark thread increments runsCompleted; the watchdog only reads it.
    @SuppressWarnings("java:S3078")
    private void endOfRun(int run, long runStart, AffinityReport.Source source, AffinityLock lock) {
        while (!abortTestRun.get() && endToEndHistogram.totalCount() < jlbhOptions.iterations) {
            if (Thread.currentThread().isInterrupted())
                break;
            Thread.yield();
        }
        // Also stop subsequent runs if interruption arrived with the final sample.
        if (Thread.currentThread().isInterrupted())
            abortTestRun.set(true);

        long totalRunTime = System.currentTimeMillis() - runStart;
        recordHostInfo("run-end", run + 1, source, lock);

        percentileRuns.add(endToEndHistogram.getPercentiles());

        printStream.println(padUntil("-------------------------------- BENCHMARK RESULTS (RUN " + (run + 1) + ") " + timeUnitToString(TimeUnit.MICROSECONDS) + " ----", 100, '-'));
        printStream.println("Run time: " + totalRunTime / 1000.0 + " s, distribution: " + latencyDistributor);
        printStream.println("Correcting for co-ordinated:" + jlbhOptions.accountForCoordinatedOmission);
        printStream.println("Target throughput:" + jlbhOptions.throughput + "/" + timeUnitToString(jlbhOptions.throughputTimeUnit) + " = 1 message every " + (latencyBetweenTasks / 1000) + "us");
        printStream.printf("%-48s", format(Locale.ROOT, "End to End: (%,d)", endToEndHistogram.totalCount()));
        printStream.println(endToEndHistogram.toMicrosFormat());
        if (!jlbhOptions.disableTailLatencyAdvisory && !abortTestRun.get()
                && endToEndHistogram.totalCount() >= jlbhOptions.iterations) {
            TailLatencyAdvisory.report(endToEndHistogram, run + 1, printStream);
        }


        if (additionHistograms.size() > 0) {
            additionHistograms.forEach((key, value) -> {
                List<double[]> ds = additionalPercentileRuns.computeIfAbsent(key,
                        i -> new ArrayList<>());
                ds.add(value.getPercentiles());
//                if (value.totalCount() != jlbhOptions.iterations)
//                    warning = " WARNING " + value.totalCount() + "!=" + jlbhOptions.iterations;
                printStream.printf("%-48s", format(Locale.ROOT, "%s (%,d)", key, value.totalCount()));
                printStream.println(value.toMicrosFormat());
            });
        }
        if (jlbhOptions.recordOSJitter) {
            printStream.printf("%-48s", format(Locale.ROOT, "OS Jitter (%,d)", osJitterHistogram.totalCount()));
            printStream.println(osJitterHistogram.toMicrosFormat());
        }
        printStream.println(padUntil("----", 100, '-'));

        jlbhOptions.jlbhTask.runComplete();

        noResultsReturned.set(0);
        runsCompleted++;
        additionHistograms.values().forEach(Histogram::reset);
        endToEndHistogram.reset();
        osJitterMonitor.reset();
    }

    /**
     * Watchdog loop: every ten seconds, abort if neither the sample count nor the run count has
     * changed for longer than {@link JLBHOptions#timeout(long)}. Progress is measured from when the
     * watchdog starts, using {@link System#nanoTime()}. A change in either direction counts as
     * progress because {@link #endOfRun(int, long, AffinityReport.Source, AffinityLock)} resets the sample count. Exits when
     * interrupted by {@link #stopTimeoutChecker()}.
     */
    private void checkSampleTimeout() {
        final long timeoutNs = TimeUnit.MILLISECONDS.toNanos(jlbhOptions.timeout);
        int previousRuns = runsCompleted;
        long previousSampleCount = 0;
        long lastProgress = System.nanoTime();

        try {
            while (!Thread.currentThread().isInterrupted()) {
                Thread.sleep(Math.min(10_000L, jlbhOptions.timeout));

                final int runs = runsCompleted;
                final long received = receivedWithTimeout.get();
                final long issued = issuedWithTimeout.get();
                final long now = System.nanoTime();
                if (runs != previousRuns || received != previousSampleCount || received >= issued) {
                    previousRuns = runs;
                    previousSampleCount = received;
                    lastProgress = now;
                } else if (now - lastProgress >= timeoutNs) {
                    synchronized (sampleTimeoutLock) {
                        if (!sampleTimeoutStopped) {
                            printStream.printf("Sample timed out. Missing %,d of %,d issued results (%,d received, including warm-up). Aborting test...%n",
                                    issued - received, issued, received);
                            abort();
                        }
                    }
                    return;
                }
            }
        } catch (InterruptedException e) {
            // stopTimeoutChecker interrupts this dedicated thread; preserve the signal on exit.
            Thread.currentThread().interrupt();
        }
    }

    private void cleanupEventLoopResources() {
        cleanupEventLoopResources(true);
    }

    private void cleanupEventLoopResources(boolean releaseLease) {
        Throwable first = null;
        try {
            stopTimeoutChecker();
        } catch (Throwable t) {
            first = t;
        }
        try {
            osJitterMonitor.terminate();
        } catch (Throwable t) {
            if (first == null)
                first = t;
            else
                first.addSuppressed(t);
        }
        if (releaseLease) {
            try {
                releaseHostLease();
            } catch (Throwable t) {
                if (first == null)
                    first = t;
                else
                    first.addSuppressed(t);
            }
        }
        if (first != null)
            throw Jvm.rethrow(first);
    }

    /**
     * Call this instead of {@link #start()} to run JLBH using an external
     * {@link EventLoop}. The warmup and benchmark handlers are registered with
     * the supplied event loop so that all work executes on that loop's thread.
     * The caller manages the event loop. Once the measured handler is installed,
     * removing it or stopping the loop also stops this benchmark's jitter monitor.
     * <p>
     * When {@link JLBHOptions#hostLock(boolean)} is enabled, the host lock is
     * acquired on the calling thread before {@link JLBHTask#init(JLBH)} and
     * released on the event loop thread after the last run, or when the loop
     * finishes the handler.
     *
     * @param eventLoop the loop to attach the JLBH handlers to
     * @throws UnsupportedOperationException if coordinated omission accounting is disabled
     */
    public void eventLoopHandler(@NotNull EventLoop eventLoop) {
        if (jlbhOptions.exactPacing)
            throw new IllegalArgumentException("exactPacing is supported by JLBH.start() only");
        if (!jlbhOptions.accountForCoordinatedOmission)
            throw new UnsupportedOperationException();
        acquireHostLeaseIfEnabled();
        WarmupHandler warmup = null;
        boolean warmupSubmitted = false;
        boolean handedToEventLoop = false;
        Throwable primary = null;
        try {
            startTimeoutCheckerIfRequired();
            initStartOSJitterMonitor(AffinityReport.Source.REGISTERING);
            warmup = new WarmupHandler();
            warmupSubmitted = true;
            eventLoop.addHandler(warmup);
            Jvm.pause(100);
            waitForWarmupToComplete(System.currentTimeMillis(), eventLoop);
            checkWarmupCaller(eventLoop);
            if (abortTestRun.get() || Thread.currentThread().isInterrupted()
                    || eventLoop.isStopped() || eventLoop.isClosed())
                throw new IllegalStateException("Benchmark aborted or timed out before warm-up completed");
            eventLoop.addHandler(new JLBHEventHandler());
            checkLeaseHandover(eventLoop);
            handedToEventLoop = true;
        } catch (Throwable t) {
            primary = t;
            throw t;
        } finally {
            // otherwise the event loop thread releases the lease after the last run, or when the loop stops
            if (!handedToEventLoop) {
                // the warm-up handler may still be on the loop; stop it from issuing more tasks
                if (warmupSubmitted)
                    abortTestRun.set(true);
                // Stop issuing tasks without interrupting the shared event loop.
                boolean deferRelease = warmup != null && warmup.cancelAndDeferReleaseIfRunning();
                try {
                    cleanupEventLoopResources(!deferRelease);
                } catch (Throwable cleanupFailure) {
                    if (primary != null) primary.addSuppressed(cleanupFailure);
                    else throw Jvm.rethrow(cleanupFailure);
                }
            }
        }
    }

    private void consumeResults() {
        if (resultConsumer != null) {
            final JLBHResult.ProbeResult endToEndProbeResult = new ImmutableProbeResult(percentileRuns);
            final Map<String, ImmutableProbeResult> additionalProbeResults = additionalPercentileRuns.entrySet()
                    .stream()
                    .collect(Collectors.toMap(
                            Map.Entry::getKey,
                            probe -> new ImmutableProbeResult(probe.getValue())));
            List<double[]> percentileRuns = Collections.singletonList(osJitterHistogram.getPercentiles());
            ImmutableProbeResult osJitter = new ImmutableProbeResult(percentileRuns);
            resultConsumer.accept(new ImmutableJLBHResult(endToEndProbeResult, additionalProbeResults, osJitter));
        }
    }

    /**
     * Print a human readable summary of percentile data for a probe.
     * <p>
     * The supplied {@code appendable} receives a table showing the percentile
     * latencies for each run followed by the percentage variation of those
     * values. The first line contains a header in the following form
     * (padded to 100 characters):
     *
     * <pre>
     * -------------------------------- SUMMARY (label) us -------------------------
     * Percentile       run1         run2         run3  % Variation
     * 50.0:            8.07         8.07         6.10        17.69
     * ...
     * worst:          12.56        12.56        10.61        10.93
     * ----
     * </pre>
     *
     * Each percentile value is printed in microseconds with two decimal places,
     * using {@code '.'} as the decimal separator whatever the default locale.
     * Every header ends in the same column as the values below it.
     * The final column displays the percentage variation between the largest and
     * smallest values present in the row. The number of {@code run} columns is
     * determined by {@link JLBHOptions#runs}.
     *
     * @param label          descriptive name of the probe being summarised
     * @param percentileRuns list of percentile arrays for each run (values in
     *                       nanoseconds)
     * @param appendable     destination for the generated summary text
     * @throws IORuntimeException if writing to {@code appendable} fails
     */
    public void printPercentilesSummary(
            String label,
            @NotNull List<double[]> percentileRuns,
            Appendable appendable) {
        try {
            appendable.append(
                            padUntil("-------------------------------- SUMMARY (" + label + ") " + timeUnitToString(TimeUnit.MICROSECONDS) + " ----", 100, '-'))
                    .append("\n");
            double[] percentiles = Histogram.percentilesFor(jlbhOptions.iterations);
            boolean skipFirst = percentiles.length > 3;
            if (jlbhOptions.skipFirstRun == JLBHOptions.SKIP_FIRST_RUN.SKIP) {
                skipFirst = true;
            } else if (jlbhOptions.skipFirstRun == JLBHOptions.SKIP_FIRST_RUN.NO_SKIP) {
                skipFirst = false;
            }
            PercentileSummary percentileSummary = new PercentileSummary(skipFirst, percentileRuns, percentiles);

            appendable.append(generateRunSummaryHeader(jlbhOptions.runs)).append('\n');
            percentileSummary.forEachRow((percentile, values, variance) -> {
                try {
                    appendable.append(formatPercentile(percentile));
                    for (double value : values) {
                        appendable.append(format(Locale.ROOT, VALUE_FORMAT + " ", value));
                    }
                    appendable.append(format(Locale.ROOT, VALUE_FORMAT + "%n", variance));
                } catch (IOException e) {
                    throw new IORuntimeException("Error writing percentile summary", e);
                }
            });
            appendable.append(padUntil("----", 100, '-'))
                    .append("\n");
        } catch (IOException e) {
            throw Jvm.rethrow(e);
        }
    }

    /**
     * Format the label of one summary row, e.g. {@code "99.99997:"}, padded with
     * spaces to {@link #PERCENTILE_LABEL_WIDTH} characters.
     *
     * <p>Percentages are rounded to six decimal places. Longer labels retain
     * all their characters, including the trailing colon.</p>
     */
    private String formatPercentile(double percentile) {
        String s;
        if (percentile == 1) {
            s = "worst";
        } else {
            double p2 = Math.round(percentile * 1e8) / 1e6;
            s = Double.toString(p2);
        }
        return padUntil(s + ":", PERCENTILE_LABEL_WIDTH, ' ').toString();
    }

    /**
     * Append a printf style pattern for one percentile row to {@code sb}.
     *
     * <p>The pattern starts with the already formatted percentile label
     * supplied in {@code pr} and then adds a {@code %12.2f} placeholder for
     * each run followed by one additional {@code %12.2f} for the variance. The
     * row is terminated with {@code %n}. This pattern can later be passed to
     * {@link String#format(String, Object...)} or a {@code printf} method to
     * render the values.</p>
     *
     * @param sb   builder receiving the pattern
     * @param pr   formatted percentile label (e.g. {@code "99.9:"})
     * @param runs number of run value placeholders to append
     */
    private void addPrToPrint(@NotNull StringBuilder sb, String pr, int runs) {
        sb.append(pr);
        for (int i = 0; i < runs; i++) {
            sb.append("%12.2f ");
        }
        sb.append("%12.2f");
        sb.append("%n");
    }

    /**
     * Build the header of the summary table. Each {@code runN} heading, and the
     * final {@code % Variation} heading, is right aligned so that it ends in the
     * same column as the {@link #VALUE_FORMAT} values printed below it.
     */
    private String generateRunSummaryHeader(int runs) {
        StringBuilder sb = new StringBuilder();
        sb.append("Percentile");
        int end = PERCENTILE_LABEL_WIDTH;
        for (int i = 1; i <= runs + 1; i++) {
            end += VALUE_WIDTH;
            appendRightAligned(sb, i <= runs ? "run" + i : "% Variation", end);
            end++; // the space after each value
        }
        return sb.toString();
    }

    private static void appendRightAligned(StringBuilder sb, String heading, int end) {
        sb.append(' ');
        while (sb.length() + heading.length() < end)
            sb.append(' ');
        sb.append(heading);
    }

    private String timeUnitToString(@NotNull TimeUnit timeUnit) {
        switch (timeUnit) {
            case NANOSECONDS:
                return "ns";
            case MICROSECONDS:
                return "us";
            case MILLISECONDS:
                return "ms";
            case SECONDS:
                return "s";
            case MINUTES:
                return "min";
            case HOURS:
                return "h";
            case DAYS:
                return "day";
            default:
                throw new IllegalArgumentException("Unrecognized time unit value '" + timeUnit + "'");
        }
    }

    /**
     * Records a duration sample expressed in nanoseconds.
     *
     * @param durationNs duration of the event in nanoseconds
     */
    @Override
    public void sampleNanos(long durationNs) {
        sample(durationNs);
    }

    /**
     * Record a latency sample and manage warm-up state.
     *
     * <p>The first {@code jlbhOptions.warmUpIterations} calls are treated as the
     * warm-up phase. Samples taken during this period are added to the internal
     * histogram but are discarded once the warm-up is complete. When the warm-up
     * count is reached the histograms are cleared, {@code warmUpComplete} is set
     * and subsequent samples contribute to the benchmark results.</p>
     *
     * @param durationNs latency in nanoseconds
     */
    public void sample(long durationNs) {
        if (jlbhOptions.timeout > 0)
            receivedWithTimeout.incrementAndGet();
        final long results = noResultsReturned.incrementAndGet();
        if (results < jlbhOptions.warmUpIterations && !warmedUp) {
            endToEndHistogram.sample(durationNs);
            return;
        }
        if (results == jlbhOptions.warmUpIterations && !warmedUp) {
            warmedUp = true;
            endToEndHistogram.reset();
            if (!additionHistograms.isEmpty()) {
                additionHistograms.values().forEach(Histogram::reset);
            }
            warmUpComplete.set(true);
            return;
        }
        endToEndHistogram.sample(durationNs);
    }

    /**
     * Create the histogram used for all probes in JLBH.
     * <p>
     * The default histogram starts at 100 ns and covers 35 doublings with
     * 256 buckets per doubling. A latency below 100 ns contributes to the
     * total sample count without incrementing a bucket.
     * </p>
     *
     * @return newly configured {@link Histogram}
     */
    @NotNull
    protected Histogram createHistogram() {
        return new Histogram(35, 8, 100);
    }

    /**
     * Background thread that measures scheduling jitter introduced by the
     * operating system. It repeatedly samples {@code System.nanoTime()} and
     * records any gap larger than {@link JLBHOptions#recordJitterGreaterThanNs}
     * into {@link #osJitterHistogram}. The monitor can optionally be bound to a
     * dedicated CPU when {@link JLBHOptions#jitterAffinity} is enabled and runs
     * until {@link #terminate()} is invoked.
     */
    private final class OSJitterMonitor extends Thread {
        final AtomicBoolean reset = new AtomicBoolean(false);
        final AtomicBoolean running = new AtomicBoolean(true);

        /**
         * Monitor loop that samples {@code System.nanoTime()} to detect scheduling
         * delays.
         * <p>
         * The thread first clears any inherited affinity and, when
         * {@link JLBHOptions#jitterAffinity} is enabled, locks itself to a core
         * using {@link AffinityLock}. It then repeatedly measures the gap between
         * successive {@code nanoTime()} calls, recording values that exceed the
         * configured {@link JLBHOptions#recordJitterGreaterThanNs} threshold into
         * {@link #osJitterHistogram}. The histogram may be cleared via
         * {@link #reset()} and the loop terminates when {@link #terminate()} sets
         * {@code running} to {@code false}. Approximately once a minute the
         * thread pauses briefly to avoid monopolising the CPU.
         */
        @Override
        public void run() {
            // make sure this thread is not bound by its parent.
            Affinity.setAffinity(AffinityLock.BASE_AFFINITY);
            @Nullable AffinityLock affinityLock = null;
            if (jlbhOptions.jitterAffinity) {
                printStream.println("Jitter thread running with affinity.");
                affinityLock = AffinityLock.acquireLock();
            }

            try {
                long lastTime = System.nanoTime(), start = lastTime;
                //noinspection InfiniteLoopStatement
                while (running.get()) {
                    if (reset.compareAndSet(true, false)) {
                        osJitterHistogram.reset();
                        lastTime = System.nanoTime();
                    }
                    for (int i = 0; i < 1000; i++) {
                        long time = System.nanoTime();
                        if (time - lastTime > jlbhOptions.recordJitterGreaterThanNs) {
                            osJitterHistogram.sampleNanos(time - lastTime);
                        }
                        lastTime = time;
                    }
                    if (lastTime > start + 60e9)
                        Jvm.pause(1);
                }
            } finally {
                if (affinityLock != null)
                    affinityLock.release();
            }
        }

        /**
         * Request that the jitter histogram be cleared and monitoring restarted
         * from the current time.
         * <p>
         * Calling this method only sets a flag; the histogram is actually
         * cleared by the monitor thread on its next iteration.
         * </p>
         */
        void reset() {
            reset.set(true);
        }

        /**
         * Stop the jitter monitoring thread. The thread will exit once the
         * current loop iteration completes.
         */
        void terminate() {
            running.set(false);
        }
    }

    /**
     * {@link EventHandler} used when {@link #eventLoopHandler(EventLoop)} is
     * called. It drives the benchmark from within the provided event loop,
     * invoking the configured {@link JLBHTask} at the configured rate and
     * managing progression through the iterations and runs. Once all runs are
     * complete it triggers result reporting and removes itself from the event
     * loop by throwing an {@link InvalidEventHandlerException}.
     */
    private final class JLBHEventHandler implements EventHandler {
        private int run;
        private long iteration, i;
        private long runStart;
        private long nextInvokeTime;
        private boolean waitingForEndOfRun = false;
        private boolean completed = false;
        private long lastPrint;

        JLBHEventHandler() {
            resetTime(false);
            this.lastPrint = nextInvokeTime;
        }

        private void resetTime(boolean redrawInterval) {
            runStart = System.currentTimeMillis();
            long initialGap = redrawInterval
                    ? latencyDistributor.apply(latencyBetweenTasks)
                    : latencyBetweenTasks;
            nextInvokeTime = System.nanoTime() + initialGap;
        }

        /**
         * Drive the benchmark state machine.
         * <p>
         * The handler has two states controlled by {@code waitingForEndOfRun}:
         * scheduling iterations and waiting for a run to finish.
         * </p>
         * <ul>
         *     <li><b>Scheduling iterations</b> – when not waiting for a run to
         *     finish the handler invokes the {@link JLBHTask} at
         *     {@code nextInvokeTime}. After each invocation counters are
         *     updated and once all iterations have been scheduled the handler
         *     switches to the waiting state.</li>
         *     <li><b>Waiting for completion</b> – when all iterations of the
         *     current run are scheduled the handler waits until the end to end
         *     histogram contains {@code jlbhOptions.iterations} samples. The
         *     run is then finalised and either the next run is started or, if
         *     the last run has completed, results are reported and the handler
         *     removes itself from the event loop by throwing an
         *     {@link InvalidEventHandlerException}.</li>
         * </ul>
         *
         * @return {@code true} if an iteration was executed, otherwise
         * {@code false}
         * @throws InvalidEventHandlerException if the benchmark has completed
         *                                      all runs and the handler should
         *                                      be removed from the loop
         */
        @Override
        public boolean action() throws InvalidEventHandlerException {
            if (completed || abortTestRun.get()) {
                cleanupEventLoopResources();
                throw new InvalidEventHandlerException("completed or aborted");
            }
            boolean busy = false;
            final long iterations = jlbhOptions.iterations;

            if (!waitingForEndOfRun) {
                long now = System.nanoTime();
                if (now >= nextInvokeTime) {
                    issueTask(nextInvokeTime);
                    ++iteration;
                    busy = true;

                    if (i >= iterations - 1) {
                        waitingForEndOfRun = true;
                        i = 0;
                        run++;
                    } else {
                        nextInvokeTime += latencyDistributor.apply(latencyBetweenTasks);
                        i++;
                    }

                    if (i % 16 == 0 && i % mod == 0 && nextInvokeTime > lastPrint + length) {
                        printStream.printf("... run %,d out of %,d%n", i, iterations);
                        lastPrint = nextInvokeTime;
                    }
                }
            } else {
                if (endToEndHistogram.totalCount() >= iterations) {
                    endOfRun(run - 1, runStart, AffinityReport.Source.EVENT_LOOP, null);
                    if (run == jlbhOptions.runs) {
                        completed = true;
                        try {
                            stopTimeoutChecker();
                            endOfAllRuns();
                        } finally {
                            cleanupEventLoopResources();
                        }
                        throw new InvalidEventHandlerException();
                    }
                    resetTime(true);
                    waitingForEndOfRun = false;
                }
            }

            if (abortTestRun.get()) {
                cleanupEventLoopResources();
                throw new InvalidEventHandlerException("aborted");
            }
            return busy;
        }

        @Override
        public void loopFinished() {
            cleanupEventLoopResources();
        }
    }

    /**
     * Handler executed before the benchmark runs to perform warm-up iterations.
     * <p>
     * Each call to {@link #action()} invokes the benchmark task once. When the
     * configured number of warm-up iterations has been reached the handler
     * throws {@link InvalidEventHandlerException#reusable()} which removes it
     * from the event loop and allows the main benchmark handler to start.
     */
    private final class WarmupHandler implements EventHandler {
        private static final int IDLE = 0, IN_TASK = 1, CANCELLED = 2;
        private final AtomicInteger leaseState = hostLease == null ? null : new AtomicInteger(IDLE);
        private int iteration;

        private boolean cancelAndDeferReleaseIfRunning() {
            // A running callback owns the lease until it exits. Never block or interrupt the loop.
            return leaseState != null && leaseState.getAndSet(CANCELLED) == IN_TASK;
        }

        @Override
        public boolean action() throws InvalidEventHandlerException {
            if (abortTestRun.get() || iteration >= jlbhOptions.warmUpIterations) {
                warmupSchedulingComplete = !abortTestRun.get();
                throw InvalidEventHandlerException.reusable();
            }
            if (leaseState == null)
                return issueWarmup();
            if (!leaseState.compareAndSet(IDLE, IN_TASK))
                throw InvalidEventHandlerException.reusable();
            try {
                return issueWarmup();
            } finally {
                if (!leaseState.compareAndSet(IN_TASK, IDLE))
                    releaseHostLease();
            }
        }

        private boolean issueWarmup() {
            issueTask(System.nanoTime());
            ++iteration;
            return true;
        }

        @Override
        public void loopStarted() {
            // capture the thread that the warmup is executing on.  When JLBH
            // runs using an {@link EventLoop} this handler is invoked on the
            // loop's thread rather than the thread that created the JLBH
            // instance.  Storing it allows {@link #abort()} and interruption
            // checks to operate on the correct thread.
            testThread = Thread.currentThread();
        }

        @Override
        public void loopFinished() {
            // Only tell the waiting caller. Do not call abort(): it would interrupt this thread,
            // which belongs to the caller's event loop and may run other handlers.
            if (!warmupSchedulingComplete)
                abortTestRun.set(true);
        }
    }
}
