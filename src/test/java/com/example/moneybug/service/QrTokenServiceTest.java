package com.example.moneybug.service;

import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class QrTokenServiceTest {

    private final QrTokenService svc = new QrTokenService("test-secret-of-at-least-32-bytes-long!!");
    private final Instant t0 = Instant.ofEpochSecond(30_000); // step 시작

    @Test
    void issuedTokenVerifies() {
        assertTrue(svc.verify(1, svc.issue(1, t0), t0));
    }

    @Test
    void validForOwnStepPlusGraceOnly() {
        String token = svc.issue(1, t0);
        assertTrue(svc.verify(1, token, t0.plusSeconds(29)));
        assertTrue(svc.verify(1, token, t0.plusSeconds(30 + QrTokenService.GRACE_SECONDS - 1)));
        assertFalse(svc.verify(1, token, t0.plusSeconds(30 + QrTokenService.GRACE_SECONDS)));
        assertFalse(svc.verify(1, token, t0.plusSeconds(59)));
        assertFalse(svc.verify(1, token, t0.minusSeconds(1)), "미래 step 토큰");
    }

    @Test
    void otherStoreRejected() {
        assertFalse(svc.verify(2, svc.issue(1, t0), t0));
    }

    @Test
    void forgedOrMissingRejected() {
        String token = svc.issue(1, t0);
        assertFalse(svc.verify(1, token.substring(0, token.length() - 2) + "xx", t0));
        assertFalse(svc.verify(1, "v1.1.1000.0.AAAA", t0));
        assertFalse(svc.verify(1, token.replace(".1000.0.", ".1000.1."), t0));
        assertFalse(svc.verify(1, "v1.1.1000.AAAA", t0));
        assertFalse(svc.verify(1, "v1.1.x.0.AAAA", t0));
        assertFalse(svc.verify(1, null, t0));
        assertFalse(svc.verify(1, "", t0));
        assertFalse(new QrTokenService("other-secret-of-at-least-32-bytes!!!!!").verify(1, token, t0));
    }

    @Test
    void usedTokenCannotBeMarkedAgainAndNextTokenIssued() {
        String token = svc.issue(1, t0);
        assertEquals(token, svc.issue(1, t0.plusSeconds(10)), "쓰기 전에는 step 안에서 같은 토큰");
        assertTrue(svc.markUsed(token, t0));
        assertTrue(svc.used(token));
        assertFalse(svc.markUsed(token, t0.plusSeconds(1)));
        String next = svc.issue(1, t0.plusSeconds(1));
        assertNotEquals(token, next);
        assertTrue(svc.verify(1, next, t0.plusSeconds(1)));
        assertFalse(svc.used(next));
    }

    @Test
    void usedRecordsDroppedAfterTokenLifetime() {
        String token = svc.issue(1, t0);
        svc.markUsed(token, t0);
        svc.markUsed("other", t0.plusSeconds(30 + QrTokenService.GRACE_SECONDS + 1));
        assertFalse(svc.used(token));
    }

    @Test
    void concurrentMarkUsedOnlyOneWins() throws Exception {
        int n = 16;
        String token = svc.issue(1, t0);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(n);
        try {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                results.add(pool.submit(() -> {
                    go.await();
                    return svc.markUsed(token, t0);
                }));
            }
            go.countDown();
            int wins = 0;
            for (Future<Boolean> f : results) {
                wins += f.get() ? 1 : 0;
            }
            assertEquals(1, wins);
        } finally {
            pool.shutdownNow();
        }
    }
}
