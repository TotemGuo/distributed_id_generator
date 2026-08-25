package com.learn.idgen;

/**
 * Named namespace registry. Unknown names fail; they never fall back to a shared space.
 */
public interface IdGeneratorProvider extends AutoCloseable {

    IdGenerator get(String name);

    long nextId(String name);

    IdLayout layout();

    int workerId();

    @Override
    void close();
}
