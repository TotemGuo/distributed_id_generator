package com.learn.idgen;

/**
 * Decoded 64-bit ID. {@code timestamp} is Unix epoch millis (not the delta from the custom epoch).
 */
public record IdComponents(long timestamp, int namespaceId, int workerId, int sequence) {}
