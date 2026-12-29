package com.DOCKin.chat.repository;

import com.DOCKin.chat.model.ChatMembers;
import com.DOCKin.chat.model.ChatRooms;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;


import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

public interface ChatMembersRepository extends JpaRepository<ChatMembers,Integer> {
boolean existsByChatRoomsAndMemberUserId(ChatRooms chatRooms, String userId);

@Modifying
    @Transactional
    void deleteByChatRoomsAndMemberUserId(ChatRooms chatRooms,String userId);

    long countByChatRooms(ChatRooms rooms);

    /** 방장 승계 대상 — 가장 먼저 들어온 멤버(#106). 같은 시각이면 id가 작은 쪽. */
    Optional<ChatMembers> findFirstByChatRoomsOrderByJoinedAtAscIdAsc(ChatRooms rooms);

    Optional<ChatMembers> findByChatRoomsRoomIdAndMemberUserId(Integer roomId, String userId);

    boolean existsByChatRoomsRoomIdAndMemberUserId(Integer roomId, String userId);

    List<ChatMembers> findByChatRoomsRoomId(Integer roomId);

    /** 이미 멤버면 아무것도 하지 않는다. 겹친 초대가 유니크 제약(V22)에 걸려 실패하지 않게(#230). */
    @Modifying
    @Query(nativeQuery = true, value = """
            INSERT INTO chat_members (room_id, user_id, joined_at, last_read_seq)
            VALUES (:roomId, :userId, :joinedAt, 0)
            ON CONFLICT (room_id, user_id) DO NOTHING
            """)
    int insertIfAbsent(@Param("roomId") Integer roomId, @Param("userId") String userId,
                       @Param("joinedAt") LocalDateTime joinedAt);

    // last_read_time 갱신은 ChatJdbcRepository에 있다. 엔티티를 거치지 않는 UPDATE라 여기 두지 않는다.
}
