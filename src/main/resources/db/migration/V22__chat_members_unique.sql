-- V22: chat_members에 (room_id, user_id) 유니크 (#230)
--
-- 초대는 "이미 멤버인가"를 보고 저장해, 같은 사람을 동시에 두 번 초대하면 행이 둘 생겼다.
-- 그 뒤 단건 조회(findByChatRoomsRoomIdAndMemberUserId, Optional)가 IncorrectResultSizeDataAccessException으로 500.
-- 이 인덱스는 room_id로 시작하는 조회도 받는다.

-- 1. 중복 정리. 가장 많이 읽은 행(last_read_seq)을 남기고, 같으면 먼저 들어온 행. 지운 수는 NOTICE로 남긴다.
DO $$
DECLARE
    removed bigint;
BEGIN
    WITH ranked AS (
        SELECT id,
               row_number() OVER (PARTITION BY room_id, user_id ORDER BY last_read_seq DESC, id) AS rn
        FROM chat_members
    )
    DELETE FROM chat_members m
    USING ranked r
    WHERE m.id = r.id AND r.rn > 1;
    GET DIAGNOSTICS removed = ROW_COUNT;
    RAISE NOTICE 'chat_members 중복 % 행 정리', removed;
END $$;

-- 2. 제약.
ALTER TABLE chat_members DROP CONSTRAINT IF EXISTS uk_chat_members_room_user;
ALTER TABLE chat_members ADD CONSTRAINT uk_chat_members_room_user UNIQUE (room_id, user_id);
