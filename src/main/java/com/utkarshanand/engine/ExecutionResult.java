package com.utkarshanand.engine;

public record ExecutionResult(
    String status,
    int exitCode,
    String stdout,
    String stderr,
    long elapsedMs
) {}