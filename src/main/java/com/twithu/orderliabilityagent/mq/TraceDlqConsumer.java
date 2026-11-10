package com.twithu.orderliabilityagent.mq;

import com.twithu.orderliabilityagent.constants.MqConstant;
import com.twithu.orderliabilityagent.entity.Session;
import com.twithu.orderliabilityagent.mapper.SessionMapper;
import com.twithu.orderliabilityagent.model.dto.TraceMessage;
import com.twithu.orderliabilityagent.model.enums.SessionStatus;
import com.twithu.orderliabilityagent.service.SessionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.springframework.stereotype.Component;

/**
 * 轨迹死信消费者（B4）：轨迹落库连续失败超过重试上限后，消息进 %DLQ%liability-trace-consumer，
 * 这里兜底告警 + 留痕，不再反复投递。
 * 按会话状态分流：消息能进死信说明收尾事务早已 COMMIT，会话几乎必然已 COMPLETED，
 * 判决已交付用户，不能因审计轨迹失败推翻结论（A5 也禁止 COMPLETED→FAILED），只写 remark 待人工补偿；
 * 仅未到终态的会话才 markFailed。
 * 注意：死信 topic 默认只写不可读（perm=2），需 mqadmin updateTopic 授权 perm=6 后本消费者才能拉到消息。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@RocketMQMessageListener(
        topic = MqConstant.TRACE_DLQ_TOPIC,
        consumerGroup = MqConstant.TRACE_DLQ_CONSUMER_GROUP,
        maxReconsumeTimes = 3) // 死信处理自身也限重试，防无限循环；再失败进自己的死信队列等人工
public class TraceDlqConsumer implements RocketMQListener<TraceMessage> {

    private final SessionService sessionService;
    private final SessionMapper sessionMapper;

    @Override
    public void onMessage(TraceMessage message) {
        log.error("【死信告警】轨迹落库连续失败，需人工补偿：sessionId={}, chatId={}, success={}, totalTokens={}, traces={}",
                message.getSessionId(), message.getChatId(), message.isSuccess(), message.getTotalTokens(),
                message.getTraces() == null ? 0 : message.getTraces().size());
        Session session = sessionMapper.selectById(message.getSessionId());
        if (session == null) {
            log.error("【死信告警】会话不存在，无法留痕：sessionId={}", message.getSessionId());
            return;
        }
        SessionStatus status = SessionStatus.of(session.getStatus());
        if (status == SessionStatus.COMPLETED) {
            // 判决已生效：保留结论，remark 留痕待人工补 trace
            sessionService.saveRemark(session.getId(), "轨迹落库失败进死信，待人工补偿");
        } else if (status != SessionStatus.FAILED) {
            // 未到终态（罕见）：标失败；已 FAILED 则幂等跳过
            sessionService.markFailed(session.getId(), "轨迹落库失败进死信");
        }
    }
}