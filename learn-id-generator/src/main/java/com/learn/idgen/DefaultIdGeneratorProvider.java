package com.learn.idgen;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

final class DefaultIdGeneratorProvider implements IdGeneratorProvider {

    private final IdLayout layout;
    private final int workerId;
    private final Map<String, SnowflakeIdGenerator> generators;
    private final ClockGuard clockGuard;
    private final AtomicBoolean closed = new AtomicBoolean();

    DefaultIdGeneratorProvider(
            IdLayout layout,
            int workerId,
            Map<String, SnowflakeIdGenerator> generators,
            ClockGuard clockGuard) {
        this.layout = layout;
        this.workerId = workerId;
        this.generators = Map.copyOf(generators);
        this.clockGuard = clockGuard;
    }

    @Override
    public IdGenerator get(String name) {
        Objects.requireNonNull(name, "name");
        requireOpen();
        SnowflakeIdGenerator generator = generators.get(name);
        if (generator == null) {
            throw new UnknownNamespaceException(name);
        }
        return generator;
    }

    @Override
    public long nextId(String name) {
        return get(name).nextId();
    }

    @Override
    public IdLayout layout() {
        return layout;
    }

    @Override
    public int workerId() {
        return workerId;
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        for (SnowflakeIdGenerator generator : generators.values()) {
            generator.close();
        }
        if (clockGuard != null) {
            clockGuard.close();
        }
    }

    private void requireOpen() {
        if (closed.get()) {
            throw new IdGeneratorClosedException();
        }
    }
}
