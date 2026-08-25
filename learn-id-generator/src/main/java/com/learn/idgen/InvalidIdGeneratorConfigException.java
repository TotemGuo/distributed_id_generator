package com.learn.idgen;

public final class InvalidIdGeneratorConfigException extends IdGeneratorException {

    public InvalidIdGeneratorConfigException(String message) {
        super(message);
    }

    public InvalidIdGeneratorConfigException(String message, Throwable cause) {
        super(message, cause);
    }
}
