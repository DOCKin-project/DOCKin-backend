package com.DOCKin.chat;

import com.DOCKin.chat.dto.ChatMessageRequestDto;
import com.DOCKin.chat.dto.MessageType;
import com.DOCKin.chat.service.ChatService;
import com.DOCKin.global.testsupport.ContainerTestSupport;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** 방 미리보기 컬럼은 255자다. 더 긴 메시지도 저장되고, 미리보기만 잘린다 (#321). */
@SpringBootTest
class ChatLongMessageTest extends ContainerTestSupport {

    @Autowired private ChatService chatService;
    @Autowired private JdbcClient jdbc;

    @ParameterizedTest(name = "\"{1}\" x {2}")
    @DisplayName("255자 경계를 넘는 메시지는 본문 전체가 저장되고 미리보기는 255자다")
    @CsvSource({"a, a, 255, 255", "b, a, 256, 255", "c, 가, 1000, 255", "d, 😀, 300, 255"})
    void longMessage(String key, String unit, int count, int previewLength) {
        String user = "lm-" + key;
        jdbc.sql("""
                INSERT INTO users (user_id, created_at, language_code, name, password,
                                   remaining_leave_days, role, ship_yard_area, tts_enabled)
                VALUES (:u, now(), 'ko', 'x', 'x', 15, 'USER', 'A', false)
                """).param("u", user).update();
        int room = jdbc.sql("INSERT INTO chat_rooms (created_at, creator_id, is_group, room_name) VALUES (now(), :u, true, 'r') RETURNING room_id")
                .param("u", user).query(Integer.class).single();
        jdbc.sql("INSERT INTO chat_members (joined_at, room_id, user_id) VALUES (now(), :r, :u)")
                .param("r", room).param("u", user).update();
        String content = unit.repeat(count);

        chatService.saveMessage(ChatMessageRequestDto.builder()
                .roomId(room).senderId(user).content(content).messageType(MessageType.TEXT).build());

        assertEquals(content, jdbc.sql("SELECT content FROM chat_messages WHERE room_id = :r")
                .param("r", room).query(String.class).single());
        assertEquals(unit.repeat(previewLength), jdbc.sql("SELECT last_message_content FROM chat_rooms WHERE room_id = :r")
                .param("r", room).query(String.class).single());
    }
}
