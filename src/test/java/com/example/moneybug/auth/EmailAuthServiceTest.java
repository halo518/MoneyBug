package com.example.moneybug.auth;

import com.example.moneybug.auth.jwt.JwtProvider;
import com.example.moneybug.auth.kakao.KakaoClient;
import com.example.moneybug.entity.User;
import com.example.moneybug.repository.UserRepository;
import com.example.moneybug.service.ApiException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** DB·SMTP 없이 이메일 가입·로그인·재설정 규칙을 검증한다. 사용자 저장소는 메모리 Map 으로 흉내 낸다. */
class EmailAuthServiceTest {

    private static final String EMAIL = "a@b.kr";
    private static final String PW = "password1";

    private final UserRepository userRepository = mock(UserRepository.class);
    private final RefreshTokenRepository refreshTokenRepository = mock(RefreshTokenRepository.class);
    private final JwtProvider jwtProvider = mock(JwtProvider.class);
    private final JavaMailSender mailSender = mock(JavaMailSender.class);
    private final Map<String, User> users = new HashMap<>();
    private Instant now = Instant.parse("2026-12-01T00:00:00Z");
    private EmailAuthService service;

    @BeforeEach
    void setUp() {
        service = service("smtp.test", false);
    }

    @SuppressWarnings("unchecked")
    private EmailAuthService service(String mailHost, boolean devLogin) {
        when(userRepository.findByKakaoId(anyString())).thenAnswer(inv -> Optional.ofNullable(users.get(inv.<String>getArgument(0))));
        when(userRepository.save(any(User.class))).thenAnswer(inv -> {
            User u = inv.getArgument(0);
            if (u.getId() == null) {
                if (users.containsKey(u.getKakaoId())) {
                    throw new DataIntegrityViolationException("dup");
                }
                u.setId(users.size() + 1);
            }
            users.put(u.getKakaoId(), u);
            return u;
        });
        when(refreshTokenRepository.save(any(RefreshToken.class))).thenAnswer(inv -> inv.getArgument(0));
        when(jwtProvider.createAccessToken(any(Long.class))).thenReturn("jwt");
        PlatformTransactionManager txManager = mock(PlatformTransactionManager.class);
        AuthService authService = new AuthService(mock(KakaoClient.class), userRepository, refreshTokenRepository,
                jwtProvider, txManager, 1209600L, false, "");
        ObjectProvider<JavaMailSender> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(mailSender);
        EmailAuthService s = new EmailAuthService(authService, userRepository, refreshTokenRepository, provider,
                txManager, mailHost, "no-reply@test", devLogin);
        s.clock = new Clock() {
            @Override public java.time.ZoneId getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return now; }
        };
        return s;
    }

    /** 코드를 요청하고 가장 최근 메일 본문에서 6자리를 꺼낸다. */
    private String requestCode(String email, String purpose) {
        service.requestCode(email, purpose);
        ArgumentCaptor<SimpleMailMessage> mail = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(mailSender, atLeastOnce()).send(mail.capture());
        Matcher m = Pattern.compile("\\d{6}").matcher(mail.getValue().getText());
        m.find();
        return m.group();
    }

    private void signup() {
        service.signup(EMAIL, requestCode(EMAIL, "signup"), PW, " 김알바 ");
    }

    private static ApiException fails(Runnable r) {
        return assertThrows(ApiException.class, r::run);
    }

    private static String wrong(String code) {
        return code.equals("000000") ? "111111" : "000000";
    }

    @Test
    void signupCreatesUserAndIssuesTokens() {
        String code = requestCode(" A@B.kr ", "signup");
        AuthService.Tokens tokens = service.signup("A@b.kr", code, PW, " 김알바 ");

        assertEquals("jwt", tokens.accessToken());
        User u = users.get("email:a@b.kr");
        assertEquals("a@b.kr", u.getEmail());
        assertEquals("김알바", u.getName());
        assertEquals("김알바", u.getFullName());
        assertNotEquals(PW, u.getPasswordHash());
    }

    @Test
    void codeIsSingleUse() {
        String code = requestCode(EMAIL, "signup");
        service.signup(EMAIL, code, PW, "김");
        assertEquals("INVALID_CODE", fails(() -> service.signup(EMAIL, code, PW, "김")).getCode());
    }

    @Test
    void codeIsDroppedAfterFiveWrongTries() {
        String code = requestCode(EMAIL, "signup");
        for (int i = 0; i < EmailAuthService.CODE_MAX_FAILS; i++) {
            assertEquals("INVALID_CODE", fails(() -> service.signup(EMAIL, wrong(code), PW, "김")).getCode());
        }
        assertEquals("INVALID_CODE", fails(() -> service.signup(EMAIL, code, PW, "김")).getCode());
    }

    @Test
    void codeExpires() {
        String code = requestCode(EMAIL, "signup");
        now = now.plus(EmailAuthService.CODE_TTL).plusSeconds(1);
        assertEquals("INVALID_CODE", fails(() -> service.signup(EMAIL, code, PW, "김")).getCode());
    }

    @Test
    void resetCodeDoesNotWorkForSignup() {
        signup();
        now = now.plus(Duration.ofMinutes(2));
        String code = requestCode(EMAIL, "reset");
        assertEquals("INVALID_CODE", fails(() -> service.signup(EMAIL, code, PW, "김")).getCode());
    }

    @Test
    void takenEmailIsRejected() {
        signup();
        now = now.plus(Duration.ofMinutes(2));
        ApiException e = fails(() -> service.requestCode(EMAIL, "signup"));
        assertEquals("EMAIL_TAKEN", e.getCode());
        assertEquals(HttpStatus.CONFLICT, e.getStatus());
    }

    @Test
    void resendIsRateLimited() {
        service.requestCode(EMAIL, "signup");
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, fails(() -> service.requestCode(EMAIL, "signup")).getStatus());
        for (int i = 1; i < EmailAuthService.SEND_PER_HOUR; i++) {
            now = now.plus(Duration.ofMinutes(2));
            service.requestCode(EMAIL, "signup");
        }
        now = now.plus(Duration.ofMinutes(2));
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, fails(() -> service.requestCode(EMAIL, "signup")).getStatus());
        now = now.plus(Duration.ofHours(1));
        service.requestCode(EMAIL, "signup");
    }

    @Test
    void loginSucceedsAndWrongPasswordLooksLikeUnknownEmail() {
        signup();
        assertEquals("jwt", service.login("A@B.KR", PW).accessToken());

        ApiException wrongPw = fails(() -> service.login(EMAIL, "password2"));
        ApiException unknown = fails(() -> service.login("nobody@b.kr", PW));
        assertEquals(HttpStatus.UNAUTHORIZED, wrongPw.getStatus());
        assertEquals("INVALID_CREDENTIALS", wrongPw.getCode());
        assertEquals(wrongPw.getCode(), unknown.getCode());
        assertEquals(wrongPw.getMessage(), unknown.getMessage());
    }

    @Test
    void kakaoUserWithoutPasswordCannotLoginByEmail() {
        User kakao = new User();
        kakao.setId(9);
        kakao.setKakaoId("email:k@b.kr"); // 해시가 없는 행
        users.put(kakao.getKakaoId(), kakao);
        assertEquals("INVALID_CREDENTIALS", fails(() -> service.login("k@b.kr", PW)).getCode());
    }

    @Test
    void loginLocksAfterTenFailuresAndUnlocksLater() {
        signup();
        for (int i = 0; i < EmailAuthService.LOGIN_MAX_FAILS; i++) {
            assertEquals(HttpStatus.UNAUTHORIZED, fails(() -> service.login(EMAIL, "password2")).getStatus());
        }
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, fails(() -> service.login(EMAIL, PW)).getStatus());
        now = now.plus(EmailAuthService.LOGIN_WINDOW).plusSeconds(1);
        assertEquals("jwt", service.login(EMAIL, PW).accessToken());
    }

    @Test
    void resetChangesPasswordAndRevokesRefreshTokens() {
        signup();
        now = now.plus(Duration.ofMinutes(2));
        service.resetPassword(EMAIL, requestCode(EMAIL, "reset"), "newpassword");

        verify(refreshTokenRepository).deleteAllByUserId(1L);
        assertEquals("INVALID_CREDENTIALS", fails(() -> service.login(EMAIL, PW)).getCode());
        assertEquals("jwt", service.login(EMAIL, "newpassword").accessToken());
    }

    @Test
    void resetForUnknownEmailSendsNothing() {
        service.requestCode("nobody@b.kr", "reset");
        verify(mailSender, never()).send(any(SimpleMailMessage.class));
    }

    @Test
    void passwordOver72BytesIsRejected() {
        String code = requestCode(EMAIL, "signup");
        assertEquals("INVALID_PASSWORD", fails(() -> service.signup(EMAIL, code, "비".repeat(25), "김")).getCode());
        assertEquals("INVALID_CREDENTIALS", fails(() -> service.login(EMAIL, "비".repeat(25))).getCode());
    }

    @Test
    void mailFailureGives502AndDropsCode() {
        doThrow(new MailSendException("x")).when(mailSender).send(any(SimpleMailMessage.class));
        assertEquals("MAIL_FAILED", fails(() -> service.requestCode(EMAIL, "signup")).getCode());
    }

    @Test
    void withoutSmtpCodeRequestIs503UnlessDevLogin() {
        ApiException e = fails(() -> service("", false).requestCode(EMAIL, "signup"));
        assertEquals("MAIL_NOT_CONFIGURED", e.getCode());
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, e.getStatus());

        service("", true).requestCode(EMAIL, "signup"); // 로그로만 남긴다
        verify(mailSender, never()).send(any(SimpleMailMessage.class));
    }
}
