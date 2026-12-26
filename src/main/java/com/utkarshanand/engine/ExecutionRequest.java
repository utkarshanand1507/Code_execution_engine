package com.utkarshanand.engine;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;

public record ExecutionRequest(
@NotBlank(message = "sourceCode is required")
String sourceCode,

@NotBlank(message = "mainClass is required")
@Pattern(regexp = "[A-Za-z_][A-Za-z0-9_]*", message = "mainClass must be a simple Java identifier")
String mainClass,

String stdin,

@Min(1) @Max(15)
Integer timeoutSeconds
) {
public int effectiveTimeoutSeconds() {
    return timeoutSeconds == null ? 5 : timeoutSeconds;
}
}