package com.opspulse.identity.application;

import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

/** Failed logins allowed per window; successful logins do not count. */
@Validated
@ConfigurationProperties("opspulse.security.login-rate-limit")
public record LoginRateLimitProperties(
        @NotNull @DefaultValue("15m") Duration window,
        @Min(1) @DefaultValue("5") int maxFailuresPerAccountAndIp,
        @Min(1) @DefaultValue("20") int maxFailuresPerAccount,
        @Min(1) @DefaultValue("30") int maxFailuresPerIp) {

    public LoginRateLimitProperties {
        if (window != null && window.toMillis() < 1000) {
            throw new IllegalArgumentException("login rate limit window must be at least one second");
        }
    }
}
