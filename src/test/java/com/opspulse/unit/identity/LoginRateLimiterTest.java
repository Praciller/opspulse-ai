package com.opspulse.unit.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.opspulse.identity.application.LoginRateLimitProperties;
import com.opspulse.identity.application.LoginRateLimitedException;
import com.opspulse.identity.application.LoginRateLimiter;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

class LoginRateLimiterTest {

    private static final Duration WINDOW = Duration.ofMinutes(15);
    private static final String OWNER = "owner@example.test";
    private static final String HOME = "198.51.100.10";

    private final MutableClock clock = new MutableClock();
    private final LoginRateLimiter limiter =
            new LoginRateLimiter(new LoginRateLimitProperties(WINDOW, 3, 6, 8), clock);

    @Test
    void blockExpiresOnScheduleEvenWhileAttemptsContinue() {
        fail(3, OWNER, HOME);
        for (int minute = 0; minute < 14; minute++) {
            clock.advance(Duration.ofMinutes(1));
            assertBlocked(OWNER, HOME);
        }

        clock.advance(Duration.ofMinutes(1));

        assertThatCode(() -> limiter.reserve(OWNER, HOME)).doesNotThrowAnyException();
    }

    @Test
    void sustainedAttackCannotKeepOwnerOutOfAKnownAddress() {
        limiter.reserve(OWNER, HOME).succeeded();
        for (int round = 0; round < 10; round++) {
            for (int ip = 0; ip < 6; ip++) {
                limiter.reserve(OWNER, "203.0.113." + ip);
            }
            assertBlocked(OWNER, "203.0.113.200");

            limiter.reserve(OWNER, HOME).succeeded();
            clock.advance(WINDOW);
        }
    }

    @Test
    void knownAddressIsStillLimitedForItsOwnFailures() {
        limiter.reserve(OWNER, HOME).succeeded();
        fail(3, OWNER, HOME);

        assertBlocked(OWNER, HOME);
    }

    @Test
    void successfulLoginsAreNeverCounted() {
        for (int attempt = 0; attempt < 50; attempt++) {
            limiter.reserve(OWNER, HOME).succeeded();
        }
    }

    @Test
    void successDoesNotClearEarlierFailures() {
        fail(2, OWNER, HOME);
        limiter.reserve(OWNER, HOME).succeeded();
        fail(1, OWNER, HOME);

        assertBlocked(OWNER, HOME);
    }

    @Test
    void attemptsStillInFlightCountTowardsTheLimit() {
        var first = limiter.reserve(OWNER, HOME);
        limiter.reserve(OWNER, HOME);
        limiter.reserve(OWNER, HOME);
        assertBlocked(OWNER, HOME);

        first.release();

        assertThatCode(() -> limiter.reserve(OWNER, HOME)).doesNotThrowAnyException();
    }

    @Test
    void ipv6AddressesInOneSubnetShareALimit() {
        fail(3, OWNER, "2001:db8:1:2::1");

        assertBlocked(OWNER, "2001:db8:1:2:ffff::9");
        assertThatCode(() -> limiter.reserve(OWNER, "2001:db8:1:3::1")).doesNotThrowAnyException();
    }

    @Test
    void reportsWhenToRetry() {
        fail(3, OWNER, HOME);
        clock.advance(Duration.ofMinutes(5));

        assertThatThrownBy(() -> limiter.reserve(OWNER, HOME))
                .isInstanceOfSatisfying(LoginRateLimitedException.class, exception ->
                        assertThat(exception.retryAfter()).isEqualTo(Duration.ofMinutes(10)));
    }

    private void fail(int times, String email, String ip) {
        for (int attempt = 0; attempt < times; attempt++) {
            limiter.reserve(email, ip);
        }
    }

    private void assertBlocked(String email, String ip) {
        assertThatThrownBy(() -> limiter.reserve(email, ip)).isInstanceOf(LoginRateLimitedException.class);
    }

    private static final class MutableClock extends Clock {

        private Instant now = Instant.parse("2027-01-01T00:00:00Z");

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }
}
