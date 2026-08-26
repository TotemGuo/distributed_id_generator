package com.learn.idgen;

/**
 * Shared root for configuration and runtime failures. Negative sentinel IDs are never used.
 */
public class IdGeneratorException extends RuntimeException {

    public IdGeneratorException(String message) {
        super(message);
    }

    public IdGeneratorException(String message, Throwable cause) {
        super(message, cause);
    }
}
