/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.jlbh;

import net.openhft.affinity.Affinity;
import net.openhft.affinity.AffinityLock;
import net.openhft.chronicle.core.Jvm;
import net.openhft.chronicle.core.annotation.SingleThreaded;
import org.jetbrains.annotations.NotNull;

import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/**
 * Data structure to store the options to pass into the JLBH constructor
 */
@SingleThreaded
public class JLBHOptions {
    int throughput = 10_000;

    LatencyDistributor latencyDistributor = LatencyDistributors.NORMAL;

    TimeUnit throughputTimeUnit = TimeUnit.SECONDS;
    boolean accountForCoordinatedOmission = true;
    boolean exactPacing;
    int recordJitterGreaterThanNs = 1_000;
    boolean recordOSJitter = true;
    int warmUpIterations = Jvm.compileThreshold() * 6 / 5;
    int runs = 3;
    long iterations = 100_000;
    JLBHTask jlbhTask;
    int pauseAfterWarmupMS = Math.toIntExact(durationDefault("jlbh.pauseAfterWarmupMS", 100L, 0));
    boolean disableTailLatencyAdvisory = Jvm.getBoolean("jlbh.disableTailLatencyAdvisory");
    boolean disableGcAfterWarmup = Jvm.getBoolean("jlbh.disableGcAfterWarmup");
    long gcAfterWarmupTimeoutMS = durationDefault("jlbh.gcAfterWarmupTimeoutMS", 10_000L, 1);
    @NotNull
    SKIP_FIRST_RUN skipFirstRun = SKIP_FIRST_RUN.NOT_SET;
    boolean jitterAffinity;
    Supplier<AffinityLock> acquireLock = Affinity::acquireLock;
    long timeout;
    boolean hostLock = Jvm.getBoolean(JLBHHostLock.ENABLED_PROPERTY, false);
    long hostLockTimeoutMillis = JLBHHostLock.defaultTimeoutMillis();

    boolean recordHostInfo = Jvm.getBoolean("jlbh.recordHostInfo");
    /**
     * Opt in to diagnostic host snapshots before task initialisation and after each run.
     * Records go to the configured PrintStream; result objects and CSV are unchanged.
     * Sensors are sampled outside measured iterations and may report unknown. A snapshot
     * is context, not proof of an idle host or stable CPU placement. Disabled by default.
     *
     * @param recordHostInfo whether to collect and print host context; overrides jlbh.recordHostInfo (default false)
     * @return this options instance
     */
    public JLBHOptions recordHostInfo(boolean recordHostInfo) {
        this.recordHostInfo = recordHostInfo;
        return this;
    }

    /**
     * Suppress the post-run tail-ratio advisory. The default comes from
     * jlbh.disableTailLatencyAdvisory (false when unset); this setter overrides it.
     * No advisory is emitted unless a supported ratio strictly exceeds its threshold.
     */
    public JLBHOptions disableTailLatencyAdvisory(boolean disable) {
        this.disableTailLatencyAdvisory = disable;
        return this;
    }

    /**
     * Number of iterations per second to be pushed through the benchmark
     *
     * @param throughput defaults to 10,000
     * @return Instance of the JLBHOptions to be used in the builder pattern.
     */
    @NotNull
    public JLBHOptions throughput(int throughput) {
        return throughput(throughput, TimeUnit.SECONDS);
    }

    /**
     * Number of iterations per time unit to be pushed through the benchmark
     *
     * @param throughput         defaults to 10,000
     * @param throughputTimeUnit defaults to {@code TimeUnit.SECOND}
     * @return Instance of the JLBHOptions to be used in the builder pattern.
     */
    @NotNull
    public JLBHOptions throughput(int throughput, TimeUnit throughputTimeUnit) {
        this.throughput = throughput;
        this.throughputTimeUnit = throughputTimeUnit;
        return this;
    }

    /**
     * Allow the distribution to be altered pseudo-randomly
     *
     * @param latencyDistributor function to take the average latency and multiply it by a function.
     */
    public JLBHOptions latencyDistributor(LatencyDistributor latencyDistributor) {
        this.latencyDistributor = latencyDistributor;
        return this;
    }

    /**
     * Determines whether the start time is the time the event was supposed to have happened
     * (i.e. accounting for co-ordinated omission) or whether the the start time is just
     * the a factor of the throughput (i.e. not accounting for co-ordinated omission).
     *
     * @param accountForCoordinatedOmission defaults to true
     * @return Instance of the JLBHOptions to be used in the builder pattern.
     */
    @NotNull
    public JLBHOptions accountForCoordinatedOmission(boolean accountForCoordinatedOmission) {
        this.accountForCoordinatedOmission = accountForCoordinatedOmission;
        return this;
    }

    /**
     * Keep the offered deadlines on the original schedule for each measured run.
     * Each interval from the latency distributor is added to the previous deadline.
     * Late offers are issued in order with their original timestamps. Defaults to false.
     * Supported by {@link JLBH#start()} with coordinated-omission accounting enabled.
     */
    @NotNull
    public JLBHOptions exactPacing(boolean enabled) {
        exactPacing = enabled;
        return this;
    }

