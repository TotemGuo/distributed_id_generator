package com.learn.idgen;

import java.io.IOException;
import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Persists an exclusive logical-time lease. The hot path only hits disk when the in-memory
 * range is exhausted, so a crash cannot reuse times that were never reserved on disk.
 *
 * <p>Renewal takes a JVM lock keyed by {@link Path#toRealPath()} plus an OS file lock, then
 * stores {@code max(disk, local, requested)}. {@link OverlappingFileLockException} is never
 * downgraded to an unlocked write. Durability uses {@code FileChannel.force(true)} and dual
 * replicas ({@code .state} plus {@code .state.bak}). A missing primary is recovered from the
 * backup and is never treated as first start. If at least one replica is valid, a missing,
 * corrupt, out of range, behind, or identity-mismatched sibling is not silent: the guard logs
 * and rewrites both files. Stale {@code .tmp} files from a crash between {@code force} and
 * {@code move} are deleted while the worker lock is held; cleanup failures log a warning and
 * do not block start. Existing {@code .state}, {@code .bak}, and {@code .lock} paths that are
 * symbolic links or otherwise not regular files are rejected. The state directory must be
 * writable only by this application. Power-loss guarantees still depend on the OS and volume.
 */
public final class ClockGuard implements AutoCloseable {

    private static final Logger LOG = System.getLogger(ClockGuard.class.getName());
    private static final ConcurrentHashMap<Path, CountedLock> JVM_LOCKS = new ConcurrentHashMap<>();

    static final String STATE_MAGIC = "learn-idgen.clock-guard.v2";

    private static final Set<String> STATE_FIELDS =
            Set.of(
                    "epochMillis",
                    "timeBits",
                    "namespaceBits",
                    "workerBits",
                    "sequenceBits",
                    "workerId",
                    "exclusiveBound");

    public static final String DEFAULT_DIR_NAME = ".learn-id-generator";
    public static final Duration DEFAULT_LEASE = Duration.ofSeconds(1);

    private final Path stateFile;
    private final Path bakFile;
    private final Path lockFile;
    private final Path lockKey;
    private final CountedLock countedLock;
    private final long leaseMillis;
    private final long exclusiveCap;
    private final LayoutIdentity identity;
    private long exclusiveUpperBound;
    private boolean closed;

    public ClockGuard(Path directory, int workerId, Duration lease, IdLayout layout) {
        if (directory == null) {
            throw new InvalidIdGeneratorConfigException("clock-guard directory must not be null");
        }
        if (layout == null) {
            throw new InvalidIdGeneratorConfigException("layout must not be null");
        }
        if (workerId < 0 || workerId > layout.maxWorkerId()) {
            throw new InvalidIdGeneratorConfigException(
                    "workerId " + workerId + " out of range 0.." + layout.maxWorkerId());
        }
        this.leaseMillis = requireLeaseMillis(lease);
        try {
            Math.addExact(layout.epochMillis(), this.leaseMillis);
        } catch (ArithmeticException ex) {
            throw new InvalidIdGeneratorConfigException(
                    "clock-guard lease is too large for epoch " + layout.epochMillis(), ex);
        }
        this.identity = LayoutIdentity.from(layout, workerId);
        this.exclusiveCap =
                Math.addExact(Math.addExact(layout.epochMillis(), layout.maxDelta()), 1L);
        Path realDir = resolveRealDirectory(directory);
        this.stateFile = realDir.resolve("v1." + workerId + ".state");
        this.bakFile = realDir.resolve("v1." + workerId + ".state.bak");
        this.lockFile = realDir.resolve("v1." + workerId + ".state.lock");
        this.lockKey = this.lockFile;
        this.countedLock = acquireJvmLock(this.lockKey);
        try {
            this.exclusiveUpperBound = loadOrClaim();
        } catch (RuntimeException ex) {
            releaseJvmLock(this.lockKey);
            throw ex;
        }
        LOG.log(
                Level.INFO,
                "ClockGuard opened file={0} exclusiveUpperBound={1} leaseMillis={2} exclusiveCap={3}",
                stateFile,
                exclusiveUpperBound,
                leaseMillis,
                exclusiveCap);
    }

    static long requireLeaseMillis(Duration lease) {
        if (lease == null || lease.isNegative() || lease.isZero()) {
            throw new InvalidIdGeneratorConfigException("clock-guard lease must be positive");
        }
        long millis;
        try {
            millis = lease.toMillis();
        } catch (ArithmeticException ex) {
            throw new InvalidIdGeneratorConfigException("clock-guard lease is too large", ex);
        }
        if (millis < 1L) {
            throw new InvalidIdGeneratorConfigException(
                    "clock-guard lease must be at least 1ms, got " + lease);
        }
        return millis;
    }

    public static Path defaultDirectory() {
        return Path.of(System.getProperty("user.home"), DEFAULT_DIR_NAME);
    }

    static int jvmLockTableSize() {
        return JVM_LOCKS.size();
    }

    /**
     * Exclusive upper bound of logical time reserved on disk. {@code 0} means a claimed file
     * with no millisecond leased yet.
     */
    public synchronized long exclusiveUpperBound() {
        return exclusiveUpperBound;
    }

    /**
     * Ensures {@code logicalTime} is covered by a persisted exclusive upper bound.
     */
    public synchronized void ensureLeased(long logicalTime) {
        if (closed) {
            throw new IdGeneratorClosedException();
        }
        if (covered(logicalTime)) {
            return;
        }
        countedLock.lock.lock();
        try {
            renewUnderLock(logicalTime);
        } finally {
            countedLock.lock.unlock();
        }
    }

    private void renewUnderLock(long logicalTime) {
        if (closed) {
            throw new IdGeneratorClosedException();
        }
        try (FileChannel lockChannel = openLockChannel()) {
            try (FileLock ignored = lockChannel.lock()) {
                applyRenewal(logicalTime);
            } catch (OverlappingFileLockException ex) {
                throw new IdGeneratorException(
                        "clock-guard file is already locked in this JVM via another path: " + lockFile,
                        ex);
            }
        } catch (IOException ex) {
            throw new IdGeneratorException("cannot lock clock-guard file: " + lockFile, ex);
        }
    }

    /**
     * Loads the on-disk bound under the JVM lock and OS file lock. Neither replica present is
     * first start (claim bound 0). A present but unreadable replica is never treated as first
     * start. {@link OverlappingFileLockException} is never downgraded to an unlocked write.
     */
    private long loadOrClaim() {
        countedLock.lock.lock();
        try {
            try (FileChannel lockChannel = openLockChannel()) {
                try (FileLock ignored = lockChannel.lock()) {
                    sweepStaleTempFiles();
                    Recovery recovered = recoverBound();
                    if (recovered.bound != null) {
                        repairIfNeeded(recovered, recovered.bound);
                        return recovered.bound;
                    }
                    persistLocked(0L);
                    return 0L;
                } catch (OverlappingFileLockException ex) {
                    throw new IdGeneratorException(
                            "clock-guard file is already locked in this JVM via another path: "
                                    + lockFile,
                            ex);
                }
            } catch (IOException ex) {
                throw new InvalidIdGeneratorConfigException(
                        "cannot lock clock-guard file: " + lockFile, ex);
            }
        } finally {
            countedLock.lock.unlock();
        }
    }

    private void applyRenewal(long logicalTime) {
        Recovery disk = recoverBound();
        if (disk.bound != null) {
            exclusiveUpperBound = Math.max(exclusiveUpperBound, disk.bound);
        }
        if (covered(logicalTime)) {
            repairIfNeeded(disk, exclusiveUpperBound);
            return;
        }
        long requested = nextExclusiveBound(logicalTime);
        long merged = Math.max(exclusiveUpperBound, requested);
        if (disk.needsRepair) {
            logReplicaRepair(disk, merged);
        }
        persistLocked(merged);
        exclusiveUpperBound = merged;
    }

    private boolean covered(long logicalTime) {
        return logicalTime < exclusiveUpperBound;
    }

    private long nextExclusiveBound(long logicalTime) {
        long desired;
        try {
            desired = Math.addExact(logicalTime, leaseMillis);
        } catch (ArithmeticException ex) {
            desired = exclusiveCap;
        }
        if (desired > exclusiveCap) {
            try {
                desired = Math.addExact(logicalTime, 1L);
            } catch (ArithmeticException ex) {
                desired = exclusiveCap;
            }
        }
        if (desired > exclusiveCap) {
            desired = exclusiveCap;
        }
        if (desired <= logicalTime) {
            try {
                desired = Math.addExact(logicalTime, 1L);
            } catch (ArithmeticException ex) {
                throw new TimestampOverflowException("logical time overflow while leasing", ex);
            }
            if (desired > exclusiveCap) {
                throw new TimestampOverflowException(
                        "logical time " + logicalTime + " exceeds layout exclusive cap " + exclusiveCap);
            }
        }
        return desired;
    }

    /**
     * Returns the max valid exclusive bound from {@code .state} and {@code .state.bak}, or a
     * recovery with a null bound when neither replica exists. Disaster recovery: a valid replica
     * is enough to continue, and {@link Recovery#needsRepair} is set when a sibling is missing,
     * corrupt, out of range, behind, or identity-mismatched. No valid replica while any file
     * exists is never first start.
     */
    private Recovery recoverBound() {
        Long best = null;
        boolean present = false;
        int existing = 0;
        boolean divergent = false;
        InvalidIdGeneratorConfigException firstCorrupt = null;
        for (Path replica : new Path[] {stateFile, bakFile}) {
            if (!Files.exists(replica, LinkOption.NOFOLLOW_LINKS)) {
                continue;
            }
            if (!Files.isRegularFile(replica, LinkOption.NOFOLLOW_LINKS)) {
                throw new InvalidIdGeneratorConfigException(
                        "clock-guard path must be a regular file, not a symbolic link or special"
                                + " file: "
                                + replica);
            }
            present = true;
            existing++;
            Parsed parsed;
            try {
                parsed = parseStrict(replica);
            } catch (InvalidIdGeneratorConfigException ex) {
                if (firstCorrupt == null) {
                    firstCorrupt = ex;
                }
                continue;
            }
            if (!identity.equals(parsed.identity)) {
                if (firstCorrupt == null) {
                    firstCorrupt =
                            new InvalidIdGeneratorConfigException(
                                    "clock-guard file layout/worker does not match this generator: file="
                                            + parsed.identity
                                            + " actual="
                                            + identity);
                }
                continue;
            }
            if (parsed.bound < 0L || parsed.bound > exclusiveCap) {
                if (firstCorrupt == null) {
                    firstCorrupt =
                            new InvalidIdGeneratorConfigException(
                                    "clock-guard exclusiveBound "
                                            + parsed.bound
                                            + " is outside 0.."
                                            + exclusiveCap
                                            + ": "
                                            + replica);
                }
                continue;
            }
            if (best != null && parsed.bound != best) {
                divergent = true;
            }
            best = best == null ? parsed.bound : Math.max(best, parsed.bound);
        }
        if (best != null) {
            boolean needsRepair = firstCorrupt != null || existing < 2 || divergent;
            return new Recovery(best, needsRepair, firstCorrupt);
        }
        if (present) {
            throw firstCorrupt != null
                    ? firstCorrupt
                    : new InvalidIdGeneratorConfigException(
                            "clock-guard replicas exist but none are valid: " + stateFile);
        }
        return Recovery.absent();
    }

    private void repairIfNeeded(Recovery recovery, long exclusiveBound) {
        if (!recovery.needsRepair) {
            return;
        }
        logReplicaRepair(recovery, exclusiveBound);
        persistLocked(exclusiveBound);
    }

    private void logReplicaRepair(Recovery recovery, long exclusiveBound) {
        String message =
                "ClockGuard recovered exclusiveBound="
                        + exclusiveBound
                        + "; replicas were missing, inconsistent, or unreadable. Rewriting both"
                        + " files: "
                        + stateFile
                        + " and "
                        + bakFile;
        if (recovery.firstCorrupt != null) {
            LOG.log(Level.WARNING, message, recovery.firstCorrupt);
        } else {
            LOG.log(Level.INFO, message);
        }
    }

    private Parsed parseStrict(Path file) {
        String raw;
        try {
            raw = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException ex) {
            throw new InvalidIdGeneratorConfigException("cannot read clock-guard file: " + file, ex);
        }
        String[] lines = raw.split("\\R", -1);
        int n = lines.length;
        if (n > 0 && lines[n - 1].isEmpty()) {
            n--;
        }
        if (n != 1 + STATE_FIELDS.size()) {
            throw new InvalidIdGeneratorConfigException(
                    "clock-guard file must have magic plus "
                            + STATE_FIELDS.size()
                            + " fields: "
                            + file);
        }
        if (!STATE_MAGIC.equals(lines[0])) {
            throw new InvalidIdGeneratorConfigException(
                    "incompatible clock-guard file (expected "
                            + STATE_MAGIC
                            + "): "
                            + file);
        }
        Map<String, String> fields = new LinkedHashMap<>();
        for (int i = 1; i < n; i++) {
            String line = lines[i];
            int eq = line.indexOf('=');
            if (eq <= 0) {
                throw new InvalidIdGeneratorConfigException("malformed clock-guard line: " + line);
            }
            String name = line.substring(0, eq);
            String value = line.substring(eq + 1);
            if (!STATE_FIELDS.contains(name)) {
                throw new InvalidIdGeneratorConfigException(
                        "unknown clock-guard field '" + name + "': " + file);
            }
            if (fields.containsKey(name)) {
                throw new InvalidIdGeneratorConfigException(
                        "duplicate clock-guard field '" + name + "': " + file);
            }
            if (value.isBlank()) {
                throw new InvalidIdGeneratorConfigException(
                        "clock-guard file missing " + name + ": " + file);
            }
            fields.put(name, value);
        }
        if (!fields.keySet().equals(STATE_FIELDS)) {
            throw new InvalidIdGeneratorConfigException(
                    "clock-guard file fields do not match protocol: " + file);
        }
        LayoutIdentity onDisk = LayoutIdentity.fromFields(fields, file);
        try {
            long bound = Long.parseLong(fields.get("exclusiveBound"));
            return new Parsed(onDisk, bound);
        } catch (NumberFormatException ex) {
            throw new InvalidIdGeneratorConfigException(
                    "clock-guard exclusiveBound is not an integer: " + file, ex);
        }
    }

    private void persistLocked(long exclusiveBound) {
        sweepStaleTempFiles();
        byte[] payload = renderState(exclusiveBound).getBytes(StandardCharsets.UTF_8);
        // Write backup first so a crash while replacing the primary cannot look like first start.
        installReplica(bakFile, payload);
        installReplica(stateFile, payload);
        forceDirectory(stateFile.getParent());
    }

    /**
     * Deletes leftover {@code v1.{worker}.state.<uuid>.tmp} / {@code .state.bak.<uuid>.tmp} files
     * from a crash between {@code force} and {@code move}. Must run while the worker OS lock is
     * held so an in-flight write from this process is never visible as a stale name.
     */
    private void sweepStaleTempFiles() {
        Path dir = stateFile.getParent();
        if (dir == null || !Files.isDirectory(dir)) {
            return;
        }
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
            for (Path path : stream) {
                if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                        && isStaleReplicaTemp(path)) {
                    deleteBestEffort(path);
                }
            }
        } catch (IOException ex) {
            LOG.log(Level.WARNING, "ClockGuard cannot scan stale temp files in " + dir, ex);
        }
    }

    private boolean isStaleReplicaTemp(Path path) {
        String name = path.getFileName().toString();
        return isReplicaTempName(name, stateFile) || isReplicaTempName(name, bakFile);
    }

    private static boolean isReplicaTempName(String name, Path replica) {
        String prefix = replica.getFileName() + ".";
        if (!name.startsWith(prefix) || !name.endsWith(".tmp")) {
            return false;
        }
        String middle = name.substring(prefix.length(), name.length() - ".tmp".length());
        try {
            UUID.fromString(middle);
            return true;
        } catch (IllegalArgumentException ex) {
            return false;
        }
    }

    private void installReplica(Path dest, byte[] payload) {
        rejectUnsafeExistingPath(dest);
        Path tmp =
                dest.resolveSibling(dest.getFileName() + "." + UUID.randomUUID() + ".tmp");
        try (FileChannel channel =
                FileChannel.open(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            ByteBuffer buffer = ByteBuffer.wrap(payload);
            while (buffer.hasRemaining()) {
                channel.write(buffer);
            }
            channel.force(true);
        } catch (IOException ex) {
            deleteBestEffort(tmp);
            throw new IdGeneratorException("cannot write clock-guard file: " + dest, ex);
        }
        try {
            try {
                Files.move(
                        tmp,
                        dest,
                        StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ex) {
                Files.move(tmp, dest, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException ex) {
            deleteBestEffort(tmp);
            throw new IdGeneratorException("cannot replace clock-guard file: " + dest, ex);
        }
    }

    private String renderState(long exclusiveBound) {
        return STATE_MAGIC
                + System.lineSeparator()
                + "epochMillis="
                + identity.epochMillis
                + System.lineSeparator()
                + "timeBits="
                + identity.timeBits
                + System.lineSeparator()
                + "namespaceBits="
                + identity.namespaceBits
                + System.lineSeparator()
                + "workerBits="
                + identity.workerBits
                + System.lineSeparator()
                + "sequenceBits="
                + identity.sequenceBits
                + System.lineSeparator()
                + "workerId="
                + identity.workerId
                + System.lineSeparator()
                + "exclusiveBound="
                + exclusiveBound
                + System.lineSeparator();
    }

    private static String requireField(Map<String, String> fields, String name, Path file) {
        String value = fields.get(name);
        if (value == null || value.isBlank()) {
            throw new InvalidIdGeneratorConfigException(
                    "clock-guard file missing " + name + ": " + file);
        }
        return value;
    }

    private FileChannel openLockChannel() throws IOException {
        rejectUnsafeExistingPath(lockFile);
        return FileChannel.open(
                lockFile,
                StandardOpenOption.CREATE,
                StandardOpenOption.WRITE,
                LinkOption.NOFOLLOW_LINKS);
    }

    private static void rejectUnsafeExistingPath(Path path) {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
            throw new InvalidIdGeneratorConfigException(
                    "clock-guard path must be a regular file, not a symbolic link or special file: "
                            + path);
        }
    }

    private static Path resolveRealDirectory(Path directory) {
        try {
            Path created = Files.createDirectories(directory.toAbsolutePath().normalize());
            return created.toRealPath();
        } catch (IOException ex) {
            throw new InvalidIdGeneratorConfigException(
                    "cannot resolve clock-guard directory: " + directory, ex);
        }
    }

    private static CountedLock acquireJvmLock(Path key) {
        return JVM_LOCKS.compute(
                key,
                (ignored, existing) -> {
                    CountedLock lock = existing == null ? new CountedLock() : existing;
                    lock.refs++;
                    return lock;
                });
    }

    private static void releaseJvmLock(Path key) {
        JVM_LOCKS.computeIfPresent(
                key,
                (ignored, existing) -> {
                    existing.refs--;
                    return existing.refs == 0 ? null : existing;
                });
    }

    private static void forceDirectory(Path directory) {
        if (directory == null) {
            return;
        }
        try (FileChannel channel = FileChannel.open(directory, StandardOpenOption.READ)) {
            channel.force(true);
        } catch (IOException ignored) {
            // Directory fsync is not portable (notably Windows). File contents are already forced.
        }
    }

    private static void deleteBestEffort(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ex) {
            LOG.log(Level.WARNING, "ClockGuard cannot delete " + path, ex);
        }
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        releaseJvmLock(lockKey);
    }

    private static final class CountedLock {
        private final ReentrantLock lock = new ReentrantLock();
        private int refs;
    }

    private record Parsed(LayoutIdentity identity, long bound) {}

    private record Recovery(
            Long bound, boolean needsRepair, InvalidIdGeneratorConfigException firstCorrupt) {

        static Recovery absent() {
            return new Recovery(null, false, null);
        }
    }

    private record LayoutIdentity(
            long epochMillis,
            int timeBits,
            int namespaceBits,
            int workerBits,
            int sequenceBits,
            int workerId) {

        static LayoutIdentity from(IdLayout layout, int workerId) {
            return new LayoutIdentity(
                    layout.epochMillis(),
                    layout.timeBits(),
                    layout.namespaceBits(),
                    layout.workerBits(),
                    layout.sequenceBits(),
                    workerId);
        }

        static LayoutIdentity fromFields(Map<String, String> fields, Path file) {
            try {
                return new LayoutIdentity(
                        Long.parseLong(requireField(fields, "epochMillis", file)),
                        Integer.parseInt(requireField(fields, "timeBits", file)),
                        Integer.parseInt(requireField(fields, "namespaceBits", file)),
                        Integer.parseInt(requireField(fields, "workerBits", file)),
                        Integer.parseInt(requireField(fields, "sequenceBits", file)),
                        Integer.parseInt(requireField(fields, "workerId", file)));
            } catch (NumberFormatException ex) {
                throw new InvalidIdGeneratorConfigException(
                        "clock-guard identity fields are not integers: " + file, ex);
            }
        }
    }
}
