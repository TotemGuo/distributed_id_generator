package com.learn.idgen;

/**
 * In-process generator bound to a single namespace.
 */
public interface IdGenerator {

    long nextId();

    IdComponents parse(long id);

    long generatedCount();

    long logicalStepForwardCount();

    long clockBehindCount();
}
