package com.agito.anime.service;

import com.agito.anime.common.BizException;
import com.agito.anime.common.ErrorCode;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.function.LongSupplier;

/**
 * 登录失败保护：连续 5 次密码错误锁定 30 分钟，到期自动解除；登录成功清零。
 * 状态按用户名归一化后隔离，时间源可注入以便单元测试锁定/解锁边界。
 */
@Component
public class LoginAttemptGuard {

    public static final int MAX_FAIL = 5;
    public static final Duration LOCK_DURATION = Duration.ofMinutes(30);

    private final LongSupplier clock;
    private final ConcurrentMap<String, Failure> failures = new ConcurrentHashMap<>();

    public LoginAttemptGuard() {
        this(System::currentTimeMillis);
    }

    LoginAttemptGuard(LongSupplier clock) {
        this.clock = clock;
    }

    /** 登录前调用：仍在锁定期内则拒绝，已到期则惰性释放。 */
    public void assertAllowed(String username) {
        String key = keyOf(username);
        Failure f = failures.get(key);
        if (f == null) return;
        long now = clock.getAsLong();
        if (f.lockedUntilMillis > now) {
            throw new BizException(ErrorCode.ACCOUNT_LOCKED,
                    "密码错误次数过多，账号已锁定，请 " + f.remainingMinutes(now) + " 分钟后再试");
        }
        if (f.lockedUntilMillis > 0) {
            failures.remove(key, f);
        }
    }

    /** 记录一次密码错误，返回当前连续失败次数；第 5 次起进入 30 分钟锁定期。 */
    public int recordFailure(String username) {
        String key = keyOf(username);
        long now = clock.getAsLong();
        Failure next = failures.compute(key, (k, prev) -> {
            if (prev == null || (prev.lockedUntilMillis > 0 && prev.lockedUntilMillis <= now)) {
                return new Failure(1, 0L);
            }
            int count = prev.count + 1;
            long lockedUntil = count >= MAX_FAIL ? now + LOCK_DURATION.toMillis() : 0L;
            return new Failure(count, lockedUntil);
        });
        return next.count;
    }

    public boolean isLocked(String username) {
        Failure f = failures.get(keyOf(username));
        return f != null && f.lockedUntilMillis > clock.getAsLong();
    }

    public void reset(String username) {
        failures.remove(keyOf(username));
    }

    private String keyOf(String username) {
        return username == null ? "" : username.trim().toLowerCase(Locale.ROOT);
    }

    private record Failure(int count, long lockedUntilMillis) {
        long remainingMinutes(long now) {
            return Math.max(1L, (lockedUntilMillis - now + 59_999L) / 60_000L);
        }
    }
}
