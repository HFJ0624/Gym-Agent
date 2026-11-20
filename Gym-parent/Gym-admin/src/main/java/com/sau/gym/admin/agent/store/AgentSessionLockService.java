package com.sau.gym.admin.agent.store;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Component;

import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.Collections;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 作者:hfj
 * 功能:会话级并发控制
 * 说明:
 * 1. 同一会话同一时刻只允许一个请求处理，后来者明确被拒绝，避免消息与草稿互相覆盖。
 * 2. 使用唯一持有令牌，释放和续租都比较令牌，不会删除或续期他人的锁。
 * 3. 长请求按 TTL/3 续租；续租失败即标记锁丢失，运行时停止后续步骤。
 * 注意:
 * 锁只解决并发覆盖问题，不代表业务写入天然幂等。
 */
@Component
public class AgentSessionLockService {

    private static final Logger log = LoggerFactory.getLogger(AgentSessionLockService.class);

    // 锁 key 前缀，完整 key 形如：agent:session:lock:user:{userId|guest}:session:{sessionId}
    // 按「用户 + 会话」两个维度隔离：不同用户、同一用户的不同会话互不抢锁
    private static final String KEY_PREFIX = "agent:session:lock:user:";

    /**
     * 释放锁的 Lua 脚本。
     * 为什么用 Lua：把「读锁的值 → 比较是不是自己的令牌 → 删除」合成一次原子操作，
     * 避免「Java 里 GET 完还没来得及 DEL，锁刚好过期被别人抢走」的窗口。
     * KEYS[1] = 锁的 key；ARGV[1] = 当前持有者的令牌。
     */
    private static final DefaultRedisScript<Long> RELEASE_SCRIPT = new DefaultRedisScript<>(
            // 锁的值 == 自己的令牌 → 确实是自己的锁，才允许删除
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('del', KEYS[1]) else return 0 end",
            Long.class
    );

    /**
     * 续租脚本的原理和释放一样：值相等才续期。
     * 长请求（模型响应可能几十秒）不能只靠初始 TTL，必须边跑边续。
     * KEYS[1] = 锁的 key；ARGV[1] = 令牌；ARGV[2] = 续期毫秒数。
     */
    private static final DefaultRedisScript<Long> RENEW_SCRIPT = new DefaultRedisScript<>(
            // 锁的值 == 自己的令牌 → 还是自己持有，把过期时间往后推
            "if redis.call('get', KEYS[1]) == ARGV[1] then return redis.call('pexpire', KEYS[1], ARGV[2]) else return 0 end",
            Long.class
    );

    // 操作锁用的 Redis 模板：所有锁读写都是字符串，直接用 StringRedisTemplate
    private final StringRedisTemplate stringRedisTemplate;

