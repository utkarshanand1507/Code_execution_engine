package com.utkarshanand.engine;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "sandbox")
public record SandboxProperties(
    String image,
    String network,
    String memory,
    String cpus,
    int pidsLimit,
    int defaultTimeoutSeconds,
    String scratchRoot
) {}