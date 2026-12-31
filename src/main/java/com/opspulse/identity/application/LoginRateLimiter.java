package com.opspulse.identity.application;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Counts failed logins in fixed windows, in the memory of this single backend instance.
 *
 * <p>A window ends on schedule no matter how many attempts arrive while it is full, so a block
 * always expires. The account-wide limit is skipped for addresses that have already signed in to
 * the account, so an attacker who keeps that limit full cannot keep its owner out from there.
 */
@Component
public class LoginRateLimiter {

    private static final int MAX_TRACKED_KEYS = 50_000;
    private static final int MAX_IP_KEY_LENGTH = 64;

    private final LoginRateLimitProperties limits;
    private final Clock clock;
    private final WindowCounter byAccountAndIp;
    private final WindowCounter byAccount;
    private final WindowCounter byIp;
    private final Map<AccountAndIp, Boolean> knownAddresses = new LinkedHashMap<>(16, 0.75f, true) {
        @Override
        protected boolean removeEldestEntry(Map.Entry<AccountAndIp, Boolean> eldest) {
            return size() > MAX_TRACKED_KEYS;
        }
    };

    public LoginRateLimiter(LoginRateLimitProperties limits, Clock clock) {
        this.limits = limits;
        this.clock = clock;
        this.byAccountAndIp = new WindowCounter(limits.window());
        this.byAccount = new WindowCounter(limits.window());
        this.byIp = new WindowCounter(limits.window());
    }

    /**
     * Reserves one attempt before the password is checked, so parallel guesses cannot all pass.
     *
     * @throws LoginRateLimitedException if a limit is already used up
     */
    public synchronized Attempt reserve(String email, String ipAddress) {
        Instant now = clock.instant();
        String account = email == null ? "" : email.trim().toLowerCase(Locale.ROOT);
        String ip = ipKey(ipAddress);
        var pair = new AccountAndIp(account, ip);

        Window pairWindow = byAccountAndIp.current(pair, now);
        Window accountWindow = byAccount.current(account, now);
        Window ipWindow = byIp.current(ip, now);

        List<Window> full = new ArrayList<>();
        if (pairWindow.used >= limits.maxFailuresPerAccountAndIp()) {
            full.add(pairWindow);
        }
        if (accountWindow.used >= limits.maxFailuresPerAccount() && !knownAddresses.containsKey(pair)) {
            full.add(accountWindow);
        }
        if (ipWindow.used >= limits.maxFailuresPerIp()) {
            full.add(ipWindow);
        }
        if (!full.isEmpty()) {
            Instant reopens = full.stream().map(window -> window.endsAt).max(Instant::compareTo).orElseThrow();
            throw new LoginRateLimitedException(Duration.between(now, reopens));
        }

        List<Window> reserved = List.of(pairWindow, accountWindow, ipWindow);
        reserved.forEach(window -> window.used++);
        return new Attempt(pair, reserved);
    }

    private static String ipKey(String ipAddress) {
        if (ipAddress == null || ipAddress.isBlank()) {
            return "unknown";
        }
        // One IPv6 customer usually controls a whole /64. The check keeps host names out of getByName.
        if (ipAddress.indexOf(':') >= 0 && ipAddress.matches("[0-9a-fA-F:.]+")) {
            try {
                if (InetAddress.getByName(ipAddress) instanceof Inet6Address address) {
                    return HexFormat.of().formatHex(Arrays.copyOf(address.getAddress(), 8)) + "/64";
                }
            } catch (UnknownHostException exception) {
                // Not an address after all; fall through to the raw value.
            }
        }
        return ipAddress.substring(0, Math.min(MAX_IP_KEY_LENGTH, ipAddress.length()));
    }

    /** One reserved attempt. It stays counted as a failure unless it is released. */
    public final class Attempt {

        private final AccountAndIp pair;
        private final List<Window> reserved;

        private Attempt(AccountAndIp pair, List<Window> reserved) {
            this.pair = pair;
            this.reserved = reserved;
        }

        public void succeeded() {
            synchronized (LoginRateLimiter.this) {
                knownAddresses.put(pair, Boolean.TRUE);
                release();
            }
        }

        public void release() {
            synchronized (LoginRateLimiter.this) {
                reserved.forEach(window -> window.used--);
            }
        }
    }

    private record AccountAndIp(String account, String ip) {}

    private static final class Window {

        private final Instant endsAt;
        private int used;

        private Window(Instant endsAt) {
            this.endsAt = endsAt;
        }
    }

    /** Every window has the same length, so insertion order is also expiry order. */
    private static final class WindowCounter {

        private final Duration length;
        private final LinkedHashMap<Object, Window> windows = new LinkedHashMap<>();

        private WindowCounter(Duration length) {
            this.length = length;
        }

        private Window current(Object key, Instant now) {
            var oldest = windows.values().iterator();
            while (oldest.hasNext() && !oldest.next().endsAt.isAfter(now)) {
                oldest.remove();
            }
            Window window = windows.get(key);
            if (window == null) {
                window = new Window(now.plus(length));
                windows.put(key, window);
                if (windows.size() > MAX_TRACKED_KEYS) {
                    windows.pollFirstEntry();
                }
            }
            return window;
        }
    }
}
