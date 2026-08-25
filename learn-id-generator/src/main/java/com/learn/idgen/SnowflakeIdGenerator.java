package com.learn.idgen;

import java.time.Clock;
import java.util.concurrent.atomic.LongAdder;

/**
 * Per-namespace Snowflake. Logical time never decreases; sequence overflow carries into time.
 * Failed {@code nextId()} calls do not mutate generator state.
 */
final class SnowflakeIdGenerator implements IdGenerator {

    private final IdLayout layout;
    private final int namespaceId;
    private final int workerId;
    private final Clock clock;
    private final ClockGuard clockGuard;

    private long lastLogicalTime;
    private int sequence;
    private boolean initialized;
    private boolean closed;

    private final LongAdder generated = new LongAdder();
    private final LongAdder logicalStepForward = new LongAdder();
    private final LongAdder clockBehind = new LongAdder();

    SnowflakeIdGenerator(
            IdLayout layout,
            int namespaceId,
            int workerId,
            Clock clock,
            ClockGuard clockGuard,
            long restoredExclusiveUpperBound) {
        this.layout = layout;
        this.namespaceId = namespaceId;
        this.workerId = workerId;
        this.clock = clock;
        this.clockGuard = clockGuard;
        if (restoredExclusiveUpperBound > 0L) {
            this.lastLogicalTime = restoredExclusiveUpperBound - 1L;
            this.sequence = layout.maxSequence();
            this.initialized = true;
        }
    }

    synchronized void close() {
        closed = true;
    }

    @Override
    public synchronized long nextId() {
        if (closed) {
            throw new IdGeneratorClosedException();
        }
        while (true) {
            Slot slot = peekSlot();
            long delta = deltaOrThrow(slot.logicalTime);
            if (clockGuard != null) {
                clockGuard.ensureLeased(slot.logicalTime);
            }
            if (closed) {
                throw new IdGeneratorClosedException();
            }
            long id = layout.encode(delta, namespaceId, workerId, slot.sequence);
            commit(slot);
            if (id == 0L) {
                continue;
            }
            generated.increment();
            return id;
        }
    }

    private Slot peekSlot() {
        long wall = clock.millis();
        if (!initialized) {
            return new Slot(wall, 0, false, false);
        }
        if (wall < lastLogicalTime) {
            return advance(lastLogicalTime, sequence, true);
        }
        if (wall > lastLogicalTime) {
            return new Slot(wall, 0, false, false);
        }
        return advance(lastLogicalTime, sequence, false);
    }

    private Slot advance(long time, int seq, boolean behind) {
        long nextSequence = (seq & 0xFFFF_FFFFL) + 1L;
        if (nextSequence > (layout.maxSequence() & 0xFFFF_FFFFL)) {
            long nextTime;
            try {
                nextTime = Math.addExact(time, 1L);
            } catch (ArithmeticException ex) {
                throw new TimestampOverflowException("logical time overflow", ex);
            }
            return new Slot(nextTime, 0, behind, true);
        }
        return new Slot(time, (int) nextSequence, behind, false);
    }

    private long deltaOrThrow(long logical) {
        long delta;
        try {
            delta = Math.subtractExact(logical, layout.epochMillis());
        } catch (ArithmeticException ex) {
            throw new TimestampOverflowException(
                    "clock " + logical + " minus epoch " + layout.epochMillis() + " overflows",
                    ex);
        }
        if (delta < 0) {
            throw new TimestampOverflowException(
                    "clock " + logical + " is before epoch " + layout.epochMillis());
        }
        if (delta > layout.maxDelta()) {
            throw new TimestampOverflowException(
                    "timestamp delta " + delta + " exceeds max " + layout.maxDelta());
        }
        return delta;
    }

    private void commit(Slot slot) {
        lastLogicalTime = slot.logicalTime;
        sequence = slot.sequence;
        initialized = true;
        if (slot.clockBehind) {
            clockBehind.increment();
        }
        if (slot.stepForward) {
            logicalStepForward.increment();
        }
    }

    @Override
    public IdComponents parse(long id) {
        return layout.decode(id);
    }

    @Override
    public long generatedCount() {
        return generated.sum();
    }

    @Override
    public long logicalStepForwardCount() {
        return logicalStepForward.sum();
    }

    @Override
    public long clockBehindCount() {
        return clockBehind.sum();
    }

    private record Slot(long logicalTime, int sequence, boolean clockBehind, boolean stepForward) {}
}
