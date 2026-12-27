/*
 * Copyright 2013-2025 chronicle.software; SPDX-License-Identifier: Apache-2.0
 */
package net.openhft.chronicle.jlbh;

import net.openhft.affinity.Affinity;
import net.openhft.affinity.AffinityLock;

import java.lang.reflect.Method;
import java.time.Duration;
import java.time.Instant;
import java.util.Optional;
import java.util.function.IntSupplier;

/** Optional companion to the host record, sampled outside the timed iteration loop. */
final class AffinityReport {
    enum Source { BEFORE_ACQUIRE, REGISTERING, SUPPLIER, EVENT_LOOP }

    private static final String UNKNOWN = "unknown";
    private static final OwnerApi API = OwnerApi.load();

    private AffinityReport() { }

    static String line(String phase, int run, Source source, AffinityLock lock) {
        String state;
        String cpu = UNKNOWN;
        Object owner = null;
        switch (source) {
            case BEFORE_ACQUIRE: state = "before-acquire"; break;
            case REGISTERING: state = "registering"; break;
            case EVENT_LOOP:
                owner = API == null ? null : API.lookup(null);
                state = owner == null ? UNKNOWN : "allocated";
                break;
            case SUPPLIER:
                if (lock == null) {
                    state = "no-handle";
                } else if (!lock.isAllocated()) {
                    state = "unallocated";
                } else {
                    state = "allocated";
                    cpu = Integer.toString(lock.cpuId());
                    owner = API == null ? null : API.lookup(lock);
                }
                break;
            default: throw new AssertionError(source);
        }
        Instant now = Instant.now();
        String prefix = "Affinity: schema=1 phase=" + phase + " run=" + run + " captured_at=" + now
                + " reporting_native_tid=" + reportingTid(Affinity::getThreadId) + " reservation=" + state;
        if (owner != null) {
            try {
                Instant acquired = (Instant) API.acquiredAt.invoke(owner);
                Instant since = (Instant) API.ownerSince.invoke(owner);
                return prefix + " reserved_cpu=" + API.cpu.invoke(owner) + " owner_pid=" + positive(API.pid.invoke(owner))
                        + " owner_native_tid=" + positive(API.tid.invoke(owner)) + " acquired_at=" + acquired
                        + " owner_since=" + since + " reservation_age_ms=" + age(acquired, now)
                        + " owner_tenure_ms=" + age(since, now);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                // The base handle still provides its reserved CPU on older or restricted backends.
            }
        }
        return prefix + " reserved_cpu=" + cpu + " owner_pid=unknown owner_native_tid=unknown acquired_at=unknown"
                + " owner_since=unknown reservation_age_ms=unknown owner_tenure_ms=unknown";
    }

    static String reportingTid(IntSupplier sensor) {
        try {
            return positive(sensor.getAsInt());
        } catch (RuntimeException | LinkageError unavailable) {
            return UNKNOWN;
        }
    }

    private static String positive(Object number) {
        return ((Number) number).longValue() > 0 ? number.toString() : UNKNOWN;
    }

    static String age(Instant start, Instant now) {
        if (start.isAfter(now))
            return UNKNOWN;
        try {
            return Long.toString(Duration.between(start, now).toMillis());
        } catch (ArithmeticException overflow) {
            return UNKNOWN;
        }
    }

    // The managed Affinity release predates the owner API. Resolve it once, only for enabled reports.
    private static final class OwnerApi {
        final Method onHandle;
        final Method onThread;
        final Method cpu;
        final Method pid;
        final Method tid;
        final Method acquiredAt;
        final Method ownerSince;

        private OwnerApi() throws ReflectiveOperationException {
            Class<?> type = Class.forName("net.openhft.affinity.ReservationOwner", false, AffinityLock.class.getClassLoader());
            onHandle = AffinityLock.class.getMethod("reservationOwner");
            onThread = AffinityLock.class.getMethod("currentThreadReservation");
            cpu = type.getMethod("cpuId");
            pid = type.getMethod("processId");
            tid = type.getMethod("nativeThreadId");
            acquiredAt = type.getMethod("acquiredAt");
            ownerSince = type.getMethod("ownerSince");
        }

        static OwnerApi load() {
            try {
                return new OwnerApi();
            } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                return null;
            }
        }

        Object lookup(AffinityLock lock) {
            try {
                Method method = lock == null ? onThread : onHandle;
                return ((Optional<?>) method.invoke(lock)).orElse(null);
            } catch (ReflectiveOperationException | RuntimeException | LinkageError unavailable) {
                return null;
            }
        }
    }
}
