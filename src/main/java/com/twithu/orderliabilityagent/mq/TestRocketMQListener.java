package com.twithu.orderliabilityagent.mq;

import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.spring.annotation.RocketMQMessageListener;
import org.apache.rocketmq.spring.core.RocketMQListener;
import org.springframework.stereotype.Service;

@Slf4j
@Service
@RocketMQMessageListener(
        topic = "test-topic",
        // selectorExpression = "create",        // 只消费 tag = create 的消息
        consumerGroup = "order-consumer-group"
)
public class TestRocketMQListener implements RocketMQListener<String> {

    @Override
    public void onMessage(String message) {
        log.info("Received message: {}", message);
    }

}
