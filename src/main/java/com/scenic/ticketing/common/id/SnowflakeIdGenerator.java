package com.scenic.ticketing.common.id;

import com.scenic.ticketing.config.AppProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.concurrent.locks.ReentrantLock;

/**
 * 64-bit Snowflake ID generator (41-bit timestamp, 10-bit workerId, 12-bit sequence).
 * Thread-safe with ReentrantLock (virtual-thread friendly, avoids pinning synchronized monitors).
 */
@Component
public class SnowflakeIdGenerator {

    private static final long EPOCH = 1735689600000L; // 2025-01-01T00:00:00Z
    private static final long WORKER_ID_BITS = 10L;
    private static final long MAX_WORKER_ID = (1L << WORKER_ID_BITS) - 1;
    private static final long SEQUENCE_BITS = 12L;
    private static final long SEQUENCE_MASK = (1L << SEQUENCE_BITS) - 1;
    private static final long WORKER_ID_SHIFT = SEQUENCE_BITS;
    private static final long TIMESTAMP_SHIFT = SEQUENCE_BITS + WORKER_ID_BITS;

    private final long workerId;
    private final ReentrantLock lock = new ReentrantLock();
    private long lastTimestamp = -1L;
    private long sequence = 0L;

    @Autowired
    public SnowflakeIdGenerator(AppProperties properties) {
        this(properties.getWorkerId());
    }

    public SnowflakeIdGenerator(long workerId) {
        if (workerId < 0 || workerId > MAX_WORKER_ID) {
            throw new IllegalArgumentException("workerId must be between 0 and " + MAX_WORKER_ID);
        }
        this.workerId = workerId;
    }

    public long nextId() {
        lock.lock();
        try {
            long current = System.currentTimeMillis();
            if (current < lastTimestamp) {
                long offset = lastTimestamp - current;
                if (offset <= 5) {
                    current = waitNextMillis(lastTimestamp);
                } else {
                    throw new IllegalStateException("Clock moved backwards by " + offset + "ms");
                }
            }
            if (current == lastTimestamp) {
                sequence = (sequence + 1) & SEQUENCE_MASK;
                if (sequence == 0) {
                    current = waitNextMillis(lastTimestamp);
                }
            } else {
                sequence = 0L;
            }
            lastTimestamp = current;
            return ((current - EPOCH) << TIMESTAMP_SHIFT) | (workerId << WORKER_ID_SHIFT) | sequence;
        } finally {
            lock.unlock();
        }
    }

    public String nextPrefixed(String prefix) {
        return prefix + nextId();
    }

    private long waitNextMillis(long lastTs) {
        long ts = System.currentTimeMillis();
        while (ts <= lastTs) {
            Thread.onSpinWait();
            ts = System.currentTimeMillis();
        }
        return ts;
    }
}
