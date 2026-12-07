package gcy.system.utils;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import java.util.Collections;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 基于 {@link StringRedisTemplate} 的轻量级防重互斥锁（SET NX EX + Lua 安全释放）。
 * <p>
 * 用于替代重型 Redisson 依赖，承担下单防双击、领券用户级防重等短临界区互斥场景：
 * 加锁写入唯一 token，解锁时通过 Lua 脚本比对 token 后再删除，防止锁超时后误删其它线程的锁。
 * </p>
 *
 * @author 郭名城
 * @date 2026-12-07
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SimpleRedisLock {

    private static final DefaultRedisScript<Long> UNLOCK_SCRIPT;

    static {
        UNLOCK_SCRIPT = new DefaultRedisScript<>();
        UNLOCK_SCRIPT.setResultType(Long.class);
        UNLOCK_SCRIPT.setScriptText(
                "if redis.call('GET', KEYS[1]) == ARGV[1] then " +
                        "return redis.call('DEL', KEYS[1]) " +
                        "else return 0 end");
    }

    private final StringRedisTemplate stringRedisTemplate;

    /**
     * 非阻塞尝试加锁一次。
     *
     * @param key          锁键
     * @param leaseSeconds 锁自动过期时间（秒）
     * @return 加锁成功返回唯一 token，失败返回 {@code null}
     */
    public String tryLock(String key, long leaseSeconds) {
        String token = UUID.randomUUID().toString();
        Boolean acquired = stringRedisTemplate.opsForValue()
                .setIfAbsent(key, token, leaseSeconds, TimeUnit.SECONDS);
        return Boolean.TRUE.equals(acquired) ? token : null;
    }

    /**
     * 在指定等待时间内轮询尝试加锁（每隔 50ms 重试一次）。
     *
     * @param key          锁键
     * @param waitMillis   最大等待时间（毫秒）
     * @param leaseSeconds 锁自动过期时间（秒）
     * @return 加锁成功返回唯一 token，超时失败返回 {@code null}
     */
    public String tryLock(String key, long waitMillis, long leaseSeconds) throws InterruptedException {
        long deadline = System.currentTimeMillis() + Math.max(0L, waitMillis);
        while (true) {
            String token = tryLock(key, leaseSeconds);
            if (token != null) {
                return token;
            }
            if (System.currentTimeMillis() >= deadline) {
                return null;
            }
            TimeUnit.MILLISECONDS.sleep(50L);
        }
    }

    /**
     * 安全释放锁：仅当 Redis 中的值与持有 token 一致时才删除。
     */
    public void unlock(String key, String token) {
        if (key == null || token == null) {
            return;
        }
        try {
            stringRedisTemplate.execute(UNLOCK_SCRIPT, Collections.singletonList(key), token);
        } catch (Exception e) {
            log.warn("释放防重锁异常: key={}", key, e);
        }
    }
}
