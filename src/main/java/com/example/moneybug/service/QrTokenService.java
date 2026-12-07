package com.example.moneybug.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 매장별 회전 QR 출근 토큰. 형식 v1.{storeId}.{step}.{n}.{base64url HMAC-SHA256(storeId:step:n)}.
 * 토큰은 출근 한 번에만 쓴다. 쓰이면 같은 step 의 다음 n 을 발급해 POS QR 이 바로 바뀐다.
 * 유효 시간: 자기 step(30초) + 끝난 뒤 GRACE_SECONDS.
 */
@Service
public class QrTokenService {

    public static final int PERIOD_SECONDS = 30;
    /** POS QR 이 바뀐 뒤에도 직전 토큰을 받아 주는 시간(스캔·네트워크 지연). */
    static final int GRACE_SECONDS = 5;

    private final byte[] key;
    /**
     * 쓰인 토큰 → 쓴 시각. 유효 시간이 지난 것은 markUsed 때 지운다.
     * shortcut: BE 메모리라 재시작하면 잊는다(재시작 직전에 쓴 토큰이 남은 수명 동안 한 번 더 통한다), BE 를 여러 개 띄우면 DB 로 옮긴다.
     */
    private final Map<String, Instant> used = new ConcurrentHashMap<>();

    public QrTokenService(@Value("${jwt.secret}") String secret) {
        this.key = ("qr:" + secret).getBytes(StandardCharsets.UTF_8);
    }

    /** 현재 step 에서 아직 쓰이지 않은 첫 토큰. */
    public String issue(Integer storeId, Instant now) {
        long step = step(now);
        for (int n = 0; ; n++) {
            String t = token(storeId, step, n);
            if (!used.containsKey(t)) {
                return t;
            }
        }
    }

    /** 현재 step 의 만료 시각(다음 step 시작). */
    public Instant expiresAt(Instant now) {
        return Instant.ofEpochSecond((step(now) + 1) * PERIOD_SECONDS);
    }

    /** 이 매장 토큰이고 현재 step 이거나 직전 step 이 끝난 지 GRACE_SECONDS 안이면 true. 쓰였는지는 보지 않는다(used). */
    public boolean verify(Integer storeId, String token, Instant now) {
        String[] p = token == null ? new String[0] : token.split("\\.", -1);
        if (p.length != 5) {
            return false;
        }
        long s;
        int n;
        try {
            s = Long.parseLong(p[2]);
            n = Integer.parseInt(p[3]);
        } catch (NumberFormatException e) {
            return false;
        }
        long cur = step(now);
        boolean fresh = s == cur || (s == cur - 1 && now.getEpochSecond() - cur * PERIOD_SECONDS < GRACE_SECONDS);
        return fresh && MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8),
                token(storeId, s, n).getBytes(StandardCharsets.UTF_8));
    }

    public boolean used(String token) {
        return used.containsKey(token);
    }

    /** 쓴 것으로 표시. 이미 쓰였으면 false — 같은 토큰으로 동시에 와도 하나만 true. */
    public boolean markUsed(String token, Instant now) {
        Instant dead = now.minusSeconds(PERIOD_SECONDS + GRACE_SECONDS); // 이보다 전에 쓴 토큰은 이미 만료
        used.values().removeIf(t -> t.isBefore(dead));
        return used.putIfAbsent(token, now) == null;
    }

    private static long step(Instant now) {
        return now.getEpochSecond() / PERIOD_SECONDS;
    }

    private String token(Integer storeId, long step, int n) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            byte[] sig = mac.doFinal((storeId + ":" + step + ":" + n).getBytes(StandardCharsets.UTF_8));
            return "v1." + storeId + "." + step + "." + n + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(sig);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }
}
