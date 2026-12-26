package com.utkarshanand.engine;

public record ExecutionResult(
ExecutionStatus status,
String stdout,
String stderr,
int exitCode,
long durationMs
) {
public enum ExecutionStatus {
    OK,
    COMPILE_ERROR,
    RUNTIME_ERROR,
    TIMEOUT,
    SYSTEM_ERROR
}
}