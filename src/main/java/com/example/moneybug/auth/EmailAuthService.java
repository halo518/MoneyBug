package com.example.moneybug.auth;

import com.example.moneybug.auth.AuthService.Tokens;
import com.example.moneybug.entity.User;
import com.example.moneybug.repository.UserRepository;
import com.example.moneybug.service.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/** 이메일·비밀번호 가입/로그인과 메일 인증 코드. 카카오 계정과는 별도 계정이다. */
@Service
public class EmailAuthService {

    // shortcut: 이메일 가입자는 kakao_id 에 "email:<소문자 이메일>" 을 넣는다(NOT NULL UNIQUE 를 그대로 써서 중복 가입을 막는다).
    // 카카오 계정과 연결하거나 이메일 변경을 만들 때 전용 컬럼으로 옮긴다.
    static final String ID_PREFIX = "email:";

    static final Duration CODE_TTL = Duration.ofMinutes(10);
    static final int CODE_MAX_FAILS = 5;
    static final Duration SEND_GAP = Duration.ofSeconds(60);
    static final int SEND_PER_HOUR = 5;
    static final Duration LOGIN_WINDOW = Duration.ofMinutes(15);
    static final int LOGIN_MAX_FAILS = 10;
    private static final int BCRYPT_MAX_BYTES = 72;

