package com.loom.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "loom")
public record LoomProperties(
        String dataDir,
        String gitExe,
        String publicHostSuffix,
        String publicScheme,
        String demoEmail,
        String demoPassword,
        long freeTokens
) {}
