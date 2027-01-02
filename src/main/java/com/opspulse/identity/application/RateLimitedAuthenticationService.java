package com.opspulse.identity.application;

import com.opspulse.identity.application.port.in.AuthenticationUseCase;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Service;

/** Applies the login limit before a transaction, a user lookup or a BCrypt check is started. */
@Service
@Primary
public class RateLimitedAuthenticationService implements AuthenticationUseCase {

    private final AuthenticationService authentication;
    private final LoginRateLimiter limiter;
    private final MeterRegistry metrics;

    public RateLimitedAuthenticationService(
            AuthenticationService authentication, LoginRateLimiter limiter, MeterRegistry metrics) {
        this.authentication = authentication;
        this.limiter = limiter;
        this.metrics = metrics;
    }

    @Override
    public AuthenticationResult login(LoginCommand command) {
        LoginRateLimiter.Attempt attempt;
        try {
            attempt = limiter.reserve(command.email(), command.ipAddress());
        } catch (LoginRateLimitedException exception) {
            metrics.counter("opspulse.login.rate_limited").increment();
            throw exception;
        }
        try {
            AuthenticationResult result = authentication.login(command);
            attempt.succeeded();
            return result;
        } catch (IdentityAuthenticationException exception) {
            throw exception;
        } catch (RuntimeException exception) {
            attempt.release();
            throw exception;
        }
    }

    @Override
    public AuthenticationResult refresh(String refreshToken) {
        return authentication.refresh(refreshToken);
    }

    @Override
    public void logout(String refreshToken) {
        authentication.logout(refreshToken);
    }
}
