package com.learn.idgen;

public final class UnknownNamespaceException extends IdGeneratorException {

    public UnknownNamespaceException(String name) {
        super("Unknown namespace: " + name);
    }
}
