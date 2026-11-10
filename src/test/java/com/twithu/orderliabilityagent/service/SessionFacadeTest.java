package com.twithu.orderliabilityagent.service;

import com.twithu.orderliabilityagent.core.judge.LiabilityAgent;
import com.twithu.orderliabilityagent.entity.MqConsumeRecord;
import com.twithu.orderliabilityagent.entity.RunTrace;
import com.twithu.orderliabilityagent.mapper.MqConsumeRecordMapper;
import com.twithu.orderliabilityagent.mapper.RunTraceMapper;
import com.twithu.orderliabilityagent.model.dto.TraceMessage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.dao.DuplicateKeyException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * SessionFacade 轨迹消费落库纯单元测试（B3/B4）：插 trace + 原子累加 / 幂等防重 / 降级收尾分发。
 * 不启动 Spring 上下文，事务原子性由集成测试验证。
 */
class SessionFacadeTest {

    private SessionService sessionService;
    private LiabilityAgent agent;
    private RunTraceMapper runTraceMapper;
    private MqConsumeRecordMapper mqConsumeRecordMapper;
    private SessionFacade facade;

    @BeforeEach
    void setUp() {
        sessionService = mock(SessionService.class);
        agent = mock(LiabilityAgent.class);
        runTraceMapper = mock(RunTraceMapper.class);
        mqConsumeRecordMapper = mock(MqConsumeRecordMapper.class);
        facade = new SessionFacade(sessionService, agent, runTraceMapper, mqConsumeRecordMapper);
    }

    private RunTrace trace(String step, long tokens) {
        RunTrace trace = RunTrace.builder().step(step).totalTokens(tokens).build();
        trace.setNeedTokenRecord(tokens > 0 ? 1 : 0);
        return trace;
    }

    private TraceMessage message(boolean success, List<RunTrace> traces, Long totalTokens) {
        return TraceMessage.builder()
                .sessionId(1L)
                .chatId("chat0001")
                .success(success)
                .result("我认为是渠道主责。")
                .errorMessage(success ? null : "模拟异常")
                .totalTokens(totalTokens)
                .latencyMs(100)
                .memoryInput("订单MT12345678床型不一致")
                .judged(success)
                .traces(traces)
                .build();
    }

    @Test
    void persistTracesInsertsAllAndAppendsSum() {
        // 载荷内嵌 sessionId 故意写错，落库必须以消息 sessionId 为准，防串会话
        RunTrace t1 = trace("P2_EXTRACT", 6L);
        t1.setSessionId(999L);
        RunTrace t2 = trace("P4_EVIDENCE", 0L);
        facade.persistTraces(message(true, List.of(t1, t2), 6L));

        ArgumentCaptor<RunTrace> captor = ArgumentCaptor.forClass(RunTrace.class);
        verify(runTraceMapper, times(2)).insert(captor.capture());
        assertEquals(1L, captor.getAllValues().get(0).getSessionId());
        assertEquals(1L, captor.getAllValues().get(1).getSessionId());
        verify(sessionService).appendTokens(1L, 6L);
    }

    @Test
    void consumeRecordUsesBusinessKeyNotMsgId() {
        facade.persistTraces(message(true, List.of(trace("P2_EXTRACT", 6L)), 6L));
        ArgumentCaptor<MqConsumeRecord> captor = ArgumentCaptor.forClass(MqConsumeRecord.class);
        verify(mqConsumeRecordMapper).insert(captor.capture());
        // 业务键 = sessionId + 后缀，重发不变；msgId 重发会变，不能做幂等键
        assertEquals("1_TRACE", captor.getValue().getBizKey());
        assertEquals("liability-trace-consumer", captor.getValue().getConsumerGroup());
    }

    @Test
    void duplicateConsumeRecordSkipsBusinessIdempotently() {
        doThrow(new DuplicateKeyException("Duplicate entry '1_TRACE'")).when(mqConsumeRecordMapper)
                .insert(any(MqConsumeRecord.class));
        facade.persistTraces(message(true, List.of(trace("P2_EXTRACT", 6L)), 6L));
        // 唯一键冲突=处理过：trace 不重插、token 不重加
        verify(runTraceMapper, never()).insert(any(RunTrace.class));
        verify(sessionService, never()).appendTokens(anyLong(), anyLong());
    }

    @Test
    void persistTracesHandlesNullTracesAndNullTokens() {
        facade.persistTraces(message(true, null, null));
        verify(runTraceMapper, never()).insert(any(RunTrace.class));
        verify(sessionService).appendTokens(1L, 0L);
    }

    @Test
    void degradedSuccessFinishesWithBaselineZeroThenAppends() {
        TraceMessage finish = message(true, List.of(trace("P2_EXTRACT", 6L)), 6L);
        when(sessionService.finishTurn(finish)).thenReturn(true);
        facade.finishWithTracesLocally(finish);
        verify(sessionService).finishTurn(finish);
        verify(agent).rememberTurn("chat0001", "订单MT12345678床型不一致", "我认为是渠道主责。", true);
        verify(runTraceMapper).insert(any(RunTrace.class));
        verify(sessionService).appendTokens(1L, 6L);
    }

    @Test
    void degradedFailureMarksFailedAndStillPersistsTraces() {
        TraceMessage finish = message(false, List.of(trace("P2_EXTRACT", 6L)), 6L);
        when(sessionService.finishTurn(finish)).thenReturn(true);
        facade.finishWithTracesLocally(finish);
        verify(sessionService).finishTurn(finish);
        verify(agent).rememberTurn(anyString(), anyString(), anyString(), eq(false));
        verify(runTraceMapper).insert(any(RunTrace.class));
        verify(sessionService).appendTokens(1L, 6L);
    }

    @Test
    void duplicateFinishNeverWritesMemoryOrRootTwice() {
        TraceMessage finish = message(true, List.of(), 0L);
        finish.setJudged(false);
        finish.setTaskSummary("review");
        when(sessionService.finishTurn(finish)).thenReturn(true, false);

        facade.finishTurn(finish);
        facade.finishTurn(finish);

        verify(agent).rememberTurn(finish.getChatId(), finish.getMemoryInput(), finish.getResult(), false);
        var root = ArgumentCaptor.forClass(RunTrace.class);
        verify(runTraceMapper).insert(root.capture());
        assertEquals("JUDGMENT_RUN", root.getValue().getStep());
        assertEquals("review", root.getValue().getDetail());
        assertEquals(0, root.getValue().getNeedTokenRecord());
    }
}
