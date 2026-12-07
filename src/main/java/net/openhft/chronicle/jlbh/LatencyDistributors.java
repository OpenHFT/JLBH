/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.jlbh;

import java.util.concurrent.ThreadLocalRandom;

/**
 * Predefined strategies used to vary the latency applied by JLBH.
 * <ul>
 *     <li>{@link #NORMAL} - return the supplied latency unchanged.</li>
 *     <li>{@link #RANDOM} - choose a value uniformly between one microsecond
 *     and roughly twice the average. The nominal interval must be at least
 *     1,000 ns and at most {@code Long.MAX_VALUE / 2 + 500}; at 1,000 ns the
 *     result is deterministically 1,000 ns. Larger supported intervals use the
 *     half-open range {@code [1000, 2 * averageLatencyNS - 1000)}.</li>
 *     <li>{@link #RANDOM2} - skewed random distribution that favours smaller
 *     values but can return up to about four times the average latency. The
 *     nominal interval must be at least 1,000 ns and at most
 *     {@code Long.MAX_VALUE / 4 + 1000}; at 1,000 ns the result is
 *     deterministically 1,000 ns, and all returned intervals are at least
 *     1,000 ns.</li>
 * </ul>
 */
public enum LatencyDistributors implements LatencyDistributor {
    NORMAL {
        @Override
        public long apply(long averageLatencyNS) {
            return averageLatencyNS;
        }
    },
    RANDOM {
        @Override
        public long apply(long averageLatencyNS) {
            validateRandomInterval(averageLatencyNS);
            if (averageLatencyNS == MIN_RANDOM_INTERVAL_NS)
                return MIN_RANDOM_INTERVAL_NS;
            return ThreadLocalRandom.current()
                    .nextLong(MIN_RANDOM_INTERVAL_NS, averageLatencyNS + (averageLatencyNS - MIN_RANDOM_INTERVAL_NS));
        }
    },
    RANDOM2 {
        @Override
        public long apply(long averageLatencyNS) {
            validateRandom2Interval(averageLatencyNS);
            if (averageLatencyNS == MIN_RANDOM_INTERVAL_NS)
                return MIN_RANDOM_INTERVAL_NS;
            final float f = ThreadLocalRandom.current().nextFloat();
            return MIN_RANDOM_INTERVAL_NS + (long) (4.0 * (averageLatencyNS - MIN_RANDOM_INTERVAL_NS) * f * f * f);
        }
    };

    static final long MIN_RANDOM_INTERVAL_NS = 1_000L;
    static final long MAX_RANDOM_INTERVAL_NS = Long.MAX_VALUE / 2 + 500L;
    static final long MAX_RANDOM2_INTERVAL_NS = Long.MAX_VALUE / 4 + MIN_RANDOM_INTERVAL_NS;

    static void validateRandomInterval(long averageLatencyNS) {
        if (averageLatencyNS < MIN_RANDOM_INTERVAL_NS || averageLatencyNS > MAX_RANDOM_INTERVAL_NS)
            throw new IllegalArgumentException("RANDOM nominal interval must be between "
                    + MIN_RANDOM_INTERVAL_NS + " and " + MAX_RANDOM_INTERVAL_NS + " ns: " + averageLatencyNS);
    }

    static void validateRandom2Interval(long averageLatencyNS) {
        if (averageLatencyNS < MIN_RANDOM_INTERVAL_NS || averageLatencyNS > MAX_RANDOM2_INTERVAL_NS)
            throw new IllegalArgumentException("RANDOM2 nominal interval must be between "
                    + MIN_RANDOM_INTERVAL_NS + " and " + MAX_RANDOM2_INTERVAL_NS + " ns: " + averageLatencyNS);
    }
}
