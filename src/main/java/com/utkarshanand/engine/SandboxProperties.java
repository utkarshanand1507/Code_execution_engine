package com.utkarshanand.engine;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "sandbox")
public record SandboxProperties(
        String apiKey,
        String image,
        int defaultTimeoutSeconds,
        int maxTimeoutSeconds,
        int maxOutputBytes,
        Docker docker
) {
    public record Docker(
            String network,
            String cpus,
            String memory,
            String memorySwap,
            String user,
            boolean init,
            int pidsLimit,
            boolean readOnly,
            boolean capDropAll,
            boolean noNewPrivileges,
            String tmpfs
    ) {}
}
