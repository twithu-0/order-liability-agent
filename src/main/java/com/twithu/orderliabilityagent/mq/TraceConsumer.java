package com.twithu.orderliabilityagent.mq;

import com.twithu.orderliabilityagent.constants.MqConstant;
import com.twithu.orderliabilityagent.model.dto.TraceMessage;
import com.twithu.orderliabilityagent.service.SessionFacade;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.springframework.stereotype.Component;

/**
 * 轨迹消费者（B3/B4）：事务消息 COMMIT 后收到本轮全部轨迹，落 t_run_trace + 原子累加 token（同一事务）。
 * 审计数据晚几秒落库可接受，主流程不再被同步插 trace 拖慢；半消息未 COMMIT 前永不投递，回滚的消息收不到。
 * 幂等（B4）：门面先插消费记录，重复投递幂等跳过；落库失败抛异常交给 RocketMQ 重试，
 * 连续失败超过 maxReconsumeTimes 后进死信 topic，由 TraceDlqConsumer 告警兜底。
 */
@Slf4j
@Component
@RequiredArgsConstructor
@RocketMQMessageListener(
        topic = MqConstant.TOPIC,
        selectorExpression = MqConstant.TAG_TRACE,
        consumerGroup = MqConstant.TRACE_CONSUMER_GROUP,
        maxReconsumeTimes = 3) // 默认 16 次太多，本地开发等不起；超限进 %DLQ%liability-trace-consumer
public class TraceConsumer implements RocketMQListener<TraceMessage> {

    private final SessionFacade sessionFacade;

    @Override
    public void onMessage(TraceMessage message) {
        log.info("收到判责收尾事务消息：sessionId={}, chatId={}, success={}, judged={}, totalTokens={}, traces={}",
                message.getSessionId(), message.getChatId(), message.isSuccess(),
                message.isJudged(), message.getTotalTokens(),
                message.getTraces() == null ? 0 : message.getTraces().size());
        // 插 trace + 累加 token 同一事务；失败抛异常触发重试，不会只做一半
        sessionFacade.persistTraces(message);
    }
}