    /**
     * Determines how much jitter to record.
     *
     * @param recordJitterGreaterThanNs Defaults to 1000
     * @return Instance of the JLBHOptions to be used in the builder pattern.
     */
    @NotNull
    public JLBHOptions recordJitterGreaterThanNs(int recordJitterGreaterThanNs) {
        this.recordJitterGreaterThanNs = recordJitterGreaterThanNs;
        return this;
    }

    /**
     * Determines whether or not to record jitter
     *
     * @param recordOSJitter Defaults to true
     * @return Instance of the JLBHOptions to be used in the builder pattern.
     */
    @NotNull
    public JLBHOptions recordOSJitter(boolean recordOSJitter) {
        this.recordOSJitter = recordOSJitter;
        return this;
    }

    /**
     * Determines how many warmup iterations to perform.
     * Warm-up iterations are continuous. Zero skips warm-up invocations;
     * the normal post-warm-up pause and task notification still occur before
     * measurement, in both direct and event-loop modes.
     *
     * @param warmUp non-negative number of warm-up invocations
     * @throws IllegalArgumentException if the count is negative
     * @return Instance of the JLBHOptions to be used in the builder pattern.
     */
    @NotNull
    public JLBHOptions warmUpIterations(int warmUp) {
        if (warmUp < 0)
            throw new IllegalArgumentException("warmUpIterations must be non-negative: " + warmUp);
        this.warmUpIterations = warmUp;
        return this;
    }

    /**
     * Number of runs of the benchmark
     *
     * @param runs Defaults to 3
     * @return Instance of the JLBHOptions to be used in the builder pattern.
     */
    @NotNull
    public JLBHOptions runs(int runs) {
        this.runs = runs;
        return this;
    }

    /**
     * Number of iterations of the benchmark not including warmup.
     *
     * @param iterations Defaults to 100,000
     * @return Instance of the JLBHOptions to be used in the builder pattern.
     */
    @NotNull
    public JLBHOptions iterations(int iterations) {
        this.iterations = iterations;
        return this;
    }

    /**
     * Variant of {@link #iterations(int)} that accepts a {@code long} so that
     * iteration counts greater than {@code Integer#MAX_VALUE} can be specified.
     *
     * @param iterations total number of iterations to run
     * @return Instance of the JLBHOptions to be used in the builder pattern.
     */
    @NotNull
    public JLBHOptions iterations(long iterations) {
        this.iterations = iterations;
        return this;
    }

    /**
     * The latency benchmark to be run.
     *
     * @return Instance of the JLBHOptions to be used in the builder pattern.
     */
    @NotNull
    public JLBHOptions jlbhTask(JLBHTask JLBHTask) {
        this.jlbhTask = JLBHTask;
        return this;
    }

    /**
     * Pause after warm-up GC completion and before the warmedUp callback and measurement.
     *
     * @param pauseMS non-negative pause in ms; defaults to 100, zero disables only the pause
     * @return Instance of the JLBHOptions to be used in the builder pattern.
     */
    @NotNull
    public JLBHOptions pauseAfterWarmupMS(int pauseMS) {
        if (pauseMS < 0)
            throw new IllegalArgumentException("pauseAfterWarmupMS must be non-negative");
        this.pauseAfterWarmupMS = pauseMS;
        return this;
    }

    /**
     * Request System.gc() after warm-up and await reclamation of a weak marker before
     * the post-warm-up pause. Enabled by default. Disable explicitly for experiments
     * that must retain warm-up garbage or JVMs that ignore explicit GC requests.
     *
     * @param disabled true to skip both request and wait; overrides jlbh.disableGcAfterWarmup (default false)
     * @return this options instance
     */
    public JLBHOptions disableGcAfterWarmup(boolean disabled) {
        this.disableGcAfterWarmup = disabled;
        return this;
    }

    /**
     * Bound the marker reclamation wait after System.gc() returns. This does not bound time
     * spent inside System.gc(). Failure to observe completion refuses measurement.
     *
     * @param timeoutMS positive milliseconds; defaults to 10,000
     * @return this options instance
     */
    public JLBHOptions gcAfterWarmupTimeoutMS(long timeoutMS) {
        if (timeoutMS <= 0)
            throw new IllegalArgumentException("gcAfterWarmupTimeoutMS must be positive");
        this.gcAfterWarmupTimeoutMS = timeoutMS;
        return this;
    }

    /**
     * Option to skip first run from being included in the variation statistics.
     *
     * @param skip default to true if runs greater than 3
     * @return Instance of the JLBHOptions to be used in the builder pattern.
     */
    @NotNull
    public JLBHOptions skipFirstRun(boolean skip) {
        skipFirstRun = skip ? SKIP_FIRST_RUN.SKIP : SKIP_FIRST_RUN.NO_SKIP;
        return this;
    }

