package com.twithu.orderliabilityagent.mq;

import cn.hutool.json.JSONUtil;
import com.twithu.orderliabilityagent.constants.MqConstant;
import com.twithu.orderliabilityagent.entity.Session;
import com.twithu.orderliabilityagent.mapper.SessionMapper;
import com.twithu.orderliabilityagent.model.dto.TraceMessage;
import com.twithu.orderliabilityagent.model.enums.SessionStatus;
import com.twithu.orderliabilityagent.service.SessionFacade;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.messaging.Message;
import org.springframework.messaging.support.MessageBuilder;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.apache.rocketmq.spring.core.RocketMQLocalTransactionState.COMMIT;
import static org.apache.rocketmq.spring.core.RocketMQLocalTransactionState.ROLLBACK;
import static org.apache.rocketmq.spring.core.RocketMQLocalTransactionState.UNKNOWN;

/**
 * 事务消息监听器纯单元测试（B2）：本地事务分发 / 异常回滚 / 载荷解析 / 回查状态机。
 * 不启动 Spring 上下文，不依赖 MQ 与数据库。
 */
class TraceTransactionListenerTest {

    private SessionFacade sessionFacade;
    private SessionMapper sessionMapper;
    private TraceTransactionListener listener;

    @BeforeEach
    void setUp() {
        sessionFacade = mock(SessionFacade.class);
        sessionMapper = mock(SessionMapper.class);
        listener = new TraceTransactionListener(sessionFacade, sessionMapper);
    }

    private TraceMessage finishMessage(boolean success) {
        return TraceMessage.builder()
                .sessionId(1L)
                .chatId("chat0001")
                .success(success)
                .result("我认为是渠道主责。")
                .errorMessage(success ? null : "模拟异常")
                .totalTokens(10L)
                .latencyMs(100)
                .memoryInput("订单MT12345678床型不一致")
                .judged(success)
                .build();
    }

    private Message<byte[]> message(TraceMessage payload, boolean withHeader) {
        MessageBuilder<byte[]> builder = MessageBuilder.withPayload(
                JSONUtil.toJsonStr(payload).getBytes(StandardCharsets.UTF_8));
        if (withHeader) {
            builder.setHeader(MqConstant.HEADER_SESSION_ID, String.valueOf(payload.getSessionId()));
        }
        return builder.build();
    }

    // ==================== executeLocalTransaction ====================

    @Test
    void successMessageDispatchesFinishJudgmentAndCommits() {
        TraceMessage finish = finishMessage(true);
        assertEquals(COMMIT, listener.executeLocalTransaction(message(finish, true), finish));
        verify(sessionFacade).finishTurn(finish);
    }

    @Test
    void failureMessageDispatchesFailJudgmentAndCommits() {
        TraceMessage finish = finishMessage(false);
        assertEquals(COMMIT, listener.executeLocalTransaction(message(finish, true), finish));
        verify(sessionFacade).finishTurn(finish);
    }

    @Test
    void facadeExceptionRollsBackMessage() {
        TraceMessage finish = finishMessage(true);
        doThrow(new RuntimeException("归档记忆失败")).when(sessionFacade)
                .finishTurn(finish);
        assertEquals(ROLLBACK, listener.executeLocalTransaction(message(finish, true), finish));
    }

    @Test
    void jsonPayloadParsedWhenArgMissing() {
        TraceMessage finish = finishMessage(true);
        finish.setTaskSummary("{\"status\":\"REVIEW_REQUIRED\"}");
        finish.setReason("待复核依据");
        finish.setConfidenceScore(new BigDecimal("0.45"));
        assertEquals(COMMIT, listener.executeLocalTransaction(message(finish, true), null));
        verify(sessionFacade).finishTurn(finish);
    }

    @Test
    void unparsablePayloadRollsBackWithoutTouchingFacade() {
        Message<byte[]> broken = MessageBuilder.withPayload("不是JSON".getBytes(StandardCharsets.UTF_8)).build();
        assertEquals(ROLLBACK, listener.executeLocalTransaction(broken, null));
        verifyNoInteractions(sessionFacade);
    }

    // ==================== checkLocalTransaction ====================

    private void mockSessionStatus(String status) {
        when(sessionMapper.selectById(1L)).thenReturn(
                Session.builder().id(1L).status(status).build());
    }

    @Test
    void checkCommitsWhenSessionCompleted() {
        mockSessionStatus(SessionStatus.COMPLETED.getCode());
        assertEquals(COMMIT, listener.checkLocalTransaction(message(finishMessage(true), true)));
    }

    @Test
    void checkCommitsWhenSessionFailed() {
        mockSessionStatus(SessionStatus.FAILED.getCode());
        assertEquals(COMMIT, listener.checkLocalTransaction(message(finishMessage(false), true)));
    }

    @Test
    void checkUnknownWhenSessionStillRunning() {
        mockSessionStatus(SessionStatus.RUNNING.getCode());
        assertEquals(UNKNOWN, listener.checkLocalTransaction(message(finishMessage(true), true)));
    }

    @Test
    void checkRollsBackWhenSessionMissing() {
        when(sessionMapper.selectById(1L)).thenReturn(null);
        assertEquals(ROLLBACK, listener.checkLocalTransaction(message(finishMessage(true), true)));
    }

    @Test
    void checkFallsBackToPayloadWhenHeaderMissing() {
        mockSessionStatus(SessionStatus.COMPLETED.getCode());
        assertEquals(COMMIT, listener.checkLocalTransaction(message(finishMessage(true), false)));
    }

    @Test
    void checkRollsBackWhenSessionIdAbsentEverywhere() {
        Message<byte[]> broken = MessageBuilder.withPayload("{}".getBytes(StandardCharsets.UTF_8)).build();
        assertEquals(ROLLBACK, listener.checkLocalTransaction(broken));
        verifyNoInteractions(sessionMapper);
    }
}
