package com.twithu.orderliabilityagent.core;

import com.twithu.orderliabilityagent.MyTest;
import jakarta.annotation.Resource;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.junit.jupiter.api.Test;

@MyTest
public class MQTest {

    @Resource
    RocketMQTemplate rocketMQTemplate;

    @Test
    public void test() throws InterruptedException {
        rocketMQTemplate.convertAndSend("test-topic", "test123");
        Thread.sleep(60_000);
    }
}
