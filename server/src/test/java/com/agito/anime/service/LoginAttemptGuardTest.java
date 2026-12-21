package com.agito.anime.service;

import com.agito.anime.common.BizException;
import com.agito.anime.common.ErrorCode;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

class LoginAttemptGuardTest {

    @Test
    void locksAfterFiveFailuresAndUnlocksAfterThirtyMinutes() {
        AtomicLong now = new AtomicLong(1_000_000L);
        LoginAttemptGuard guard = new LoginAttemptGuard(now::get);

        for (int i = 1; i <= 4; i++) {
            assertEquals(i, guard.recordFailure("Alice"));
            assertFalse(guard.isLocked("alice"));
        }
        assertEquals(5, guard.recordFailure("alice"));
        assertTrue(guard.isLocked("ALICE"));

        BizException locked = assertThrows(BizException.class, () -> guard.assertAllowed("alice"));
        assertEquals(ErrorCode.ACCOUNT_LOCKED, locked.getCode());

        now.addAndGet(Duration.ofMinutes(29).toMillis());
        assertTrue(guard.isLocked("alice"), "29 分钟时仍应处于锁定期");
        assertThrows(BizException.class, () -> guard.assertAllowed("alice"));

        now.addAndGet(Duration.ofMinutes(1).toMillis());
        assertDoesNotThrow(() -> guard.assertAllowed("alice"), "满 30 分钟应自动解锁");
        assertFalse(guard.isLocked("alice"));
        assertEquals(1, guard.recordFailure("alice"), "解锁后重新从第 1 次开始计数");
    }

    @Test
    void successfulLoginResetsFailureCounter() {
        LoginAttemptGuard guard = new LoginAttemptGuard(System::currentTimeMillis);
        guard.recordFailure("bob");
        guard.recordFailure("bob");
        guard.reset("bob");
        assertEquals(1, guard.recordFailure("BOB"));
        assertFalse(guard.isLocked("bob"));
    }
}
