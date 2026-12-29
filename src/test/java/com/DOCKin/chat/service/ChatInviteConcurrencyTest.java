package com.DOCKin.chat.service;

import com.DOCKin.chat.dto.ChatRoomUpdateRequestDto;
import com.DOCKin.global.testsupport.ContainerTestSupport;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.ReflectionUtils;

import java.lang.reflect.Field;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;

/** 같은 사람을 동시에 두 번 초대해도 멤버 행은 하나인가 (#230). */
@SpringBootTest
class ChatInviteConcurrencyTest extends ContainerTestSupport {

    private static final String BOSS = "ci-boss";
    private static final String MATE = "ci-mate";
    private static final String GUEST = "ci-guest";

    @Autowired private ChatRoomService service;
    @Autowired private JdbcClient jdbc;
    @Autowired private TransactionTemplate tx;

    private Integer roomId;

    @BeforeEach
    void data() {
        clean();
        for (String u : new String[]{BOSS, MATE, GUEST}) {
            jdbc.sql("""
                    INSERT INTO users (user_id, created_at, language_code, name, password,
                                       remaining_leave_days, role, ship_yard_area, tts_enabled)
                    VALUES (:u, now(), 'ko', 'ci', 'x', 15, 'USER', 'A', false)
                    """).param("u", u).update();
        }
        roomId = jdbc.sql("""
                INSERT INTO chat_rooms (room_name, is_group, creator_id, created_at)
                VALUES ('ci', true, :u, now()) RETURNING room_id
                """).param("u", BOSS).query(Integer.class).single();
        for (String u : new String[]{BOSS, MATE}) {
            jdbc.sql("INSERT INTO chat_members (room_id, user_id, joined_at, last_read_seq) VALUES (:r, :u, now(), 0)")
                    .param("r", roomId).param("u", u).update();
        }
    }

    @AfterEach
    void clean() {
        jdbc.sql("DELETE FROM chat_members WHERE user_id LIKE 'ci-%'").update();
        jdbc.sql("DELETE FROM chat_rooms WHERE creator_id = :u").param("u", BOSS).update();
        jdbc.sql("DELETE FROM users WHERE user_id LIKE 'ci-%'").update();
    }

    private static ChatRoomUpdateRequestDto invite(String userId) {
        ChatRoomUpdateRequestDto dto = new ChatRoomUpdateRequestDto();
        Field field = ReflectionUtils.findField(ChatRoomUpdateRequestDto.class, "addParticipantIds");
        ReflectionUtils.makeAccessible(field);
        ReflectionUtils.setField(field, dto, List.of(userId));
        return dto;
    }

    @Test
    @DisplayName("커밋 전인 초대와 겹친 초대는 둘 다 성공하고 멤버 행은 하나")
    void 동시_초대() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Future<?> second = tx.execute(status -> {
                service.reviseChatRoom(roomId, BOSS, invite(GUEST));
                // 첫 초대가 커밋되기 전에 둘째를 보낸다. 둘째의 "이미 멤버인가"는 여기서 아직 거짓이다.
                Future<?> other = pool.submit(() -> service.reviseChatRoom(roomId, BOSS, invite(GUEST)));
                try {
                    other.get(3, TimeUnit.SECONDS);
                } catch (TimeoutException waitingForLock) {
                    // 유니크 제약이 있으면 둘째 INSERT는 첫째의 커밋을 기다린다.
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
                return other;
            });
            second.get(10, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }

        assertThat(jdbc.sql("SELECT count(*) FROM chat_members WHERE room_id = :r AND user_id = :u")
                .param("r", roomId).param("u", GUEST).query(Long.class).single()).isEqualTo(1L);
    }
}
