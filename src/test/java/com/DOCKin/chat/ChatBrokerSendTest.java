package com.DOCKin.chat;

import com.DOCKin.global.security.jwt.JwtUtil;
import com.DOCKin.global.testsupport.ContainerTestSupport;
import com.DOCKin.member.dto.CustomUserInfoDto;
import com.DOCKin.member.model.UserRole;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.messaging.converter.SimpleMessageConverter;
import org.springframework.messaging.simp.stomp.*;
import org.springframework.web.socket.*;
import org.springframework.web.socket.client.standard.StandardWebSocketClient;
import org.springframework.web.socket.messaging.WebSocketStompClient;

import java.lang.reflect.Type;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;

/** 브로커 목적지 직접 SEND는 멤버든 아니든 닿지 않고, 컨트롤러를 거친 전송은 닿는다 (#320). */

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class ChatBrokerSendTest extends ContainerTestSupport {
    @LocalServerPort int port;
    @Autowired JwtUtil jwtUtil;
    @Autowired JdbcClient jdbc;

    void user(String u) {
        jdbc.sql("INSERT INTO users (user_id, created_at, language_code, name, password, remaining_leave_days, role, ship_yard_area, tts_enabled) "
                + "VALUES (:u, now(), 'ko', 'x', 'x', 15, 'USER', 'A', false) ON CONFLICT (user_id) DO NOTHING").param("u", u).update();
    }
    int room(String... members) {
        for (String u : members) user(u);
        int r = jdbc.sql("INSERT INTO chat_rooms (created_at, creator_id, is_group, room_name) VALUES (now(), :u, true, 'r') RETURNING room_id")
                .param("u", members[0]).query(Integer.class).single();
        for (String u : members)
            jdbc.sql("INSERT INTO chat_members (joined_at, room_id, user_id) VALUES (now() - interval '1 minute', :r, :u)").param("r", r).param("u", u).update();
        return r;
    }
    StompSession connect(String u) throws Exception {
        WebSocketStompClient c = new WebSocketStompClient(new StandardWebSocketClient());
        c.setMessageConverter(new SimpleMessageConverter());
        StompHeaders h = new StompHeaders();
        h.add("token", "Bearer " + jwtUtil.createAccessToken(CustomUserInfoDto.builder().userId(u).name(u).password("x").role(UserRole.USER).build()));
        return c.connectAsync("ws://localhost:" + port + "/ws", (WebSocketHttpHeaders) null, h, new StompSessionHandlerAdapter() {}).get(10, TimeUnit.SECONDS);
    }
    BlockingQueue<String> subscribe(StompSession s, String dest) throws Exception {
        BlockingQueue<String> q = new LinkedBlockingQueue<>();
        s.subscribe(dest, new StompFrameHandler() {
            public Type getPayloadType(StompHeaders headers) { return byte[].class; }
            public void handleFrame(StompHeaders headers, Object p) { q.add(new String((byte[]) p, StandardCharsets.UTF_8)); }
        });
        Thread.sleep(700);
        return q;
    }
    void send(StompSession s, String dest, String json) {
        StompHeaders h = new StompHeaders();
        h.setDestination(dest);
        h.setContentType(org.springframework.util.MimeTypeUtils.APPLICATION_JSON);
        s.send(h, json.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    @DisplayName("비멤버가 /sub 로 직접 보낸 메시지는 방 구독자에게 닿지 않는다")
    void outsiderCannotPublishToBroker() throws Exception {
        int r = room("bs-owner", "bs-member");
        user("bs-outsider");
        BlockingQueue<String> q = subscribe(connect("bs-member"), "/sub/chat/room/" + r);

        send(connect("bs-outsider"), "/sub/chat/room/" + r, "{\"senderId\":\"bs-owner\",\"content\":\"FORGED\"}");

        Assertions.assertNull(q.poll(3, TimeUnit.SECONDS));
    }

    @Test
    @DisplayName("멤버도 /sub 로는 못 보내고, /pub 로 보내면 닿는다")
    void memberSendsOnlyThroughController() throws Exception {
        int r = room("bm-owner", "bm-member");
        BlockingQueue<String> q = subscribe(connect("bm-member"), "/sub/chat/room/" + r);

        send(connect("bm-owner"), "/sub/chat/room/" + r, "{\"content\":\"DIRECT\"}");
        Assertions.assertNull(q.poll(3, TimeUnit.SECONDS));

        send(connect("bm-owner"), "/pub/chat/message",
                "{\"roomId\":" + r + ",\"senderId\":\"bm-owner\",\"messageType\":\"TEXT\",\"content\":\"VIA-PUB\"}");
        String got = q.poll(5, TimeUnit.SECONDS);
        Assertions.assertNotNull(got);
        Assertions.assertTrue(got.contains("VIA-PUB"), got);
    }
}
