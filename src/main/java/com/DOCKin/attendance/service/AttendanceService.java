package com.DOCKin.attendance.service;

import com.DOCKin.attendance.dto.AttendanceDailySummaryDto;
import com.DOCKin.attendance.dto.AttendanceDto;
import com.DOCKin.attendance.dto.ClockInRequestDto;
import com.DOCKin.attendance.dto.ClockOutRequestDto;
import com.DOCKin.global.error.BusinessException;
import com.DOCKin.global.error.ErrorCode;
import com.DOCKin.attendance.model.Attendance;
import com.DOCKin.attendance.model.WorkDay;
import com.DOCKin.member.model.Member;
import com.DOCKin.member.model.UserRole;
import com.DOCKin.member.model.WorkShift;
import com.DOCKin.attendance.repository.AttendanceRepository;
import com.DOCKin.member.repository.MemberRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.temporal.ChronoUnit;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static com.DOCKin.attendance.dto.AttendanceDto.fromEntity;

@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class AttendanceService {
    private static final long LOCK_WAIT_SECONDS = 3L;
    private static final long LOCK_LEASE_SECONDS = 3L;

    private final AttendanceRepository attendanceRepository;
    private final MemberRepository memberRepository;
    private final RedissonClient redissonClient;
    private final Clock clock;
    private final TransactionTemplate transactionTemplate;


    //출근로직
    //ADR-0001: 락 대기시간이 DB 트랜잭션에 포함되지 않도록, 이 메서드는 트랜잭션에 참여하지 않는다.
    //클래스 레벨 @Transactional(readOnly = true)를 그냥 상속받으면 INSERT가 읽기 전용 커넥션에서 막히므로 NOT_SUPPORTED로 명시한다.
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public AttendanceDto clockin(String userId, ClockInRequestDto dto) {
        // 락 키의 날짜는 근무일이 아니라 벽시계 날짜다. 근무일(WorkDay)은 사용자의 교대를 알아야 계산되는데
        // 락은 DB를 보기 전에 잡는다(ADR-0001). 키는 더블클릭을 3초 안에서 가르는 용도라 무엇으로 나누든 상관없고,
        // 자정을 걸치는 두 요청이 다른 키를 받으면 DB 유니크(2차 방어선)가 받는다.
        LocalDate today = LocalDate.now(clock);
        String lockKey = "attendance:lock:" + userId + ":" + today;
        RLock lock = redissonClient.getLock(lockKey);

        boolean locked;
        try {
            locked = lock.tryLock(LOCK_WAIT_SECONDS, LOCK_LEASE_SECONDS, TimeUnit.SECONDS);
        } catch (Exception e) {
            // 1차 방어선(Redis) 사용 불가 - 2차 방어선(DB 유니크 제약)에 위임하고 진행한다.
            log.warn("Redis 분산락을 사용할 수 없어 DB 제약으로 폴백합니다. userId={}, cause={}", userId, e.toString());
            return clockInTx(userId, dto);
        }

        if (!locked) {
            // 동시 요청이 이미 같은 유저/날짜로 처리 중인 상태
            throw new BusinessException(ErrorCode.ATTENDANCE_ALREADY_CHECKED);
        }

        try {
            return clockInTx(userId, dto);
        } finally {
            release(lock, userId);
        }
    }

    // 여기까지 오면 출근은 이미 커밋됐거나 자기 예외를 던지는 중이다. 해제 실패가 그 결과를 덮으면 안 된다 —
    // lease(3초)가 확인과 해제 사이에 끝나거나 Redis가 끊기면 unlock은 예외를 던진다(#264). 남은 키는 lease로 풀린다.
    private void release(RLock lock, String userId) {
        try {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        } catch (Exception e) {
            log.warn("출근 분산락을 놓지 못했습니다. lease 만료로 풀립니다. userId={}, cause={}", userId, e.toString());
        }
    }

    // 조회·중복 확인·저장을 트랜잭션 하나로 묶는다. Spring AOP는 같은 클래스 내부 호출(this.doClockIn())에
    // 프록시를 못 붙이므로 애노테이션 대신 TransactionTemplate 으로 경계를 잡는다.
    //
    // 원래는 리포지토리 호출 셋이 각자 트랜잭션이었다("두 호출 사이 원자성은 락과 유니크 제약이 보장하므로
    // 묶을 필요가 없다"). 정합성은 맞았지만 커넥션이 문제였다 — NOT_SUPPORTED 범위 안에서 리포지토리
    // 트랜잭션이 끝나도 첫 조회가 잡은 커넥션이 요청 끝까지 반납되지 않아(HikariCP 누수 감지 스택이
    // findByUserId 를 가리켰다) save() 가 두 번째 커넥션을 요구했고, 동시 출근 10건이면 풀 10개를 각자
    // 하나씩 쥔 채 서로를 기다리는 풀 데드락이 났다(#115, AWS 밤 15). 트랜잭션 하나면 커넥션도 하나다.
    private AttendanceDto clockInTx(String userId, ClockInRequestDto dto) {
        try {
            return transactionTemplate.execute(status -> doClockIn(userId, dto));
        } catch (DataIntegrityViolationException e) {
            // 유니크 제약 위반은 커밋(flush) 시점에 나므로 execute 바깥에서 잡는다.
            throw new BusinessException(ErrorCode.ATTENDANCE_ALREADY_CHECKED);
        }
    }

    private AttendanceDto doClockIn(String userId, ClockInRequestDto dto) {
        Member member = memberRepository.findByUserId(userId)
                .orElseThrow(() -> new BusinessException(ErrorCode.USER_NOT_FOUND));
        LocalDateTime now = LocalDateTime.now(clock);
        // 근무일·지각은 교대 기준이다(WorkDay, ADR-0010). 야간조 00:30 출근은 "전날 근무일의 지각"이지
        // "오늘의 정상 출근"이 아니다 — 예전 LocalDate.now()·시각 비교는 둘 다 후자로 판정했다(#98).
        Attendance attendance = Attendance.clockIn(member, now, dto.getInLocation());
        if (attendanceRepository.findByMemberAndWorkDate(member, attendance.getWorkDate()).isPresent()) {
            throw new BusinessException(ErrorCode.ATTENDANCE_ALREADY_CHECKED);
        }
        try {
            Attendance saved = attendanceRepository.save(attendance);
            return fromEntity(saved);
        } catch (DataIntegrityViolationException e) {
            // 2차 방어선: 유니크 제약 위반 = 이미 출근 처리됨 (Redis 락 미사용/실패 경로에서 도달 가능)
            throw new BusinessException(ErrorCode.ATTENDANCE_ALREADY_CHECKED);
        }
    }

    /**
     * 퇴근. <b>날짜로 찾지 않고 열린 기록을 닫는다.</b>
     *
     * <p>예전에는 {@code findByMemberAndWorkDate(오늘)}이었다. 야간조는 어제 근무일의 행을 오늘 새벽에 닫아야 하므로
     * 항상 {@code ATTENDANCE_NOT_CHECKED_IN}이었다(#98). 근무일을 다시 계산해 찾을 수도 있지만, 닫을 대상은 결국
     * "출근은 있고 퇴근은 없는 가장 최근 행" 하나다 — 그걸 직접 묻는다.
     *
     * <p>그 행이 너무 오래됐으면(출근 뒤 {@link WorkDay#MAX_OPEN_SPAN}) 닫지 않고 409로 거부한다. 어제 퇴근을 잊은
     * 사람이 오늘 퇴근을 누르면 30시간 근무 행이 생기는데, 그건 데이터가 아니라 오염이다. 정리는 관리자 수정 또는
     * 미퇴근 배치(P3)의 일이다.
     */
    @Transactional
    public AttendanceDto clockout(String userId, ClockOutRequestDto dto){
        Member member = memberRepository.findByUserId(userId)
                .orElseThrow(()-> new BusinessException(ErrorCode.USER_NOT_FOUND));
        LocalDateTime now = LocalDateTime.now(clock);
        Attendance attendance = attendanceRepository
                .findFirstByMemberAndClockInTimeIsNotNullAndClockOutTimeIsNullOrderByClockInTimeDesc(member)
                .orElseThrow(() -> {
                    // 열린 기록이 없다: 오늘 출근을 안 했거나, 이미 퇴근했다. 둘을 가른다 — 앱 메시지가 다르다.
                    boolean closedToday = attendanceRepository
                            .findByMemberAndWorkDate(member, WorkDay.of(member.workShiftOrDefault(), now))
                            .filter(a -> a.getClockOutTime() != null)
                            .isPresent();
                    return new BusinessException(closedToday
                            ? ErrorCode.ATTENDANCE_ALREADY_CHECKED_OUT
                            : ErrorCode.ATTENDANCE_NOT_CHECKED_IN);
                });
        if (WorkDay.isStale(attendance.getClockInTime(), now)) {
            log.warn("[근태] 잊힌 출근 기록에 퇴근 시도 - userId={}, clockIn={}, now={}", userId, attendance.getClockInTime(), now);
            throw new BusinessException(ErrorCode.ATTENDANCE_CLOCK_IN_STALE);
        }
        attendance.clockOut(now, dto.getOutLocation());
        return fromEntity(attendance);
    }

    /** {@code from}·{@code to}를 둘 다 안 주면 오늘까지 이 일수. 앱의 "최근 한 달" 화면 기준이다. */
    static final int DEFAULT_RANGE_DAYS = 31;
    /** 한 요청이 돌려줄 수 있는 최대 기간. 없으면 {@code from=2000-01-01}로 상한이 다시 사라진다. */
    static final int MAX_RANGE_DAYS = 366;

    /**
     * 개인 근태 조회 — 기간으로 (P2-20-6).
     *
     * <p>상한 없이 전부 주던 것을 바꿨다. 1인 1일 1행이라 당장은 작지만 자라기만 하고, 앱은 어차피
     * 월 단위로 본다. {@code to}가 없으면 오늘, {@code from}이 없으면 {@code to}에서
     * {@link #DEFAULT_RANGE_DAYS} 전. 둘 다 없으면 "오늘까지 최근 한 달"이다. 날짜는 {@link Clock} 기준 —
     * 출퇴근 판정과 같은 시계를 쓴다.
     *
     * <p>{@code from > to}는 400({@code INVALID_DATE_RANGE}), {@link #MAX_RANGE_DAYS}를 넘으면
     * 400({@code ATTENDANCE_RANGE_TOO_LONG}). 조용히 잘라 주지 않는다 — 잘렸는지 클라이언트가 알 수 없다.
     */
    @Transactional(readOnly = true)
    public List<AttendanceDto> getMyAttendanceRecords(String userId, LocalDate from, LocalDate to){
        LocalDate end = to != null ? to : LocalDate.now(clock);
        LocalDate start = from != null ? from : end.minusDays(DEFAULT_RANGE_DAYS - 1);
        if (start.isAfter(end)) {
            throw new BusinessException(ErrorCode.INVALID_DATE_RANGE);
        }
        if (ChronoUnit.DAYS.between(start, end) + 1 > MAX_RANGE_DAYS) {
            throw new BusinessException(ErrorCode.ATTENDANCE_RANGE_TOO_LONG);
        }

        Member member = memberRepository.findByUserId(userId)
                .orElseThrow(()-> new BusinessException(ErrorCode.USER_NOT_FOUND));

        List<Attendance> records = attendanceRepository
                .findByMemberAndWorkDateBetweenOrderByWorkDateDesc(member, start, end);

        return records.stream()
                .map(AttendanceDto::fromEntity)
                .collect(Collectors.toList());
    }

    /**
     * 관리자 대시보드의 하루 인원 집계 (P2-17-4). {@code date} 생략은 오늘, {@code shipYardArea} 생략은 관리자 자신의 구역,
     * {@code workShift} 생략은 전 근무조.
     *
     * <p>다른 구역을 볼 수 있다 — 휴가 승인이 관리자의 구역을 보지 않는 것과 같다. 미래 날짜도 막지 않는다:
     * 휴가 승인이 그 기간의 {@code VACATION} 행을 미리 만들므로(P2-1) 내일의 휴가 인원은 이미 의미가 있다.
     * ADMIN 검사는 {@code /api/*}{@code /admin/**} 경로 규칙과 여기, 두 겹(P2-18-6).
     */
    @Transactional(readOnly = true)
    public AttendanceDailySummaryDto getDailySummary(String adminUserId, LocalDate date, String shipYardArea,
                                                     WorkShift workShift) {
        Member admin = memberRepository.findByUserId(adminUserId)
                .orElseThrow(() -> new BusinessException(ErrorCode.USER_NOT_FOUND));
        if (admin.getRole() != UserRole.ADMIN) {
            throw new BusinessException(ErrorCode.ACCESS_DENIED);
        }
        LocalDate day = date != null ? date : LocalDate.now(clock);
        String area = shipYardArea != null ? shipYardArea : admin.getShipYardArea();

        Object[] row = attendanceRepository.summarizeByAreaAndDate(area, workShift, day,
                day.atStartOfDay()).get(0);
        return new AttendanceDailySummaryDto(day, area, workShift,
                count(row[0]), count(row[1]), count(row[2]), count(row[3]), count(row[4]), count(row[5]), count(row[6]));
    }

    /** 집계 컬럼은 {@code Long}이고, 구역에 사람이 없으면 SUM이 NULL이다. */
    private static long count(Object v) {
        return v == null ? 0L : ((Number) v).longValue();
    }
}