    /**
     * Should the jitter thread set affinity or not
     *
     * @param jitterAffinity default is false
     * @return Instance of the JLBHOptions to be used in the builder pattern.
     */
    @NotNull
    public JLBHOptions jitterAffinity(boolean jitterAffinity) {
        this.jitterAffinity = jitterAffinity;
        return this;
    }

    /**
     * Sets the supplier used to acquire an {@link AffinityLock} when the
     * benchmark starts.
     *
     * @param acquireLock supplier that provides the lock, defaults to
     *                    {@code Affinity::acquireLock}
     * @return Instance of the JLBHOptions to be used in the builder pattern.
     */
    public JLBHOptions acquireLock(Supplier<AffinityLock> acquireLock) {
        this.acquireLock = acquireLock;
        return this;
    }

    /**
     * Sets the maximum time to wait for the next sample to be produced.
     * <p>
     * If no additional samples are recorded within the specified number of
     * milliseconds the running benchmark is aborted. A value of {@code 0}
     * disables the timeout check.
     * <p>
     * Progress is checked every ten seconds from the start of {@link JLBH#start()},
     * so an abort can come up to ten seconds after the timeout has elapsed. The end of a
     * run also counts as progress. The check stops when {@link JLBH#start()} returns and is
     * not applied by {@link JLBH#eventLoopHandler}.
     *
     * @param timeout timeout in milliseconds
     * @return Instance of the JLBHOptions to be used in the builder pattern.
     */
    public JLBHOptions timeout(long timeout) {
        this.timeout = timeout;
        return this;
    }

    /**
     * Hold a host-wide {@link JLBHHostLock} for the whole run, from before {@link JLBHTask#init(JLBH)} until after
     * {@link JLBHTask#complete()}, so concurrent JLBH runs on one host, in any JVM, queue instead of overlapping.
     * Defaults to {@code -Djlbh.hostLock}, which is {@code false} when unset.
     *
     * @param hostLock {@code true} to serialise this run with other host-locked runs
     * @return Instance of the JLBHOptions to be used in the builder pattern.
     */
    public JLBHOptions hostLock(boolean hostLock) {
        this.hostLock = hostLock;
        return this;
    }

    /**
     * Maximum time to wait for the host lock before {@link JLBH#start()} throws an
     * {@link IllegalStateException} naming the holder. Defaults to {@code -Djlbh.hostLock.timeoutSecs} (3600 s).
     *
     * @param timeoutMillis 0 fails at once if the lock is held; a negative value waits indefinitely
     * @return Instance of the JLBHOptions to be used in the builder pattern.
     */
    public JLBHOptions hostLockTimeoutMillis(long timeoutMillis) {
        this.hostLockTimeoutMillis = timeoutMillis;
        return this;
    }

    private static long durationDefault(String property, long fallback, long minimum) {
        long value = Jvm.getLong(property, fallback);
        if (value < minimum)
            throw new IllegalArgumentException(property + " must be >= " + minimum);
        return value;
    }

    @Override
    public String toString() {
        final StringBuffer sb = new StringBuffer("JLBHOptions{");
        sb.append("runs=").append(runs);
        sb.append(", iterations=").append(iterations);
        sb.append(", warmUpIterations=").append(warmUpIterations);
        sb.append(", pauseAfterWarmupMS=").append(pauseAfterWarmupMS);
        sb.append(", disableGcAfterWarmup=").append(disableGcAfterWarmup);
        sb.append(", gcAfterWarmupTimeoutMS=").append(gcAfterWarmupTimeoutMS);
        sb.append(", accountForCoordinatedOmission=").append(accountForCoordinatedOmission);
        if (exactPacing) sb.append(", exactPacing=true");
        sb.append(", skipFirstRun=").append(skipFirstRun);
        sb.append(", recordOSJitter=").append(recordOSJitter);
        sb.append(", recordJitterGreaterThanNs=").append(recordJitterGreaterThanNs);
        sb.append(", throughput=").append(throughput);
        sb.append(", throughputTimeUnit=").append(throughputTimeUnit);
        sb.append(", latencyDistributor=").append(latencyDistributor);
        sb.append(", jitterAffinity=").append(jitterAffinity);
        sb.append(", timeout=").append(timeout);
        sb.append(", hostLock=").append(hostLock);
        sb.append(", hostLockTimeoutMillis=").append(hostLockTimeoutMillis);
        sb.append(", jlbhTask=").append(jlbhTask);
        sb.append(", acquireLock=").append(acquireLock);
        sb.append('}');
        return sb.toString();
    }

    /**
     * Options controlling whether the results of the first run are included
     * when calculating run-to-run variation.
     * <ul>
     *     <li>{@link #NOT_SET} - behaviour is chosen automatically based on the
     *     number of runs (the first run is skipped if there are more than three
     *     runs).</li>
     *     <li>{@link #SKIP} - always skip the first run.</li>
     *     <li>{@link #NO_SKIP} - always include the first run.</li>
     * </ul>
     */
    enum SKIP_FIRST_RUN {
        NOT_SET, SKIP, NO_SKIP
    }
}
