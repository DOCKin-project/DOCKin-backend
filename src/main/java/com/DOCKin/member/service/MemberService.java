package com.DOCKin.member.service;

import com.DOCKin.global.error.BusinessException;
import com.DOCKin.global.error.ErrorCode;
import com.DOCKin.global.security.jwt.JwtBlacklist;
import com.DOCKin.global.security.jwt.JwtUtil;
import com.DOCKin.member.dto.*;
import com.DOCKin.member.event.AccessTokenRevoked;
import com.DOCKin.member.event.MemberWithdrawn;
import com.DOCKin.member.login.LoginAttempts;
import com.DOCKin.member.model.Member;
import com.DOCKin.member.model.RefreshToken;
import com.DOCKin.member.model.UserRole;
import com.DOCKin.member.model.WorkShift;
import com.DOCKin.member.repository.MemberRepository;
import com.DOCKin.member.repository.RefreshTokenRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDateTime;

@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class MemberService{
    private final JwtUtil jwtUtil;
    private final MemberRepository memberRepository;
    private final RefreshTokenRepository refreshTokenRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtBlacklist jwtBlacklist;
    private final LoginAttempts loginAttempts;
    private final ApplicationEventPublisher eventPublisher;

    /** 없는 사용자에게 돌릴 bcrypt 해시. 값은 무의미하고 비용만 같으면 된다("dummy"의 해시). */
    private static final String DUMMY_HASH = "$2a$10$7EqJtq98hPqEX7fNZaFWoOhi5XkfM9x1Sgb4c5Z0zVfLg5T5Yqz0K";
    //로그인 로직
    @Transactional
    public LoginResponseDto login(LoginRequestDto dto){
        // "없는 사원번호"와 "틀린 비밀번호"를 같은 답으로 돌려준다. 다르게 답하면 로그인 창이
        // 사원번호 목록을 확인해 주는 도구가 된다(P2-18-8). 없는 사용자에게도 bcrypt를 한 번 돌려
        // 응답 시간으로도 가르지 못하게 한다 — 그래서 orElseThrow가 아니라 map이다.
        //
        // 시도 제한은 bcrypt 앞이다(P2-18-12). 막힌 요청이 해시를 태우면 제한이 CPU 소모의 도구가 된다.
        // 없는 사원번호도 같은 카운터로 센다 — 있는 계정만 세면 429가 존재 여부를 말해 준다.
        loginAttempts.check(dto.getUserId());
        // 탈퇴 회원은 "없는 사원번호"와 같은 답이다(#100) — 다르게 답하면 탈퇴 여부가 새어 나간다.
        Member member = memberRepository.findByUserId(dto.getUserId()).filter(m -> !m.isDeleted()).orElse(null);
        String storedHash = member != null ? member.getPassword() : DUMMY_HASH;
        boolean matches = passwordEncoder.matches(dto.getPassword(), storedHash);
        if (member == null || !matches) {
            loginAttempts.failed(dto.getUserId());
            throw new BusinessException(ErrorCode.LOGIN_INPUT_INVALID);
        }
        loginAttempts.succeeded(dto.getUserId());
        CustomUserInfoDto info = CustomUserInfoDto.builder()
                .userId(member.getUserId())
                .name(member.getName())
                .role(member.getRole())
                .build();

    String accessToken=jwtUtil.createAccessToken(info);
    String refreshToken=jwtUtil.createRefreshToken(info);
    String name = member.getName();
        UserRole role = member.getRole();

        RefreshToken refreshTokenEntity= RefreshToken.builder()
                .userId(member.getUserId())
                .token(JwtBlacklist.fingerprint(refreshToken))
                .build();
        refreshTokenRepository.save(refreshTokenEntity);
    return new LoginResponseDto(accessToken,refreshToken,name,role);
    }

    /**
     * 액세스 토큰 갱신. <b>리프레시 토큰은 한 번 쓰면 버린다(회전).</b>
     *
     * <p>이전에는 이 경로가 없었다(백로그 P2-18-5). 로그인이 리프레시 토큰을 저장까지 해 두고
     * 아무도 쓰지 않아, 액세스 토큰이 만료되면 재로그인뿐이었다.
     *
     * <h3>서명만으로는 부족하다 — DB에 있는 것과 같아야 한다</h3>
     * 서명이 맞아도 {@code refresh_token} 테이블의 것과 같아야 한다. 테이블에는 원문이 아니라
     * SHA-256만 둔다(#229) — DB나 백업이 새도 그 값으로는 갱신할 수 없다.
     * 액세스 토큰은 종류를 보고 먼저 거른다. 잘못 낸 것이지 재사용이 아니라서 폐기하지 않는다.
     * 종류가 없는 예전 리프레시 토큰은 해시가 맞으면 받는다 — 배포 때 다시 로그인하지 않게 하려는 것이다.
     *
     * <h3>재사용은 탈취로 본다</h3>
     * 서명은 유효한데 저장된 것과 다르면, 이미 회전돼 버린 옛 토큰이다. 정상 클라이언트는 옛 것을
     * 다시 낼 일이 없으므로 누군가 복사해 둔 것이다. 그 사용자의 리프레시 토큰을 지워 양쪽 다
     * 다시 로그인하게 한다 — 도둑과 주인 중 누가 진짜인지 서버는 모르고, 둘 다 끊는 것이 안전하다.
     *
     * <p><b>거부하면서도 커밋해야 한다(#228).</b> {@code BusinessException}은 런타임 예외라 기본 설정이면
     * 방금 지운 행이 되살아난다. 그래서 {@code noRollbackFor}를 둔다. 이 메서드에서 쓰기 뒤에 던지는 곳은
     * 재사용 감지 하나뿐이다 — 쓰기를 더하면 이 설정부터 다시 봐야 한다.
     */
    @Transactional(noRollbackFor = BusinessException.class)
    public LoginResponseDto refresh(String refreshToken) {
        if (!jwtUtil.isValidToken(refreshToken) || jwtUtil.isAccessToken(refreshToken)) {
            throw new BusinessException(ErrorCode.INVALID_TOKEN);
        }
        String userId = jwtUtil.getUserId(refreshToken);

        RefreshToken stored = refreshTokenRepository.findById(userId)
                .orElseThrow(() -> new BusinessException(ErrorCode.INVALID_TOKEN));
        if (!stored.getToken().equals(JwtBlacklist.fingerprint(refreshToken))) {
            log.warn("리프레시 토큰 재사용 감지 - 사용자의 토큰을 폐기합니다. userId={}", userId);
            refreshTokenRepository.deleteByUserId(userId);
            throw new BusinessException(ErrorCode.INVALID_TOKEN);
        }

        Member member = memberRepository.findByUserId(userId)
                .orElseThrow(() -> new BusinessException(ErrorCode.USER_NOT_FOUND));
        CustomUserInfoDto info = CustomUserInfoDto.builder()
                .userId(member.getUserId())
                .name(member.getName())
                .role(member.getRole())
                .build();

        String newAccessToken = jwtUtil.createAccessToken(info);
        String newRefreshToken = jwtUtil.createRefreshToken(info);
        // PK가 user_id라 save가 덮어쓴다 - 사용자당 리프레시 토큰은 하나다.
        refreshTokenRepository.save(RefreshToken.builder()
                .userId(userId)
                .token(JwtBlacklist.fingerprint(newRefreshToken))
                .build());
        return new LoginResponseDto(newAccessToken, newRefreshToken, member.getName(), member.getRole());
    }

    //로그아웃 로직
    @Transactional
    public void logout(LogOutRequestDto dto){
        // 리프레시 토큰 없이 온 로그아웃도 액세스 토큰은 막아야 한다.
        if (dto.getRefreshToken() != null) {
            refreshTokenRepository.deleteByToken(JwtBlacklist.fingerprint(dto.getRefreshToken()));
        }
        String token = dto.getAccessToken();
        if(token.startsWith("Bearer ")){
            token = token.substring(7);
        }
        long expiration = jwtUtil.getExpiration(token);
        jwtBlacklist.add(token,expiration);
        // 이 토큰으로 이미 열린 WebSocket도 닫는다 — 블랙리스트는 다음 CONNECT부터만 막는다(StompRevocation).
        eventPublisher.publishEvent(new AccessTokenRevoked(token));
    }

    //회원가입 로직
    @Transactional
    public String signup(MemberRequestDto dto) {
        if(memberRepository.existsById(dto.getUserId())) {
            throw new BusinessException(ErrorCode.USERID_DUPLICATION);
        }
        String encodedPassword = passwordEncoder.encode(dto.getPassword());
        Member member = Member.builder()
                .userId(dto.getUserId())
                .name(dto.getName())
                .password(encodedPassword)
                // 가입자는 언제나 USER다. 요청 본문의 값을 믿으면 누구나 ADMIN으로 가입한다(P2-18-1).
                .role(UserRole.USER)
                .language_code(dto.getLanguage_code())
                .tts_enabled(dto.getTts_enabled())
                .shipYardArea(dto.getShipYardArea())
                .workShift(dto.getWorkShift() != null ? dto.getWorkShift() : WorkShift.MORNING)
                .build();
        memberRepository.save(member);
        return member.getUserId();
    }

    /**
     * 회원탈퇴. <b>본인만.</b>
     *
     * <p>이전에는 경로 변수의 userId를 그대로 지웠다 — 인증만 있으면 남의 계정을 탈퇴시킬 수
     * 있었다(P2-18-2). 존재 여부보다 먼저 본인인지를 본다: 남의 ID로 왔을 때 "없는 사용자"와
     * "있는 사용자"를 다르게 답하면 계정 목록을 캐는 데 쓰인다.
     *
     * <p><b>행을 지우지 않는다</b>(#100, 사용자 결정: 비활성화 + 익명화). 예전 {@code delete}는 {@code users}를 참조하는
     * FK 9개가 전부 NO ACTION이라 근태·일지가 하나라도 있으면 500이었다 — 가입 직후가 아니면 탈퇴가 불가능했다.
     * 기록은 남기고 {@link Member#withdraw}로 이름·비밀번호를 지운다. 인증 필터가 요청마다 회원을 다시 읽어
     * 탈퇴 회원을 거르므로({@code CustomUserDetailsService}) 남아 있는 액세스 토큰도 바로 무효다.
     *
     * @param userId      지우려는 계정 (경로 변수)
     * @param requesterId 요청한 사람 (인증 주체)
     */
    @Transactional
    public void deleteAccount(String userId, String requesterId){
        if (!userId.equals(requesterId)) {
            throw new BusinessException(ErrorCode.ACCESS_DENIED);
        }
        Member member = memberRepository.findByUserId(userId)
                .filter(m -> !m.isDeleted())
                .orElseThrow(()-> new BusinessException(ErrorCode.USER_NOT_FOUND));
        member.withdraw(LocalDateTime.now());
        refreshTokenRepository.deleteByUserId(userId);
        // 열린 WebSocket은 요청마다 회원을 다시 읽지 않는다 — 커밋 뒤 닫는다(StompRevocation).
        eventPublisher.publishEvent(new MemberWithdrawn(userId));
    }
}