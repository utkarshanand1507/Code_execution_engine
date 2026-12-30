package com.utkarshanand.engine;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.Size;

public record ExecutionRequest(
    @NotBlank(message = "code must not be blank")
    @Size(max = 65536, message = "code exceeds maximum allowed size")
    String code,

    @Positive(message = "timeoutSeconds must be positive")
    Integer timeoutSeconds,

    String language
) {
    public ExecutionRequest {
        language = (language == null || language.isBlank())
                ? "PYTHON"
                : language.trim().toUpperCase();
    }

    public ExecutionRequest(String code, Integer timeoutSeconds) {
        this(code, timeoutSeconds, "PYTHON");
    }
}
