package com.learn.idgen;

public final class TimestampOverflowException extends IdGeneratorException {

    public TimestampOverflowException(String message) {
        super(message);
    }

    public TimestampOverflowException(String message, Throwable cause) {
        super(message, cause);
    }
}
