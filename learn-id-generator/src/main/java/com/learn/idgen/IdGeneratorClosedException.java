package com.learn.idgen;

/**
 * Thrown when {@link IdGenerator#nextId()} or {@link IdGeneratorProvider} is used after close.
 */
public final class IdGeneratorClosedException extends IdGeneratorException {

    public IdGeneratorClosedException() {
        super("id generator is closed");
    }
}
