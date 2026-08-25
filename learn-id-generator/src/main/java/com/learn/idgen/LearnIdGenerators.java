package com.learn.idgen;

import java.lang.System.Logger;
import java.lang.System.Logger.Level;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Factory for a process-local {@link IdGeneratorProvider}.
 */
public final class LearnIdGenerators {

    private static final Logger LOG = System.getLogger(LearnIdGenerators.class.getName());

    private LearnIdGenerators() {}

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private IdLayout layout = IdLayout.defaults();
        private WorkerIdProvider workerIdProvider;
        private final Map<String, Integer> namespaces = new LinkedHashMap<>();
        private Clock clock = Clock.systemUTC();
        private boolean clockGuardEnabled = true;
        private Path clockGuardDirectory;
        private Duration clockGuardLease = ClockGuard.DEFAULT_LEASE;

        public Builder layout(IdLayout layout) {
            this.layout = Objects.requireNonNull(layout, "layout");
            return this;
        }

        public Builder workerId(int workerId) {
            this.workerIdProvider = new WorkerIdProvider.Manual(workerId);
            return this;
        }

        public Builder workerIdProvider(WorkerIdProvider workerIdProvider) {
            this.workerIdProvider = Objects.requireNonNull(workerIdProvider, "workerIdProvider");
            return this;
        }

        public Builder namespace(String name, int namespaceId) {
            if (name == null || name.isBlank()) {
                throw new InvalidIdGeneratorConfigException("namespace name must not be blank");
            }
            Integer previous = namespaces.put(name, namespaceId);
            if (previous != null) {
                throw new InvalidIdGeneratorConfigException("duplicate namespace name: " + name);
            }
            return this;
        }

        public Builder clock(Clock clock) {
            this.clock = Objects.requireNonNull(clock, "clock");
            return this;
        }

        public Builder clockGuardEnabled(boolean enabled) {
            this.clockGuardEnabled = enabled;
            return this;
        }

        public Builder clockGuardDirectory(Path directory) {
            this.clockGuardDirectory = directory;
            return this;
        }

        /**
         * Logical-time range persisted ahead of generation. Must be at least 1ms.
         * Replaces periodic last-issued flushes so a crash cannot reuse unreserved time.
         */
        public Builder clockGuardLease(Duration lease) {
            this.clockGuardLease = Objects.requireNonNull(lease, "lease");
            ClockGuard.requireLeaseMillis(lease);
            return this;
        }

        public IdGeneratorProvider build() {
            if (workerIdProvider == null) {
                throw new InvalidIdGeneratorConfigException("workerId is required");
            }
            if (namespaces.isEmpty()) {
                throw new InvalidIdGeneratorConfigException("at least one namespace is required");
            }
            int workerId = workerIdProvider.resolve();
            if (workerId < 0 || workerId > layout.maxWorkerId()) {
                throw new InvalidIdGeneratorConfigException(
                        "workerId " + workerId + " out of range 0.." + layout.maxWorkerId());
            }
            Set<Integer> usedNamespaceIds = new HashSet<>();
            for (Map.Entry<String, Integer> entry : namespaces.entrySet()) {
                int namespaceId = entry.getValue();
                if (namespaceId < 0 || namespaceId > layout.maxNamespaceId()) {
                    throw new InvalidIdGeneratorConfigException(
                            "namespaceId "
                                    + namespaceId
                                    + " for "
                                    + entry.getKey()
                                    + " out of range 0.."
                                    + layout.maxNamespaceId());
                }
                if (!usedNamespaceIds.add(namespaceId)) {
                    throw new InvalidIdGeneratorConfigException("duplicate namespaceId " + namespaceId);
                }
            }

            ClockGuard clockGuard = null;
            long restoredExclusive = 0L;
            if (clockGuardEnabled) {
                Path dir = clockGuardDirectory != null ? clockGuardDirectory : ClockGuard.defaultDirectory();
                clockGuard = new ClockGuard(dir, workerId, clockGuardLease, layout);
                restoredExclusive = clockGuard.exclusiveUpperBound();
            }

            Map<String, SnowflakeIdGenerator> generators = new LinkedHashMap<>();
            for (Map.Entry<String, Integer> entry : namespaces.entrySet()) {
                generators.put(
                        entry.getKey(),
                        new SnowflakeIdGenerator(
                                layout, entry.getValue(), workerId, clock, clockGuard, restoredExclusive));
            }

            LOG.log(
                    Level.INFO,
                    "LearnIdGenerator started layout={0} workerId={1} namespaces={2} clockGuard={3} exclusiveUpperBound={4}",
                    layout,
                    workerId,
                    namespaces,
                    clockGuardEnabled,
                    restoredExclusive);
            return new DefaultIdGeneratorProvider(layout, workerId, generators, clockGuard);
        }
    }
}
