package com.DOCKin.global.config;

import com.DOCKin.global.error.BusinessException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.messaging.Message;
import org.springframework.messaging.MessageChannel;
import org.springframework.messaging.simp.stomp.StompCommand;
import org.springframework.messaging.simp.stomp.StompHeaderAccessor;
import org.springframework.messaging.support.MessageBuilder;

import java.util.HashMap;

import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** 클라이언트가 보낼 수 있는 곳은 컨트롤러({@code /pub/})뿐이다 (#320). 브로커 목적지로 바로 보내면 멤버 검사를 건너뛴다. */
@ExtendWith(MockitoExtension.class)
class StompHandlerSendAuthorizationTest {

    @Mock private com.DOCKin.global.security.jwt.JwtUtil jwtUtil;
    @Mock private com.DOCKin.chat.repository.ChatMembersRepository chatMembersRepository;
    @Mock private com.DOCKin.chat.presence.Presence presence;
    @Mock private com.DOCKin.global.security.jwt.JwtBlacklist jwtBlacklist;
    @Mock private com.DOCKin.member.repository.MemberRepository memberRepository;
    @Mock private MessageChannel channel;
    @InjectMocks private StompHandler handler;

    @ParameterizedTest(name = "{0} {1} 은 통과한다")
    @CsvSource({"SEND, /pub/chat/message", "MESSAGE, /pub/chat/message"})
    void pubDestinationPasses(StompCommand command, String destination) {
        Message<?> message = frame(command, destination);
        assertSame(message, handler.preSend(message, channel));
    }

    @ParameterizedTest(name = "{0} {1} 은 거부한다")
    @DisplayName("/pub/ 밖의 목적지는 거부한다")
    @CsvSource(nullValues = "null", value = {
            "SEND, /sub/chat/room/10",
            "SEND, /sub/user/u2/rooms",
            "SEND, /sub/user/u2/errors",
            "SEND, /user/u2/sub/chat/room/10",
            "SEND, /pub",
            "SEND, /publish/x",
            "SEND, null",
            "MESSAGE, /sub/chat/room/10"})
    void otherDestinationRejected(StompCommand command, String destination) {
        assertThrows(BusinessException.class, () -> handler.preSend(frame(command, destination), channel));
    }

    private static Message<?> frame(StompCommand command, String destination) {
        StompHeaderAccessor accessor = StompHeaderAccessor.create(command);
        accessor.setSessionId("s1");
        if (destination != null) {
            accessor.setDestination(destination);
        }
        accessor.setSessionAttributes(new HashMap<>());
        accessor.setLeaveMutable(true);
        return MessageBuilder.createMessage(new byte[0], accessor.getMessageHeaders());
    }
}
