package com.DOCKin.global.redis;

import org.redisson.api.RScript;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;

import java.time.Duration;
import java.util.List;

/**
 * 만료가 있는 카운터. {@code INCR}과 만료 설정을 Lua 스크립트 하나로 묶는다(#245).
 *
 * <p>둘을 따로 보내면 그 사이에 앱이 죽거나 연결이 끊길 때 만료 없는 키가 남는다. 만료가 이미 있으면
 * 건드리지 않으므로 창은 밀리지 않고, 만료 없이 남아 있던 키에는 여기서 다시 걸린다.
 */
public final class ExpiringCounter {

    private static final String INCREMENT = """
            local value = redis.call('INCR', KEYS[1])
            if redis.call('PTTL', KEYS[1]) == -1 then
                redis.call('PEXPIRE', KEYS[1], ARGV[1])
            end
            return value
            """;

    private ExpiringCounter() {
    }

    public static long increment(RedissonClient redisson, String key, Duration ttl) {
        return redisson.getScript(StringCodec.INSTANCE).eval(
                RScript.Mode.READ_WRITE, INCREMENT, RScript.ReturnType.INTEGER,
                List.of(key), String.valueOf(ttl.toMillis()));
    }
}
