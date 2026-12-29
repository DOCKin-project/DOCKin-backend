package com.DOCKin.member.service;

import com.DOCKin.global.config.StompHandler;
import com.DOCKin.global.error.BusinessException;
import com.DOCKin.global.testsupport.ContainerTestSupport;
import com.DOCKin.global.security.jwt.JwtAuthFilter;
import com.DOCKin.global.security.jwt.JwtBlacklist;
import com.DOCKin.global.security.jwt.JwtUtil;
import com.DOCKin.member.dto.LogOutRequestDto;
import com.DOCKin.member.dto.LoginRequestDto;
import com.DOCKin.member.dto.LoginResponseDto;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.SignatureAlgorithm;
import io.jsonwebtoken.io.Decoders;
import io.jsonwebtoken.security.Keys;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.MessageDeliveryException;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;

import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.HashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/** 리프레시 토큰은 갱신에만 쓰이고, DB에는 원문이 남지 않는다 (#229). */
@SpringBootTest
@DisplayName("리프레시 토큰 분리와 해시 저장 (#229)")
class RefreshTokenSeparationTest extends ContainerTestSupport {

    private static final String USER = "rs-user";
    private static final String PASSWORD = "pw-1234!";

    @Autowired private MemberService memberService;
    @Autowired private CustomUserDetailsService userDetailsService;
    @Autowired private JwtUtil jwtUtil;
    @Autowired private JwtBlacklist blacklist;
    @Autowired private StompHandler stompHandler;
    @Autowired private PasswordEncoder passwordEncoder;
    @Autowired private JdbcTemplate jdbc;
    @Value("${jwt.secret}") private String secret;

    @BeforeEach
    void data() {
        cleanup();
        jdbc.update("""
                INSERT INTO users (user_id, name, password, role, language_code,
                                   ship_yard_area, remaining_leave_days, tts_enabled, work_shift, created_at)
                VALUES (?, '이름', ?, 'USER', 'ko', '1구역', 15, false, 'MORNING', now())
                """, USER, passwordEncoder.encode(PASSWORD));
    }

    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
        jdbc.update("DELETE FROM refresh_token WHERE user_id LIKE 'rs-%'");
        jdbc.update("DELETE FROM users WHERE user_id LIKE 'rs-%'");
    }

    @Test
    @DisplayName("HTTP: 액세스 토큰은 인증을 세우고 리프레시 토큰은 세우지 못한다")
    void httpAcceptsOnlyAccessToken() throws Exception {
        LoginResponseDto login = login();

        assertThat(authenticates(login.getAccessToken())).isTrue();
        assertThat(authenticates(login.getRefreshToken())).isFalse();
    }

    @Test
    @DisplayName("STOMP CONNECT: 리프레시 토큰은 거부한다")
    void stompRejectsRefreshToken() {
        LoginResponseDto login = login();

        connect(login.getAccessToken());
        assertThatThrownBy(() -> connect(login.getRefreshToken())).isInstanceOf(MessageDeliveryException.class);
    }

    @Test
    @DisplayName("DB에는 원문이 없고, 받은 원문으로 갱신과 로그아웃이 된다")
    void storesHashOnly() {
        LoginResponseDto login = login();
        assertThat(stored()).isNotEqualTo(login.getRefreshToken()).matches("[0-9a-f]{64}");

        LoginResponseDto next = memberService.refresh(login.getRefreshToken());
        assertThat(stored()).isNotEqualTo(next.getRefreshToken()).matches("[0-9a-f]{64}");

        LogOutRequestDto logout = new LogOutRequestDto(next.getAccessToken(), next.getRefreshToken());
        memberService.logout(logout);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM refresh_token WHERE user_id = ?", Integer.class, USER)).isZero();
    }

    @Test
    @DisplayName("갱신 자리에 액세스 토큰을 내면 거부만 하고 리프레시 토큰은 남긴다")
    void accessTokenAtRefreshDoesNotRevoke() {
        LoginResponseDto login = login();

        assertThatThrownBy(() -> memberService.refresh(login.getAccessToken())).isInstanceOf(BusinessException.class);

        assertThat(memberService.refresh(login.getRefreshToken()).getAccessToken()).isNotBlank();
    }

    @Test
    @DisplayName("배포 전 토큰(종류 없음): 옮긴 행으로 갱신은 되고, API 인증에는 못 쓴다")
    void legacyTokenMigrates() throws Exception {
        String legacy = Jwts.builder()
                .setSubject(USER)
                .setExpiration(new Date(System.currentTimeMillis() + 3_600_000))
                .signWith(Keys.hmacShaKeyFor(Decoders.BASE64.decode(secret)), SignatureAlgorithm.HS256)
                .compact();
        jdbc.update("INSERT INTO refresh_token (user_id, token) VALUES (?, ?)", USER, legacy);
        jdbc.execute(new ClassPathResource("db/migration/V21__hash_refresh_tokens.sql")
                .getContentAsString(StandardCharsets.UTF_8));

        assertThat(authenticates(legacy)).isFalse();
        assertThat(memberService.refresh(legacy).getAccessToken()).isNotBlank();
    }

    private LoginResponseDto login() {
        return memberService.login(new LoginRequestDto(USER, PASSWORD));
    }

    private String stored() {
        return jdbc.queryForObject("SELECT token FROM refresh_token WHERE user_id = ?", String.class, USER);
    }

    private boolean authenticates(String token) throws Exception {
        SecurityContextHolder.clearContext();
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/worklog");
        request.addHeader("Authorization", "Bearer " + token);
        new JwtAuthFilter(userDetailsService, jwtUtil, blacklist).doFilter(request, new MockHttpServletResponse(), mock(FilterChain.class));
        return SecurityContextHolder.getContext().getAuthentication() != null;
    }

    private void connect(String token) {
        StompHeaderAccessor accessor = StompHeaderAccessor.create(StompCommand.CONNECT);
        accessor.addNativeHeader("token", "Bearer " + token);
        accessor.setSessionId("rs-session");
        accessor.setSessionAttributes(new HashMap<>());
        accessor.setLeaveMutable(true);
        stompHandler.preSend(MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders()),
                mock(MessageChannel.class));
    }
}
