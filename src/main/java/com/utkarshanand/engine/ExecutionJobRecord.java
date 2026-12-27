package com.utkarshanand.engine;

public record ExecutionJobRecord(
        String jobId,
        String status,
        ExecutionRequest request,
        ExecutionResult result,
        String error
) {
    public static ExecutionJobRecord queued(String jobId, ExecutionRequest request) {
        return new ExecutionJobRecord(jobId, "QUEUED", request, null, null);
    }

    public ExecutionJobRecord running() {
        return new ExecutionJobRecord(jobId, "RUNNING", request, null, null);
    }

    public ExecutionJobRecord completed(ExecutionResult result) {
        return new ExecutionJobRecord(jobId, "DONE", request, result, null);
    }

    public ExecutionJobRecord failed(String error) {
        return new ExecutionJobRecord(jobId, "ERROR", request, null, error);
    }
}