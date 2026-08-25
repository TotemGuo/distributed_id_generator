package com.learn.idgen;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LearnIdGeneratorTest {

    private static final long BASE = IdLayout.DEFAULT_EPOCH_MILLIS + 86_400_000L;

    @TempDir
    Path tempDir;

    private IdGeneratorProvider provider(MutableClock clock, int workerId) {
        return LearnIdGenerators.builder()
                .workerId(workerId)
                .namespace("order", 1)
                .namespace("user", 2)
                .clock(clock)
                .clockGuardDirectory(tempDir)
                .build();
    }

    @Test
    void singleThreadIdsAreUniqueAndPositive() {
        MutableClock clock = new MutableClock(BASE);
        try (IdGeneratorProvider provider = provider(clock, 7)) {
            Set<Long> ids = new HashSet<>();
            for (int i = 0; i < 10_000; i++) {
                long id = provider.nextId("order");
                assertTrue(id > 0);
                assertTrue(ids.add(id));
            }
        }
    }

    @Test
    void multiThreadSameNamespaceNoDuplicates() throws InterruptedException {
        MutableClock clock = new MutableClock(BASE);
        int threads = 8;
        int perThread = 20_000;
        Set<Long> ids = ConcurrentHashMap.newKeySet();
        try (IdGeneratorProvider provider = provider(clock, 3);
                ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            CountDownLatch start = new CountDownLatch(1);
            CountDownLatch done = new CountDownLatch(threads);
            for (int t = 0; t < threads; t++) {
                pool.execute(
                        () -> {
                            try {
                                start.await();
                                for (int i = 0; i < perThread; i++) {
                                    ids.add(provider.nextId("order"));
                                }
                            } catch (InterruptedException ex) {
                                Thread.currentThread().interrupt();
                            } finally {
                                done.countDown();
                            }
                        });
            }
            start.countDown();
            assertTrue(done.await(30, TimeUnit.SECONDS));
        }
        assertEquals(threads * perThread, ids.size());
    }

    @Test
    void namespacesDoNotCollideAndDecodeCorrectly() {
        MutableClock clock = new MutableClock(BASE);
        try (IdGeneratorProvider provider = provider(clock, 9)) {
            Set<Long> ids = new HashSet<>();
            for (int i = 0; i < 1_000; i++) {
                long orderId = provider.nextId("order");
                long userId = provider.nextId("user");
                assertTrue(ids.add(orderId));
                assertTrue(ids.add(userId));
                assertEquals(1, provider.get("order").parse(orderId).namespaceId());
                assertEquals(2, provider.get("user").parse(userId).namespaceId());
            }
        }
    }

    @Test
    void sequenceOverflowCarriesIntoLogicalTime() {
        MutableClock clock = new MutableClock(BASE);
        try (IdGeneratorProvider provider = provider(clock, 1)) {
            IdGenerator order = provider.get("order");
            int maxSeq = provider.layout().maxSequence();
            long last = 0;
            for (int i = 0; i <= maxSeq; i++) {
                last = order.nextId();
            }
            IdComponents full = order.parse(last);
            assertEquals(BASE, full.timestamp());
            assertEquals(maxSeq, full.sequence());

            long carried = order.nextId();
            IdComponents next = order.parse(carried);
            assertEquals(BASE + 1, next.timestamp());
            assertEquals(0, next.sequence());
            assertTrue(order.logicalStepForwardCount() >= 1);
        }
    }

    @Test
    void clockRollbackDoesNotDecreaseIds() {
        MutableClock clock = new MutableClock(BASE);
        try (IdGeneratorProvider provider = provider(clock, 1)) {
            long first = provider.nextId("order");
            clock.setMillis(BASE - 5_000);
            long second = provider.nextId("order");
            assertTrue(second > first);
            assertTrue(provider.get("order").clockBehindCount() >= 1);
        }
    }

    @Test
    void timestampOverflowIsRejected() {
        IdLayout shortLived = new IdLayout(8, 8, 16, 31, IdLayout.DEFAULT_EPOCH_MILLIS);
        MutableClock clock = new MutableClock(IdLayout.DEFAULT_EPOCH_MILLIS + 300);
        try (IdGeneratorProvider provider =
                LearnIdGenerators.builder()
                        .layout(shortLived)
                        .workerId(1)
                        .namespace("order", 1)
                        .clock(clock)
                        .clockGuardEnabled(false)
                        .build()) {
            assertThrows(TimestampOverflowException.class, () -> provider.nextId("order"));
        }
    }

    @Test
    void unknownNamespaceFails() {
        MutableClock clock = new MutableClock(BASE);
        try (IdGeneratorProvider provider = provider(clock, 1)) {
            assertThrows(UnknownNamespaceException.class, () -> provider.nextId("missing"));
        }
    }

    @Test
    void workerIdOutOfRangeFailsAtBuild() {
        assertThrows(
                InvalidIdGeneratorConfigException.class,
                () ->
                        LearnIdGenerators.builder()
                                .workerId(256)
                                .namespace("order", 1)
                                .clockGuardEnabled(false)
                                .build());
    }

    @Test
    void duplicateWorkerSameNamespaceCanCollide() {
        MutableClock clock = new MutableClock(BASE);
        try (IdGeneratorProvider a =
                        LearnIdGenerators.builder()
                                .workerId(4)
                                .namespace("order", 1)
                                .clock(clock)
                                .clockGuardEnabled(false)
                                .build();
                IdGeneratorProvider b =
                        LearnIdGenerators.builder()
                                .workerId(4)
                                .namespace("order", 1)
                                .clock(clock)
                                .clockGuardEnabled(false)
                                .build()) {
            assertEquals(a.nextId("order"), b.nextId("order"));
        }
    }

    @Test
    void differentWorkersDoNotCollide() {
        MutableClock clock = new MutableClock(BASE);
        try (IdGeneratorProvider a =
                        LearnIdGenerators.builder()
                                .workerId(4)
                                .namespace("order", 1)
                                .clock(clock)
                                .clockGuardEnabled(false)
                                .build();
                IdGeneratorProvider b =
                        LearnIdGenerators.builder()
                                .workerId(5)
                                .namespace("order", 1)
                                .clock(clock)
                                .clockGuardEnabled(false)
                                .build()) {
            assertNotEquals(a.nextId("order"), b.nextId("order"));
        }
    }

    @Test
    void clockGuardSurvivesRestartWithRewoundClock() {
        MutableClock clock = new MutableClock(BASE);
        long previous;
        try (IdGeneratorProvider provider = provider(clock, 11)) {
            previous = 0;
            for (int i = 0; i < 100; i++) {
                previous = provider.nextId("order");
            }
        }
        clock.setMillis(BASE - 10_000);
        try (IdGeneratorProvider restarted = provider(clock, 11)) {
            long next = restarted.nextId("order");
            assertTrue(next > previous);
            IdComponents decoded = restarted.get("order").parse(next);
            IdComponents before = restarted.get("order").parse(previous);
            assertTrue(decoded.timestamp() >= before.timestamp());
        }
    }

    @Test
    void nextIdIsStrictlyPositiveEvenForZeroNamespaceAndWorker() {
        MutableClock clock = new MutableClock(IdLayout.DEFAULT_EPOCH_MILLIS);
        try (IdGeneratorProvider provider =
                LearnIdGenerators.builder()
                        .workerId(0)
                        .namespace("order", 0)
                        .clock(clock)
                        .clockGuardEnabled(false)
                        .build()) {
            long id = provider.nextId("order");
            assertTrue(id > 0);
            IdComponents parts = provider.get("order").parse(id);
            assertEquals(0, parts.namespaceId());
            assertEquals(0, parts.workerId());
            assertTrue(parts.sequence() >= 1 || parts.timestamp() > IdLayout.DEFAULT_EPOCH_MILLIS);
        }
    }

    @Test
    void closeRejectsFurtherNextIdOnProviderAndSavedGenerator() {
        MutableClock clock = new MutableClock(BASE);
        IdGeneratorProvider provider = provider(clock, 1);
        IdGenerator saved = provider.get("order");
        long last = saved.nextId();
        provider.close();
        assertThrows(IdGeneratorClosedException.class, saved::nextId);
        assertThrows(IdGeneratorClosedException.class, () -> provider.nextId("order"));
        try (IdGeneratorProvider restarted = provider(clock, 1)) {
            long next = restarted.nextId("order");
            assertTrue(next > last);
        }
    }

    @Test
    void clockGuardLeaseRejectsSubMillisecondDuration() {
        assertThrows(
                InvalidIdGeneratorConfigException.class,
                () ->
                        LearnIdGenerators.builder()
                                .workerId(1)
                                .namespace("order", 1)
                                .clockGuardLease(java.time.Duration.ofNanos(1)));
    }

    @Test
    void workerIdProviderRejectsBlankNames() {
        assertThrows(InvalidIdGeneratorConfigException.class, () -> new WorkerIdProvider.Env(null));
        assertThrows(InvalidIdGeneratorConfigException.class, () -> new WorkerIdProvider.Env("  "));
        assertThrows(InvalidIdGeneratorConfigException.class, () -> new WorkerIdProvider.Hostname(null));
    }

    @Test
    void duplicateNamespaceIdsFailAtBuild() {
        assertThrows(
                InvalidIdGeneratorConfigException.class,
                () ->
                        LearnIdGenerators.builder()
                                .workerId(1)
                                .namespace("order", 1)
                                .namespace("user", 1)
                                .clockGuardEnabled(false)
                                .build());
    }

    @Test
    void sharedWorkerDoesNotRollBackLeaseOrDuplicateOnRestart() {
        long t1600 = IdLayout.DEFAULT_EPOCH_MILLIS + 1_600L;
        long t500 = IdLayout.DEFAULT_EPOCH_MILLIS + 500L;
        MutableClock clockA = new MutableClock(t1600);
        MutableClock clockB = new MutableClock(t500);
        long idA;
        try (IdGeneratorProvider a =
                LearnIdGenerators.builder()
                        .workerId(7)
                        .namespace("order", 1)
                        .clock(clockA)
                        .clockGuardDirectory(tempDir)
                        .build()) {
            idA = a.nextId("order");
            try (IdGeneratorProvider b =
                    LearnIdGenerators.builder()
                            .workerId(7)
                            .namespace("user", 2)
                            .clock(clockB)
                            .clockGuardDirectory(tempDir)
                            .build()) {
                assertTrue(b.nextId("user") > 0);
            }
        }
        MutableClock clockC = new MutableClock(t1600);
        try (IdGeneratorProvider c =
                LearnIdGenerators.builder()
                        .workerId(7)
                        .namespace("order", 1)
                        .clock(clockC)
                        .clockGuardDirectory(tempDir)
                        .build()) {
            long idC = c.nextId("order");
            assertNotEquals(idA, idC);
            assertTrue(idC > idA);
        }
    }

    @Test
    void clockBeforeEpochDoesNotAdvanceStateIntoSuccess() {
        IdLayout layout = new IdLayout(41, 4, 16, 2, 100L);
        MutableClock clock = new MutableClock(99L);
        try (IdGeneratorProvider provider =
                LearnIdGenerators.builder()
                        .layout(layout)
                        .workerId(1)
                        .namespace("order", 1)
                        .clock(clock)
                        .clockGuardEnabled(false)
                        .build()) {
            for (int i = 0; i < 8; i++) {
                assertThrows(TimestampOverflowException.class, () -> provider.nextId("order"));
            }
        }
    }

    @Test
    void leaseDoesNotExceedLayoutLifetime() {
        long epoch = IdLayout.DEFAULT_EPOCH_MILLIS;
        IdLayout shortLived = new IdLayout(8, 8, 16, 31, epoch);
        MutableClock clock = new MutableClock(epoch + 200L);
        try (IdGeneratorProvider provider =
                LearnIdGenerators.builder()
                        .layout(shortLived)
                        .workerId(1)
                        .namespace("order", 1)
                        .clock(clock)
                        .clockGuardDirectory(tempDir)
                        .clockGuardLease(java.time.Duration.ofSeconds(1))
                        .build()) {
            assertTrue(provider.nextId("order") > 0);
        }
        try (IdGeneratorProvider restarted =
                LearnIdGenerators.builder()
                        .layout(shortLived)
                        .workerId(1)
                        .namespace("order", 1)
                        .clock(clock)
                        .clockGuardDirectory(tempDir)
                        .build()) {
            long id = restarted.nextId("order");
            assertTrue(id > 0);
            assertEquals(epoch + 201L, restarted.get("order").parse(id).timestamp());
        }
    }

    @Test
    void oversizedLeaseIsRejectedAtBuild() {
        assertThrows(
                InvalidIdGeneratorConfigException.class,
                () ->
                        LearnIdGenerators.builder()
                                .workerId(1)
                                .namespace("order", 1)
                                .clockGuardDirectory(tempDir)
                                .clockGuardLease(java.time.Duration.ofMillis(Long.MAX_VALUE))
                                .build());
    }

    @Test
    void clockGuardRejectsNullDirectory() {
        assertThrows(
                InvalidIdGeneratorConfigException.class,
                () -> new ClockGuard(null, 1, Duration.ofSeconds(1), IdLayout.defaults()));
    }

    @Test
    void clockGuardRejectsLayoutOrEpochChangeForSameWorkerFile() {
        MutableClock clock = new MutableClock(BASE);
        try (IdGeneratorProvider provider = provider(clock, 5)) {
            provider.nextId("order");
        }
        IdLayout changed = new IdLayout(40, 5, 8, 10, BASE);
        assertThrows(
                InvalidIdGeneratorConfigException.class,
                () ->
                        LearnIdGenerators.builder()
                                .layout(changed)
                                .workerId(5)
                                .namespace("order", 1)
                                .clock(clock)
                                .clockGuardDirectory(tempDir)
                                .build());
    }

    @Test
    void clockGuardRejectsLegacyBareBoundFile() throws Exception {
        Files.writeString(tempDir.resolve("v1.8.state"), "12345\n");
        assertThrows(
                InvalidIdGeneratorConfigException.class,
                () -> new ClockGuard(tempDir, 8, Duration.ofSeconds(1), IdLayout.defaults()));
    }

    @Test
    void clockGuardRejectsWorkerIdOutsideLayout() {
        assertThrows(
                InvalidIdGeneratorConfigException.class,
                () -> new ClockGuard(tempDir, -1, Duration.ofSeconds(1), IdLayout.defaults()));
        assertThrows(
                InvalidIdGeneratorConfigException.class,
                () -> new ClockGuard(tempDir, 256, Duration.ofSeconds(1), IdLayout.defaults()));
    }

    @Test
    void clockGuardRejectsBoundBeyondLayoutCap() throws Exception {
        IdLayout shortLived = new IdLayout(8, 8, 16, 31, IdLayout.DEFAULT_EPOCH_MILLIS);
        writeV2(tempDir.resolve("v1.1.state"), shortLived, 1, Long.MAX_VALUE);
        assertThrows(
                InvalidIdGeneratorConfigException.class,
                () -> new ClockGuard(tempDir, 1, Duration.ofSeconds(1), shortLived));
    }

    @Test
    void clockGuardRejectsMalformedV2Protocol() throws Exception {
        IdLayout layout = IdLayout.defaults();
        Files.writeString(
                tempDir.resolve("v1.4.state"),
                ClockGuard.STATE_MAGIC
                        + "-corrupted\n"
                        + "epochMillis="
                        + layout.epochMillis()
                        + "\n"
                        + "timeBits=41\n"
                        + "namespaceBits=4\n"
                        + "workerBits=8\n"
                        + "sequenceBits=10\n"
                        + "workerId=4\n"
                        + "exclusiveBound=1\n");
        assertThrows(
                InvalidIdGeneratorConfigException.class,
                () -> new ClockGuard(tempDir, 4, Duration.ofSeconds(1), layout));

        writeV2(tempDir.resolve("v1.5.state"), layout, 5, 1L);
        Files.writeString(
                tempDir.resolve("v1.5.state"),
                Files.readString(tempDir.resolve("v1.5.state")).replace("workerId=5", "extra=1"));
        assertThrows(
                InvalidIdGeneratorConfigException.class,
                () -> new ClockGuard(tempDir, 5, Duration.ofSeconds(1), layout));

        writeV2(tempDir.resolve("v1.3.state"), layout, 3, 1L);
        Files.writeString(
                tempDir.resolve("v1.3.state"),
                Files.readString(tempDir.resolve("v1.3.state"))
                        .replace("workerId=3", "exclusiveBound=9"));
        assertThrows(
                InvalidIdGeneratorConfigException.class,
                () -> new ClockGuard(tempDir, 3, Duration.ofSeconds(1), layout));
    }

    @Test
    void clockGuardRecoversFromBackupWhenPrimaryMissing() throws Exception {
        IdLayout layout = IdLayout.defaults();
        long bound = BASE + 1_000L;
        Path primary = tempDir.resolve("v1.6.state");
        Path backup = tempDir.resolve("v1.6.state.bak");
        writeV2(backup, layout, 6, bound);
        try (ClockGuard guard = new ClockGuard(tempDir, 6, Duration.ofSeconds(1), layout)) {
            assertEquals(bound, guard.exclusiveUpperBound());
        }
        assertV2Replica(primary, layout, 6, bound);
        assertV2Replica(backup, layout, 6, bound);
    }

    @Test
    void clockGuardRecoversAndRepairsWhenBackupMissing() throws Exception {
        IdLayout layout = IdLayout.defaults();
        long bound = BASE + 4_000L;
        Path primary = tempDir.resolve("v1.16.state");
        Path backup = tempDir.resolve("v1.16.state.bak");
        writeV2(primary, layout, 16, bound);
        try (ClockGuard guard = new ClockGuard(tempDir, 16, Duration.ofSeconds(1), layout)) {
            assertEquals(bound, guard.exclusiveUpperBound());
        }
        assertV2Replica(primary, layout, 16, bound);
        assertV2Replica(backup, layout, 16, bound);
    }

    @Test
    void clockGuardRecoversMaxWhenReplicasDiverge() throws Exception {
        IdLayout layout = IdLayout.defaults();
        long lower = BASE + 1_000L;
        long higher = BASE + 9_000L;
        Path primary = tempDir.resolve("v1.17.state");
        Path backup = tempDir.resolve("v1.17.state.bak");
        writeV2(primary, layout, 17, lower);
        writeV2(backup, layout, 17, higher);
        try (ClockGuard guard = new ClockGuard(tempDir, 17, Duration.ofSeconds(1), layout)) {
            assertEquals(higher, guard.exclusiveUpperBound());
        }
        assertV2Replica(primary, layout, 17, higher);
        assertV2Replica(backup, layout, 17, higher);
    }

    @Test
    void clockGuardSweepsStaleTempFilesForThisWorker() throws Exception {
        IdLayout layout = IdLayout.defaults();
        Path primary = tempDir.resolve("v1.18.state");
        Path backup = tempDir.resolve("v1.18.state.bak");
        writeV2(primary, layout, 18, 0L);
        writeV2(backup, layout, 18, 0L);
        Path staleState =
                tempDir.resolve("v1.18.state." + java.util.UUID.randomUUID() + ".tmp");
        Path staleBak =
                tempDir.resolve("v1.18.state.bak." + java.util.UUID.randomUUID() + ".tmp");
        Path otherWorker =
                tempDir.resolve("v1.19.state." + java.util.UUID.randomUUID() + ".tmp");
        Files.writeString(staleState, "leftover");
        Files.writeString(staleBak, "leftover");
        Files.writeString(otherWorker, "other-worker");
        try (ClockGuard guard = new ClockGuard(tempDir, 18, Duration.ofSeconds(1), layout)) {
            assertEquals(0L, guard.exclusiveUpperBound());
        }
        assertTrue(Files.notExists(staleState));
        assertTrue(Files.notExists(staleBak));
        assertTrue(Files.exists(otherWorker));
    }

    @Test
    void clockGuardRejectsSymlinkStateFileEvenWhenBackupIsValid() throws Exception {
        IdLayout layout = IdLayout.defaults();
        Path outside = tempDir.resolve("outside.state");
        writeV2(outside, layout, 22, BASE + 1);
        writeV2(tempDir.resolve("v1.22.state.bak"), layout, 22, BASE + 5_000L);
        Path link = tempDir.resolve("v1.22.state");
        Assumptions.assumeTrue(
                createFileSymlink(outside, link),
                "file symlink requires privileges or Developer Mode on Windows");
        assertThrows(
                InvalidIdGeneratorConfigException.class,
                () -> new ClockGuard(tempDir, 22, Duration.ofSeconds(1), layout));
    }

    @Test
    void clockGuardRejectsDirectoryAtStatePathEvenWhenBackupIsValid() throws Exception {
        IdLayout layout = IdLayout.defaults();
        Files.createDirectory(tempDir.resolve("v1.24.state"));
        writeV2(tempDir.resolve("v1.24.state.bak"), layout, 24, BASE + 5_000L);
        assertThrows(
                InvalidIdGeneratorConfigException.class,
                () -> new ClockGuard(tempDir, 24, Duration.ofSeconds(1), layout));
    }

    @Test
    void clockGuardRejectsDirectoryAtLockPath() throws Exception {
        Files.createDirectory(tempDir.resolve("v1.25.state.lock"));
        assertThrows(
                InvalidIdGeneratorConfigException.class,
                () -> new ClockGuard(tempDir, 25, Duration.ofSeconds(1), IdLayout.defaults()));
    }

    @Test
    void clockGuardRejectsSymlinkLockFile() throws Exception {
        Path outside = tempDir.resolve("outside.lock");
        Files.writeString(outside, "not-a-lock");
        Path link = tempDir.resolve("v1.23.state.lock");
        Assumptions.assumeTrue(
                createFileSymlink(outside, link),
                "file symlink requires privileges or Developer Mode on Windows");
        assertThrows(
                InvalidIdGeneratorConfigException.class,
                () -> new ClockGuard(tempDir, 23, Duration.ofSeconds(1), IdLayout.defaults()));
    }

    @Test
    void clockGuardCorruptPrimaryWithoutBackupIsNotFirstStart() throws Exception {
        Files.writeString(tempDir.resolve("v1.9.state"), "not-a-v2-file\n");
        assertThrows(
                InvalidIdGeneratorConfigException.class,
                () -> new ClockGuard(tempDir, 9, Duration.ofSeconds(1), IdLayout.defaults()));
        assertTrue(Files.exists(tempDir.resolve("v1.9.state")));
        assertTrue(Files.notExists(tempDir.resolve("v1.9.state.bak")));
    }

    @Test
    void clockGuardRecoversAndRepairsWhenBackupCorrupt() throws Exception {
        IdLayout layout = IdLayout.defaults();
        Path primary = tempDir.resolve("v1.10.state");
        Path backup = tempDir.resolve("v1.10.state.bak");
        writeV2(primary, layout, 10, 0L);
        Files.writeString(backup, "corrupt");
        try (ClockGuard guard = new ClockGuard(tempDir, 10, Duration.ofSeconds(1), layout)) {
            assertEquals(0L, guard.exclusiveUpperBound());
        }
        assertV2Replica(primary, layout, 10, 0L);
        assertV2Replica(backup, layout, 10, 0L);
    }

    @Test
    void clockGuardRecoversAndRepairsWhenPrimaryCorrupt() throws Exception {
        IdLayout layout = IdLayout.defaults();
        long bound = BASE + 2_000L;
        Path primary = tempDir.resolve("v1.11.state");
        Path backup = tempDir.resolve("v1.11.state.bak");
        Files.writeString(primary, "corrupt");
        writeV2(backup, layout, 11, bound);
        try (ClockGuard guard = new ClockGuard(tempDir, 11, Duration.ofSeconds(1), layout)) {
            assertEquals(bound, guard.exclusiveUpperBound());
        }
        assertV2Replica(primary, layout, 11, bound);
        assertV2Replica(backup, layout, 11, bound);
    }

    @Test
    void clockGuardRecoversWhenOneReplicaHasIdentityMismatch() throws Exception {
        IdLayout layout = IdLayout.defaults();
        long bound = BASE + 3_000L;
        Path primary = tempDir.resolve("v1.12.state");
        Path backup = tempDir.resolve("v1.12.state.bak");
        writeV2(primary, layout, 99, 0L);
        writeV2(backup, layout, 12, bound);
        try (ClockGuard guard = new ClockGuard(tempDir, 12, Duration.ofSeconds(1), layout)) {
            assertEquals(bound, guard.exclusiveUpperBound());
        }
        assertV2Replica(primary, layout, 12, bound);
        assertV2Replica(backup, layout, 12, bound);
    }

    @Test
    void clockGuardRejectsWhenBothReplicasCorrupt() throws Exception {
        Files.writeString(tempDir.resolve("v1.13.state"), "corrupt");
        Files.writeString(tempDir.resolve("v1.13.state.bak"), "also-corrupt");
        assertThrows(
                InvalidIdGeneratorConfigException.class,
                () -> new ClockGuard(tempDir, 13, Duration.ofSeconds(1), IdLayout.defaults()));
    }

    @Test
    void clockGuardRecoversWhenBackupBoundOutOfRange() throws Exception {
        IdLayout layout = IdLayout.defaults();
        Path primary = tempDir.resolve("v1.15.state");
        Path backup = tempDir.resolve("v1.15.state.bak");
        writeV2(primary, layout, 15, 0L);
        writeV2(backup, layout, 15, Long.MAX_VALUE);
        try (ClockGuard guard = new ClockGuard(tempDir, 15, Duration.ofSeconds(1), layout)) {
            assertEquals(0L, guard.exclusiveUpperBound());
        }
        assertV2Replica(primary, layout, 15, 0L);
        assertV2Replica(backup, layout, 15, 0L);
    }

    @Test
    void clockGuardRejectsUtf8BomOnMagicLine() throws Exception {
        IdLayout layout = IdLayout.defaults();
        Path primary = tempDir.resolve("v1.14.state");
        writeV2(primary, layout, 14, 1L);
        Files.writeString(primary, "\uFEFF" + Files.readString(primary), StandardCharsets.UTF_8);
        assertThrows(
                InvalidIdGeneratorConfigException.class,
                () -> new ClockGuard(tempDir, 14, Duration.ofSeconds(1), layout));
    }

    private static void writeV2(Path file, IdLayout layout, int workerId, long exclusiveBound)
            throws Exception {
        String body =
                ClockGuard.STATE_MAGIC
                        + "\n"
                        + "epochMillis="
                        + layout.epochMillis()
                        + "\n"
                        + "timeBits="
                        + layout.timeBits()
                        + "\n"
                        + "namespaceBits="
                        + layout.namespaceBits()
                        + "\n"
                        + "workerBits="
                        + layout.workerBits()
                        + "\n"
                        + "sequenceBits="
                        + layout.sequenceBits()
                        + "\n"
                        + "workerId="
                        + workerId
                        + "\n"
                        + "exclusiveBound="
                        + exclusiveBound
                        + "\n";
        Files.writeString(file, body);
    }

    private static void assertV2Replica(Path file, IdLayout layout, int workerId, long exclusiveBound)
            throws Exception {
        String raw = Files.readString(file, StandardCharsets.UTF_8);
        assertFalse(raw.startsWith("\uFEFF"), () -> "UTF-8 BOM must not be accepted or rewritten: " + file);
        String[] lines = raw.split("\\R", -1);
        int n = lines.length;
        if (n > 0 && lines[n - 1].isEmpty()) {
            n--;
        }
        assertEquals(ClockGuard.STATE_MAGIC, lines[0]);
        assertEquals("epochMillis=" + layout.epochMillis(), lines[1]);
        assertEquals("timeBits=" + layout.timeBits(), lines[2]);
        assertEquals("namespaceBits=" + layout.namespaceBits(), lines[3]);
        assertEquals("workerBits=" + layout.workerBits(), lines[4]);
        assertEquals("sequenceBits=" + layout.sequenceBits(), lines[5]);
        assertEquals("workerId=" + workerId, lines[6]);
        assertEquals("exclusiveBound=" + exclusiveBound, lines[7]);
        assertEquals(8, n);
    }

    @Test
    void jvmLockIsRemovedWhenLastGuardCloses() {
        int before = ClockGuard.jvmLockTableSize();
        Path dir = tempDir.resolve("lock-recycle");
        try (ClockGuard first = new ClockGuard(dir, 1, Duration.ofSeconds(1), IdLayout.defaults());
                ClockGuard second =
                        new ClockGuard(dir, 1, Duration.ofSeconds(1), IdLayout.defaults())) {
            assertEquals(before + 1, ClockGuard.jvmLockTableSize());
            assertTrue(first.exclusiveUpperBound() >= 0L);
            assertTrue(second.exclusiveUpperBound() >= 0L);
        }
        assertEquals(before, ClockGuard.jvmLockTableSize());
    }

    @Test
    void clockGuardDirectoryAliasesShareLeaseAndDoNotDuplicate() throws Exception {
        Path real = Files.createDirectories(tempDir.resolve("real-dir"));
        Path alias = tempDir.resolve("alias-dir");
        if (!createDirectoryAlias(real, alias)) {
            alias = real.toAbsolutePath().resolve(".").toRealPath();
        }
        MutableClock clock = new MutableClock(BASE);
        long first;
        try (IdGeneratorProvider a =
                LearnIdGenerators.builder()
                        .workerId(2)
                        .namespace("order", 1)
                        .clock(clock)
                        .clockGuardDirectory(real)
                        .build()) {
            first = a.nextId("order");
            try (IdGeneratorProvider b =
                    LearnIdGenerators.builder()
                            .workerId(2)
                            .namespace("user", 2)
                            .clock(clock)
                            .clockGuardDirectory(alias)
                            .build()) {
                assertTrue(b.nextId("user") > 0);
            }
        }
        try (IdGeneratorProvider restarted =
                LearnIdGenerators.builder()
                        .workerId(2)
                        .namespace("order", 1)
                        .clock(clock)
                        .clockGuardDirectory(alias)
                        .build()) {
            long next = restarted.nextId("order");
            assertNotEquals(first, next);
            assertTrue(next > first);
        }
    }

    private static boolean createFileSymlink(Path target, Path link) {
        try {
            Files.createSymbolicLink(link, target);
            return Files.isSymbolicLink(link);
        } catch (Exception ignored) {
            return false;
        }
    }

    private static boolean createDirectoryAlias(Path target, Path link) {
        try {
            Files.createSymbolicLink(link, target);
            return Files.isDirectory(link);
        } catch (Exception ignored) {
            // Windows may require Developer Mode for symlinks.
        }
        try {
            Process process =
                    new ProcessBuilder(
                                    "cmd.exe", "/c", "mklink", "/J", link.toString(), target.toString())
                            .redirectErrorStream(true)
                            .start();
            return process.waitFor() == 0 && Files.isDirectory(link);
        } catch (Exception ignored) {
            return false;
        }
    }

    @Test
    void throughputExceedsOneMillionPerSecond() {
        try (IdGeneratorProvider provider =
                LearnIdGenerators.builder()
                        .workerId(1)
                        .namespace("order", 1)
                        .clockGuardEnabled(false)
                        .build()) {
            IdGenerator generator = provider.get("order");
            for (int i = 0; i < 50_000; i++) {
                generator.nextId();
            }
            int count = 2_000_000;
            long start = System.nanoTime();
            for (int i = 0; i < count; i++) {
                generator.nextId();
            }
            long elapsedNanos = System.nanoTime() - start;
            double perSecond = count * 1_000_000_000.0 / elapsedNanos;
            assertTrue(
                    perSecond >= 1_000_000.0,
                    () -> "throughput was " + perSecond + " ids/s, expected >= 1_000_000");
        }
    }
}
