package com.learn.idgen;

/**
 * Configurable Snowflake bit layout. Sign bit is always 0 so IDs are non-negative longs.
 * {@link #encode} may return 0 for the all-zero field tuple; generators skip that value so
 * {@code nextId()} is always strictly positive.
 *
 * <pre>
 * [1 sign=0][timeBits][namespaceBits][workerBits][sequenceBits] = 64
 * </pre>
 */
public final class IdLayout {

    public static final long DEFAULT_EPOCH_MILLIS = 1_704_067_200_000L;

    public static final int DEFAULT_TIME_BITS = 41;
    public static final int DEFAULT_NAMESPACE_BITS = 4;
    public static final int DEFAULT_WORKER_BITS = 8;
    public static final int DEFAULT_SEQUENCE_BITS = 10;

    /** Namespace, worker and sequence bit widths must fit a non-negative {@code int}. */
    public static final int MAX_INT_FIELD_BITS = 31;

    private final int timeBits;
    private final int namespaceBits;
    private final int workerBits;
    private final int sequenceBits;
    private final long epochMillis;

    private final int timestampShift;
    private final int namespaceShift;
    private final int workerShift;

    private final long maxDelta;
    private final int maxNamespaceId;
    private final int maxWorkerId;
    private final int maxSequence;

    public IdLayout(
            int timeBits, int namespaceBits, int workerBits, int sequenceBits, long epochMillis) {
        if (timeBits <= 0 || namespaceBits <= 0 || workerBits <= 0 || sequenceBits <= 0) {
            throw new InvalidIdGeneratorConfigException(
                    "timeBits, namespaceBits, workerBits, sequenceBits must be positive");
        }
        if (namespaceBits > MAX_INT_FIELD_BITS
                || workerBits > MAX_INT_FIELD_BITS
                || sequenceBits > MAX_INT_FIELD_BITS) {
            throw new InvalidIdGeneratorConfigException(
                    "namespaceBits, workerBits and sequenceBits must be <= " + MAX_INT_FIELD_BITS);
        }
        int allocated = 1 + timeBits + namespaceBits + workerBits + sequenceBits;
        if (allocated != 64) {
            throw new InvalidIdGeneratorConfigException(
                    "sign(1)+time+namespace+worker+sequence must equal 64, got " + allocated);
        }
        if (epochMillis <= 0L) {
            throw new InvalidIdGeneratorConfigException("epochMillis must be positive");
        }
        this.timeBits = timeBits;
        this.namespaceBits = namespaceBits;
        this.workerBits = workerBits;
        this.sequenceBits = sequenceBits;
        this.epochMillis = epochMillis;
        this.workerShift = sequenceBits;
        this.namespaceShift = workerBits + sequenceBits;
        this.timestampShift = namespaceBits + workerBits + sequenceBits;
        this.maxDelta = mask(timeBits);
        this.maxNamespaceId = (int) mask(namespaceBits);
        this.maxWorkerId = (int) mask(workerBits);
        this.maxSequence = (int) mask(sequenceBits);
        try {
            long lastIssuable = Math.addExact(epochMillis, maxDelta);
            // Exclusive lease bound is lastIssuable + 1; Long.MAX_VALUE cannot represent "last ms used".
            if (lastIssuable == Long.MAX_VALUE) {
                throw new InvalidIdGeneratorConfigException(
                        "epochMillis + maxDelta must be < Long.MAX_VALUE so an exclusive lease bound can be stored");
            }
        } catch (ArithmeticException ex) {
            throw new InvalidIdGeneratorConfigException(
                    "epochMillis + maxDelta overflows long: epoch=" + epochMillis, ex);
        }
    }

    private static long mask(int bits) {
        return (1L << bits) - 1;
    }

    public static IdLayout defaults() {
        return new IdLayout(
                DEFAULT_TIME_BITS,
                DEFAULT_NAMESPACE_BITS,
                DEFAULT_WORKER_BITS,
                DEFAULT_SEQUENCE_BITS,
                DEFAULT_EPOCH_MILLIS);
    }

    public long encode(long deltaMillis, int namespaceId, int workerId, int sequence) {
        if (deltaMillis < 0 || deltaMillis > maxDelta) {
            throw new TimestampOverflowException(
                    "timestamp delta out of range: " + deltaMillis + " max=" + maxDelta);
        }
        if (namespaceId < 0 || namespaceId > maxNamespaceId) {
            throw new InvalidIdGeneratorConfigException("namespaceId out of range: " + namespaceId);
        }
        if (workerId < 0 || workerId > maxWorkerId) {
            throw new InvalidIdGeneratorConfigException("workerId out of range: " + workerId);
        }
        if (sequence < 0 || sequence > maxSequence) {
            throw new InvalidIdGeneratorConfigException("sequence out of range: " + sequence);
        }
        return (deltaMillis << timestampShift)
                | ((long) namespaceId << namespaceShift)
                | ((long) workerId << workerShift)
                | (sequence & 0xFFFF_FFFFL);
    }

    public IdComponents decode(long id) {
        if (id < 0) {
            throw new InvalidIdGeneratorConfigException("id must be a non-negative long: " + id);
        }
        long delta = id >>> timestampShift;
        int namespaceId = (int) ((id >>> namespaceShift) & maxNamespaceId);
        int workerId = (int) ((id >>> workerShift) & maxWorkerId);
        int sequence = (int) (id & maxSequence);
        try {
            return new IdComponents(
                    Math.addExact(epochMillis, delta), namespaceId, workerId, sequence);
        } catch (ArithmeticException ex) {
            throw new TimestampOverflowException(
                    "epoch + delta overflows long: epoch=" + epochMillis + " delta=" + delta, ex);
        }
    }

    public int timeBits() {
        return timeBits;
    }

    public int namespaceBits() {
        return namespaceBits;
    }

    public int workerBits() {
        return workerBits;
    }

    public int sequenceBits() {
        return sequenceBits;
    }

    public long epochMillis() {
        return epochMillis;
    }

    public long maxDelta() {
        return maxDelta;
    }

    public int maxNamespaceId() {
        return maxNamespaceId;
    }

    public int maxWorkerId() {
        return maxWorkerId;
    }

    public int maxSequence() {
        return maxSequence;
    }

    @Override
    public String toString() {
        return "IdLayout{time="
                + timeBits
                + ", ns="
                + namespaceBits
                + ", worker="
                + workerBits
                + ", seq="
                + sequenceBits
                + ", epoch="
                + epochMillis
                + '}';
    }
}
