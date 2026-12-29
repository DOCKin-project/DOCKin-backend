package com.DOCKin.member.service;

import com.DOCKin.global.error.BusinessException;
import com.DOCKin.global.error.ErrorCode;
import com.DOCKin.global.security.jwt.JwtBlacklist;
import com.DOCKin.global.security.jwt.JwtUtil;
import com.DOCKin.global.testsupport.ContainerTestSupport;
import com.DOCKin.member.dto.CustomUserInfoDto;
import com.DOCKin.member.model.UserRole;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 리프레시 토큰 폐기가 <b>DB에 남는가</b> (#228).
 *
 * <p>{@code MemberServiceTest}는 {@code deleteByUserId}가 불렸는지만 본다. 삭제 뒤에 던지는 예외가 트랜잭션을
 * 되돌리면 호출은 있었어도 행은 살아 있는데, Mockito로는 그 차이가 안 보인다. 그래서 커밋된 행을 직접 센다.
 */
@SpringBootTest
@DisplayName("리프레시 토큰 재사용 감지 - 폐기가 커밋된다 (#228)")
class RefreshTokenRevocationTest extends ContainerTestSupport {

    private static final String VICTIM = "rt-victim";
    private static final String BYSTANDER = "rt-other";

    @Autowired private MemberService memberService;
    @Autowired private JwtUtil jwtUtil;
    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void data() {
        cleanup();
        for (String id : new String[]{VICTIM, BYSTANDER}) {
            jdbc.update("""
                    INSERT INTO users (user_id, name, password, role, language_code,
                                       ship_yard_area, remaining_leave_days, tts_enabled, work_shift, created_at)
                    VALUES (?, '이름', 'x', 'USER', 'ko', '1구역', 15, false, 'MORNING', now())
                    """, id);
        }
    }

    @AfterEach
    void cleanup() {
        jdbc.update("DELETE FROM refresh_token WHERE user_id LIKE 'rt-%'");
        jdbc.update("DELETE FROM users WHERE user_id LIKE 'rt-%'");
    }

    @Test
    @DisplayName("옛 토큰이 다시 오면 저장된 행이 지워지고, 최신 토큰도 더는 통하지 않는다")
    void reuseRevokesCurrentToken() {
        String current = store(VICTIM);
        String stale = token(VICTIM, "옛 토큰");

        assertInvalid(stale);

        assertThat(rows(VICTIM)).as("폐기가 롤백되면 1로 남는다").isZero();
        assertInvalid(current);
    }

    @Test
    @DisplayName("재사용이 감지돼도 다른 사용자의 토큰은 그대로다")
    void reuseLeavesOthersAlone() {
        store(VICTIM);
        String others = store(BYSTANDER);

        assertInvalid(token(VICTIM, "옛 토큰"));

        assertThat(memberService.refresh(others).getRefreshToken()).isNotBlank();
    }

    @Test
    @DisplayName("서명이 틀린 토큰은 거부만 하고 저장된 토큰을 지우지 않는다 - 아무나 남을 로그아웃시킬 수 없다")
    void forgedTokenDoesNotRevoke() {
        String current = store(VICTIM);

        assertInvalid(current.substring(0, current.lastIndexOf('.') + 1) + "AAAA");

        assertThat(rows(VICTIM)).isEqualTo(1);
    }

    private String store(String userId) {
        String token = token(userId, "현재 토큰");
        jdbc.update("INSERT INTO refresh_token (user_id, token) VALUES (?, ?)", userId, JwtBlacklist.fingerprint(token));
        return token;
    }

    /** 이름 클레임만 다르게 해 같은 초에 만들어도 서로 다른 토큰이 되게 한다. */
    private String token(String userId, String name) {
        return jwtUtil.createRefreshToken(
                CustomUserInfoDto.builder().userId(userId).name(name).role(UserRole.USER).build());
    }

    private void assertInvalid(String token) {
        assertThatThrownBy(() -> memberService.refresh(token))
                .isInstanceOf(BusinessException.class)
                .extracting("errorCode").isEqualTo(ErrorCode.INVALID_TOKEN);
    }

    private int rows(String userId) {
        return jdbc.queryForObject("SELECT count(*) FROM refresh_token WHERE user_id = ?", Integer.class, userId);
    }
}
