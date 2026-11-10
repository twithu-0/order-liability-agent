package com.twithu.orderliabilityagent.constants;

/**
 * RocketMQ 常量（阶段 B）。
 * 统一 topic 按领域划分、tag 按事件划分（B7），为阶段 C 通用 Agent 留口子。
 */
public class MqConstant {

    /** 判责领域统一 topic：一个 topic 多个事件，tag 区分 */
    public static final String TOPIC = "agent-liability";

    /** 轨迹事件 tag：判责收尾事务消息（B2），后续承载轨迹异步落库（B3） */
    public static final String TAG_TRACE = "TRACE";

    /** 事务消息目的地：topic:tag */
    public static final String TRACE_DESTINATION = TOPIC + ":" + TAG_TRACE;

    /** 轨迹消费者组 */
    public static final String TRACE_CONSUMER_GROUP = "liability-trace-consumer";

    /** 轨迹死信 topic（B4）：连续失败超限后 Broker 自动创建；默认只写不可读，需 mqadmin 授权 perm=6 才能消费 */
    public static final String TRACE_DLQ_TOPIC = "%DLQ%" + TRACE_CONSUMER_GROUP;

    /** 死信消费者组（B4）：与轨迹消费者组隔离，死信处理失败不会回流原队列 */
    public static final String TRACE_DLQ_CONSUMER_GROUP = "liability-trace-dlq-consumer";

    /** 消费幂等业务键后缀（B4）：sessionId + 后缀，一轮会话一条收尾消息，不用 msgId（重发会变） */
    public static final String BIZ_KEY_TRACE_SUFFIX = "_TRACE";

    /** 消息头：sessionId，事务回查时优先从头部取，避免反序列化整个载荷 */
    public static final String HEADER_SESSION_ID = "sessionId";
}