    /**
     * 续租调度器，单线程守护线程即可，不引入并发平台。
     * 守护线程（setDaemon）：JVM 退出时不阻塞，避免应用关不掉。
     */
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
        Thread thread = new Thread(runnable, "agent-session-lock-renewer");
        thread.setDaemon(true);
        return thread;
    });

    public AgentSessionLockService(StringRedisTemplate stringRedisTemplate) {
        this.stringRedisTemplate = stringRedisTemplate;
    }

    /**
     * 应用销毁时关闭续租调度器，避免线程泄漏。
     */
    @PreDestroy
    public void shutdown() {
        scheduler.shutdownNow();
    }

    /**
     * 尝试获取会话锁。
     *
     * @param userId       用户ID，未登录使用 guest
     * @param sessionId    会话ID
     * @param ttl          锁有效期
     * @return 锁句柄；已被占用时返回 null
     */
    public LockHandle tryLock(Long userId, String sessionId, Duration ttl) {
        // ========= 步骤1：拼锁的 key =========
        // 未登录用 guest 兜底，保证 key 永远能拼出来；
        // 用户 + 会话双维度，同一用户开两个会话也不会互相抢锁。
        String userKey = userId == null ? "guest" : String.valueOf(userId);
        String key = KEY_PREFIX + userKey + ":session:" + sessionId;

        // ========= 步骤2：生成本次持有的唯一令牌 =========
        // 令牌是「这把锁是谁的」唯一凭证：
        // 释放/续租/受保护写入都要带上它做比较，防止误删或误续别人的锁。
        String token = UUID.randomUUID().toString();

        // ========= 步骤3：原子占锁 =========
        // setIfAbsent = Redis 的 SET key value NX PX ttl：
        // key 不存在才写入（占锁成功），已存在（别人正持有）什么都不做。
        // 「判断 + 写入」在 Redis 内一次完成，天然原子，不存在竞态窗口。
        Boolean acquired = stringRedisTemplate.opsForValue().setIfAbsent(key, token, ttl);

        // ========= 分支1：占锁失败 =========
        // key 已存在 → 同一会话已有请求在处理，返回 null，
        // 由调用方（Harness）转成 SESSION_BUSY 的失败回复。
        if (!Boolean.TRUE.equals(acquired)) {
            return null;
        }

        // ========= 分支2：占锁成功 =========
        // 返回锁句柄：后续的续租、校验、释放、受保护写入全靠这个句柄里的 key/token。
        return new LockHandle(key, token, ttl);
    }

    /**
     * 锁句柄。
     * 生命周期判定：
     * 1. alive 表示明确失效（释放、续租被拒绝）。
     * 2. leaseDeadlineNanos 记录最近一次确认持有的租约到期时间（单调时钟）。
     *    续租短暂异常时容忍，但租约到期后 isLeaseValid() 自然变为 false，
     *    不会异常多久都保持有效。
     */
    public final class LockHandle {

        // 这把锁在 Redis 里的完整 key
        private final String key;

        // 本次持有的唯一令牌：续租/释放/受保护写入都靠它证明「锁是我的」
        private final String token;

        // 锁有效期（毫秒）：续租时按这个值往后推
        private final long ttlMillis;

        // 是否仍然持有：明确失效（释放、续租被拒）时置为 false
        // 用 AtomicBoolean：续租线程和业务线程会并发读写
        private final AtomicBoolean alive = new AtomicBoolean(true);

        // 是否已经释放：防止 release 被调两次（重复删锁、重复关续租任务）
        private final AtomicBoolean released = new AtomicBoolean(false);

        // 最近一次确认持有的租约到期时间（System.nanoTime() 单调时钟纳秒值）。
        // 用单调时钟不用 System.currentTimeMillis()：后者会被校时/对时回拨，租约可能凭空变长。
        private volatile long leaseDeadlineNanos;

        // 后台续租任务的句柄：release 时用来取消
        private ScheduledFuture<?> renewTask;

        private LockHandle(String key, String token, Duration ttl) {
            this.key = key;
            this.token = token;
            this.ttlMillis = ttl.toMillis();
            //注意单位：System.nanoTime() 是纳秒，必须用 toNanos() 换算，
            //否则毫秒数值被当作纳秒，租约形同即期失效。
            this.leaseDeadlineNanos = System.nanoTime() + ttl.toNanos();
            startRenew();
        }

        /**
         * 锁是否仍然有效（未明确释放/未被判失效）。
         */
        public boolean isAlive() {
            return alive.get();
        }

        /**
         * 租约是否仍有效：未明确失效且仍在最近确认的租约期内。
         * 运行时与提交阶段应使用本方法作为真实依据。
         */
        public boolean isLeaseValid() {
            // 两个条件缺一不可：
            // alive=false → 已明确失效（释放/续租被拒），立即无效；
            // 当前时间超过租约期 → 续租异常持续太久，租约自然过期，不能一直装作有效。
            return alive.get() && System.nanoTime() < leaseDeadlineNanos;
        }

        /**
         * 生成受保护写入凭证。
         * 令牌只在服务端执行上下文中流转，用于 Redis 原子脚本校验。
         */
        public SessionWriteTicket toTicket() {
            return SessionWriteTicket.of(key, token);
        }

        /**
         * 执行一次续租（调度器与测试共用）。
         *
         * @return true=续租成功（延长租约）；false=锁已不属于自己（明确失效）
         */
        boolean renewOnce() {
            // 调 RENEW_SCRIPT：锁还在且值 == 自己的令牌 → pexpire 续期，返回 1；
            // 锁不存在或被别人接管 → 返回 0。
            Long result = stringRedisTemplate.execute(
                    RENEW_SCRIPT,
                    Collections.singletonList(key),
                    token,
                    String.valueOf(ttlMillis)
            );

            // ========= 分支1：续租成功 =========
            // Redis 侧确认「锁还是我的」，把本地租约截止时间同步往后推，
            // 这样运行中的 isLeaseValid() 检查才能持续通过。
            if (result != null && result == 1L) {
                leaseDeadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ttlMillis);
                return true;
            }

            // ========= 分支2：续租被拒 =========
            // 说明锁已不属于自己（被新请求接管或已过期），必须明确失效：
            // 之后运行时停止派发工具、提交阶段跳过会话保存，避免覆盖新请求的状态。
            alive.set(false);
            log.warn("[AgentLock] 会话锁已丢失, key={}", key);
            return false;
        }

        /**
         * 启动续租。
         */
        private void startRenew() {
            // 续租周期取 TTL/3（至少 1 秒）：
            // 一次续租失败还有两次机会补上，不会因为单次抖动就丢锁。
            long period = Math.max(ttlMillis / 3, 1000L);

            renewTask = scheduler.scheduleAtFixedRate(() -> {
                // 已释放的锁不再续租：release 之后锁可能已被别人抢走
                if (released.get()) {
                    return;
                }

                try {
                    renewOnce();
                } catch (Exception e) {
                    //Redis 短暂异常不立即判定失效，等待下一次续租；
                    //若异常持续跨过租约有效期，isLeaseValid() 会自然变为 false。
                    log.warn("[AgentLock] 续租异常, key={}, reason={}", key, e.getMessage());
                }
            }, period, period, TimeUnit.MILLISECONDS);
        }

        /**
         * 释放锁。
         * 必须在 finally 中调用。
         */
        public void release() {
            // ========= 步骤1：防重复释放 =========
            // CAS 从 false 改成 true：只有第一次调用会往下走，
            // 二次调用直接返回，避免重复删锁/重复取消任务。
            if (!released.compareAndSet(false, true)) {
                return;
            }

            // ========= 步骤2：停掉后台续租任务 =========
            // 不停的话续租会把刚释放的锁又续回去（如果 key 还没被新请求占走）。
            if (renewTask != null) {
                renewTask.cancel(true);
            }

            // ========= 步骤3：删 Redis 锁（比较令牌后才删） =========
            // 删失败只记日志：锁最多等 TTL 自然过期，
            // 本请求的流程已经结束，不需要为此重试。
            try {
                stringRedisTemplate.execute(RELEASE_SCRIPT, Collections.singletonList(key), token);
            } catch (Exception e) {
                log.warn("[AgentLock] 释放会话锁失败, key={}, reason={}", key, e.getMessage());
            } finally {
                // ========= 步骤4：本地标记失效 =========
                // 无论 Redis 删除成功与否，本句柄都不再可用：
                // 之后的 isLeaseValid()/isAlive() 一律返回 false。
                alive.set(false);
            }
        }
    }
}
