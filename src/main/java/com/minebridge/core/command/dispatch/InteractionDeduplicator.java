package com.minebridge.core.command.dispatch;

import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * Strict-capacity, wrap-safe, CAS-reserved interaction deduplicator.
 *
 * <p>Fails closed when {@code maxCapacity} is exhausted after bounded expired-entry eviction.
 */
public final class InteractionDeduplicator {

    public static final int DEFAULT_MAX_CAPACITY = 10_000;
    public static final long DEFAULT_TTL_NANOS = 30_000_000_000L;
    private static final int EVICTION_SCAN_LIMIT = 64;

    private record DedupEntry(long expiryNanos, long token) {
    }

    private final int maxCapacity;
    private final long ttlNanos;
    private final LongSupplier nanoTimeSource;
    private final ConcurrentHashMap<Long, DedupEntry> seenIds = new ConcurrentHashMap<>();
    private final AtomicInteger activeCount = new AtomicInteger(0);
    private final AtomicLong tokenGenerator = new AtomicLong(0L);

    public InteractionDeduplicator() {
        this(DEFAULT_MAX_CAPACITY, DEFAULT_TTL_NANOS, System::nanoTime);
    }

    public InteractionDeduplicator(int maxCapacity, long ttlNanos, LongSupplier nanoTimeSource) {
        if (maxCapacity <= 0) {
            throw new IllegalArgumentException("maxCapacity must be positive");
        }
        if (ttlNanos <= 0L) {
            throw new IllegalArgumentException("ttlNanos must be positive");
        }
        this.maxCapacity = maxCapacity;
        this.ttlNanos = ttlNanos;
        this.nanoTimeSource = Objects.requireNonNull(nanoTimeSource, "nanoTimeSource must not be null");
    }

    public enum AcquireOutcome {
        ADMITTED,
        DUPLICATE,
        CAPACITY_EXHAUSTED
    }

    public AcquireOutcome tryAcquire(long interactionId) {
        long nowNanos = nanoTimeSource.getAsLong();
        long newExpiry = nowNanos + ttlNanos;

        AtomicBoolean duplicate = new AtomicBoolean(false);
        AtomicBoolean reservedNew = new AtomicBoolean(false);
        AtomicBoolean exhausted = new AtomicBoolean(false);

        seenIds.compute(interactionId, (id, existing) -> {
            if (existing != null) {
                if (!isExpired(existing.expiryNanos(), nowNanos)) {
                    duplicate.set(true);
                    return existing;
                }
                // Expired replacement reuses the existing slot without changing activeCount.
                return new DedupEntry(newExpiry, tokenGenerator.incrementAndGet());
            }

            if (!tryReserveSlot(nowNanos)) {
                exhausted.set(true);
                return null;
            }
            reservedNew.set(true);
            return new DedupEntry(newExpiry, tokenGenerator.incrementAndGet());
        });

        if (duplicate.get()) {
            return AcquireOutcome.DUPLICATE;
        }
        if (exhausted.get()) {
            return AcquireOutcome.CAPACITY_EXHAUSTED;
        }
        if (reservedNew.get() && !seenIds.containsKey(interactionId)) {
            activeCount.decrementAndGet();
            return AcquireOutcome.CAPACITY_EXHAUSTED;
        }
        return AcquireOutcome.ADMITTED;
    }

    private boolean tryReserveSlot(long nowNanos) {
        while (true) {
            int current = activeCount.get();
            if (current >= maxCapacity) {
                if (evictExpired(nowNanos) > 0) {
                    continue;
                }
                return false;
            }
            if (activeCount.compareAndSet(current, current + 1)) {
                return true;
            }
        }
    }

    public int evictExpired(long nowNanos) {
        int evicted = 0;
        int scanned = 0;
        Iterator<Map.Entry<Long, DedupEntry>> iterator = seenIds.entrySet().iterator();
        while (iterator.hasNext() && scanned < EVICTION_SCAN_LIMIT) {
            scanned++;
            Map.Entry<Long, DedupEntry> entry = iterator.next();
            DedupEntry value = entry.getValue();
            if (isExpired(value.expiryNanos(), nowNanos)
                    && seenIds.remove(entry.getKey(), value)) {
                activeCount.decrementAndGet();
                evicted++;
            }
        }
        return evicted;
    }

    public int getActiveCount() {
        return activeCount.get();
    }

    private static boolean isExpired(long expiryNanos, long nowNanos) {
        return nowNanos - expiryNanos >= 0L;
    }
}
