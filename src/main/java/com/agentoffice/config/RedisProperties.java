package com.agentoffice.config;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

@Validated
@ConfigurationProperties("agentoffice.redis")
public record RedisProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue("agentoffice") @NotBlank String namespace,
        @DefaultValue("30s") @NotNull Duration dispatcherLease,
        @DefaultValue("5s") @NotNull Duration cacheTtl) {}