    private static final Logger log = LoggerFactory.getLogger(EmailAuthService.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    private static final class Code {
        final String value;
        final Instant expiresAt;
        int fails;

        Code(String value, Instant expiresAt) {
            this.value = value;
            this.expiresAt = expiresAt;
        }
    }

    private final AuthService authService;
    private final UserRepository userRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    private final ObjectProvider<JavaMailSender> mailSender;
    private final TransactionTemplate tx;
    private final String mailHost;
    private final String mailFrom;
    private final boolean devLoginEnabled;
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder();
    /** 없는 이메일로 로그인해도 bcrypt 비교를 한 번 해서 응답 시간으로 가입 여부를 알 수 없게 한다. */
    private final String dummyHash = encoder.encode("dummy-password");

    // shortcut: 코드와 시도 횟수는 메모리에 둔다(BE 인스턴스 1개 전제, 재시작하면 사라짐). 인스턴스를 늘리면 DB 로 옮긴다.
    private final Map<String, Code> codes = new HashMap<>();
    private final Map<String, Deque<Instant>> sends = new HashMap<>();
    private final Map<String, Deque<Instant>> loginFails = new HashMap<>();

    Clock clock = Clock.systemUTC();

    public EmailAuthService(AuthService authService, UserRepository userRepository,
                            RefreshTokenRepository refreshTokenRepository,
                            ObjectProvider<JavaMailSender> mailSender,
                            PlatformTransactionManager txManager,
                            @Value("${spring.mail.host:}") String mailHost,
                            @Value("${auth.mail.from:}") String mailFrom,
                            @Value("${auth.dev-login.enabled:false}") boolean devLoginEnabled) {
        this.authService = authService;
        this.userRepository = userRepository;
        this.refreshTokenRepository = refreshTokenRepository;
        this.mailSender = mailSender;
        this.tx = new TransactionTemplate(txManager);
        this.mailHost = mailHost == null ? "" : mailHost.trim();
        this.mailFrom = mailFrom == null ? "" : mailFrom.trim();
        this.devLoginEnabled = devLoginEnabled;
    }

    /** 인증 코드를 메일로 보낸다. [purpose] 는 signup 또는 reset. */
    public void requestCode(String rawEmail, String purpose) {
        String email = normalize(rawEmail);
        boolean signup = "signup".equals(purpose);
        boolean exists = find(email) != null;
        if (signup && exists) {
            throw taken();
        }
        if (mailHost.isEmpty() && !devLoginEnabled) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "MAIL_NOT_CONFIGURED", "지금은 인증 메일을 보낼 수 없어요");
        }
        String code = String.format("%06d", RANDOM.nextInt(1_000_000));
        String key = purpose + ":" + email;
        synchronized (this) {
            Instant now = clock.instant();
            // 가입과 재설정은 따로 센다(가입 직후 재설정을 막지 않는다).
            Deque<Instant> sent = recent(sends, key, now.minus(Duration.ofHours(1)));
            if (!sent.isEmpty() && sent.peekLast().isAfter(now.minus(SEND_GAP))) {
                throw tooMany("잠시 뒤에 다시 요청해 주세요");
            }
            if (sent.size() >= SEND_PER_HOUR) {
                throw tooMany("인증 메일을 너무 많이 요청했어요. 1시간 뒤에 다시 시도해 주세요");
            }
            sent.addLast(now);
            // 가입하지 않은 이메일의 재설정 요청은 성공처럼 답하고 메일은 보내지 않는다(가입 여부를 알려 주지 않는다).
            if (!signup && !exists) {
                return;
            }
            codes.values().removeIf(c -> c.expiresAt.isBefore(now));
            codes.put(key, new Code(code, now.plus(CODE_TTL)));
        }
        try {
            send(email, code, signup);
        } catch (MailException e) {
            synchronized (this) {
                codes.remove(key);
            }
            log.warn("인증 메일 발송 실패: {}", e.getClass().getSimpleName());
            throw new ApiException(HttpStatus.BAD_GATEWAY, "MAIL_FAILED", "인증 메일을 보내지 못했어요. 이메일 주소를 확인해 주세요");
        }
    }

    public Tokens signup(String rawEmail, String code, String password, String rawName) {
        String email = normalize(rawEmail);
        String name = rawName.trim();
        requirePassword(password);
        verifyCode("signup:" + email, code);
        String hash = encoder.encode(password);
        try {
            return tx.execute(s -> {
                User user = new User();
                user.setKakaoId(ID_PREFIX + email);
                user.setEmail(email);
                user.setName(name);
                user.setFullName(name);
                user.setPasswordHash(hash);
                return authService.issue(userRepository.save(user).getId().longValue());
            });
        } catch (DataIntegrityViolationException e) {
            throw taken();
        }
    }

    public Tokens login(String rawEmail, String password) {
        String email = normalize(rawEmail);
        synchronized (this) {
            if (recent(loginFails, email, clock.instant().minus(LOGIN_WINDOW)).size() >= LOGIN_MAX_FAILS) {
                throw tooMany("로그인을 여러 번 실패했어요. 15분 뒤에 다시 시도해 주세요");
            }
        }
        User user = find(email);
        boolean hasPassword = user != null && user.getPasswordHash() != null;
        boolean ok = !tooLong(password)
                && encoder.matches(password, hasPassword ? user.getPasswordHash() : dummyHash) && hasPassword;
        if (!ok) {
            synchronized (this) {
                Instant now = clock.instant();
                recent(loginFails, email, now.minus(LOGIN_WINDOW)).addLast(now);
            }
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "이메일 또는 비밀번호가 맞지 않아요");
        }
        synchronized (this) {
            loginFails.remove(email);
        }
        Long userId = user.getId().longValue();
        return tx.execute(s -> authService.issue(userId));
    }

    /** 메일 코드로 새 비밀번호를 정하고 모든 기기에서 로그아웃시킨다. */
    public void resetPassword(String rawEmail, String code, String password) {
        String email = normalize(rawEmail);
        requirePassword(password);
        verifyCode("reset:" + email, code);
        String hash = encoder.encode(password);
        tx.executeWithoutResult(s -> {
            User user = find(email);
            if (user == null) {
                throw invalidCode();
            }
            user.setPasswordHash(hash);
            userRepository.save(user);
            refreshTokenRepository.deleteAllByUserId(user.getId().longValue());
        });
        synchronized (this) {
            loginFails.remove(email);
        }
    }

    /** 맞으면 코드를 소모한다. 틀리면 400, [CODE_MAX_FAILS] 번 틀리면 코드를 버린다. */
    private synchronized void verifyCode(String key, String code) {
        Code stored = codes.get(key);
        if (stored == null || stored.expiresAt.isBefore(clock.instant())) {
            codes.remove(key);
            throw invalidCode();
        }
        if (!MessageDigest.isEqual(stored.value.getBytes(StandardCharsets.UTF_8),
                String.valueOf(code).getBytes(StandardCharsets.UTF_8))) {
            if (++stored.fails >= CODE_MAX_FAILS) {
                codes.remove(key);
            }
            throw invalidCode();
        }
        codes.remove(key);
    }

    private void send(String email, String code, boolean signup) {
        if (mailHost.isEmpty()) {
            // 로컬 검증용(DEV_LOGIN_ENABLED=true 일 때만 여기로 온다).
            log.info("[DEV MAIL] {} 인증 코드 {}", email, code);
            return;
        }
        SimpleMailMessage message = new SimpleMailMessage();
        if (!mailFrom.isEmpty()) {
            message.setFrom(mailFrom);
        }
        message.setTo(email);
        message.setSubject("[돈벌래] 인증 코드 " + code);
        message.setText("돈벌래 " + (signup ? "회원가입" : "비밀번호 재설정") + " 인증 코드는 " + code + " 입니다.\n"
                + CODE_TTL.toMinutes() + "분 안에 입력해 주세요.\n\n요청한 적이 없다면 이 메일을 무시해 주세요.");
        mailSender.getObject().send(message);
    }

    private User find(String email) {
        return userRepository.findByKakaoId(ID_PREFIX + email).orElse(null);
    }

    /** [since] 이후 기록만 남긴 목록. 호출하는 쪽이 잠금을 잡고 있어야 한다. */
    private Deque<Instant> recent(Map<String, Deque<Instant>> map, String email, Instant since) {
        map.values().removeIf(d -> d.isEmpty() || d.peekLast().isBefore(since));
        Deque<Instant> deque = map.computeIfAbsent(email, k -> new ArrayDeque<>());
        while (!deque.isEmpty() && deque.peekFirst().isBefore(since)) {
            deque.pollFirst();
        }
        return deque;
    }

    private static String normalize(String email) {
        return email.trim().toLowerCase(Locale.ROOT);
    }

    private static boolean tooLong(String password) {
        return password.getBytes(StandardCharsets.UTF_8).length > BCRYPT_MAX_BYTES;
    }

    /** bcrypt 는 72바이트까지만 쓴다. 글자 수 검증(8~72자)은 요청 record 가 하고, 여기서는 한글처럼 바이트가 긴 경우를 막는다. */
    private static void requirePassword(String password) {
        if (tooLong(password)) {
            throw ApiException.badRequest("INVALID_PASSWORD", "비밀번호가 너무 길어요");
        }
    }

    private static ApiException taken() {
        return ApiException.conflict("EMAIL_TAKEN", "이미 가입한 이메일이에요");
    }

    private static ApiException invalidCode() {
        return ApiException.badRequest("INVALID_CODE", "인증 코드가 맞지 않거나 만료됐어요");
    }

    private static ApiException tooMany(String message) {
        return new ApiException(HttpStatus.TOO_MANY_REQUESTS, "TOO_MANY_REQUESTS", message);
    }
}
