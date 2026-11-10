package com.twithu.orderliabilityagent.config;

import lombok.extern.slf4j.Slf4j;
import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.config.Config;
import org.redisson.config.SingleServerConfig;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;

/**
 * Redisson 客户端配置。
 * 项目引的是 redisson 原生依赖（不是 redisson-spring-boot-starter），没有自动装配，
 * 所以手动把 spring.data.redis 的连接信息翻译成 Config；连接复用 application.yml 已有配置，不另起一套开关。
 * 当前只用于判责流程的 chatId 级分布式锁，没有引入 RedisTemplate，避免和 HttpSession 的登录态存储混淆。
 */
@Slf4j
@Configuration(proxyBeanMethods = false)
public class RedissonConfig {

    @Value("${spring.data.redis.host:127.0.0.1}")
    private String host;

    @Value("${spring.data.redis.port:6379}")
    private int port;

    /** 本地默认无密码，配了才写入，避免空串被当成鉴权口令 */
    @Value("${spring.data.redis.password:}")
    private String password;

    @Value("${spring.data.redis.database:0}")
    private int database;

    /** 单次命令响应超时（毫秒）；锁的续期不看这个值，由看门狗负责 */
    @Value("${spring.data.redis.timeout:3000}")
    private int timeout;

    /**
     * 锁看门狗超时（毫秒）。持锁期间每 timeout/3 自动续期一次，
     * 判责流程里多次 LLM 调用耗时不可控，因此不靠固定租约，靠续期兜住。
     */
    @Value("${spring.data.redis.lock-watchdog-timeout:30000}")
    private long lockWatchdogTimeout;

    /**
     * 单节点模式足够：判责锁只在同一 Redis 上竞争，不需要主从/集群路由。
     * 连接池给小值即可，锁请求量与在线对话数同量级。
     */
    @Bean(destroyMethod = "shutdown")
    public RedissonClient redissonClient() {
        Config config = new Config();
        config.setLockWatchdogTimeout(lockWatchdogTimeout);
        SingleServerConfig serverConfig = config.useSingleServer()
                .setAddress("redis://" + host + ":" + port)
                .setDatabase(database)
                .setTimeout(timeout)
                .setConnectionMinimumIdleSize(2)
                .setConnectionPoolSize(8);
        if (StringUtils.hasText(password)) {
            serverConfig.setPassword(password);
        }
        log.info("初始化 RedissonClient：{} database={} watchdog={}ms",
                serverConfig.getAddress(), database, lockWatchdogTimeout);
        return Redisson.create(config);
    }
}
