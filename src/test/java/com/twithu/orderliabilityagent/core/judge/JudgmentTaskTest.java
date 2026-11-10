package com.twithu.orderliabilityagent.core.judge;

import com.twithu.orderliabilityagent.common.exception.BusinessException;
import com.twithu.orderliabilityagent.entity.RunTrace;
import com.twithu.orderliabilityagent.entity.Session;
import com.twithu.orderliabilityagent.entity.User;
import com.twithu.orderliabilityagent.mapper.ChatMemoryMapper;
import com.twithu.orderliabilityagent.mapper.SessionMapper;
import com.twithu.orderliabilityagent.model.dto.ChatSendRequest;
import com.twithu.orderliabilityagent.model.dto.TraceMessage;
import com.twithu.orderliabilityagent.model.dto.judge.JudgmentInput;
import com.twithu.orderliabilityagent.model.dto.judge.JudgmentOutput;
import com.twithu.orderliabilityagent.service.SessionFacade;
import com.twithu.orderliabilityagent.service.SessionService;
import com.twithu.orderliabilityagent.service.UserService;
import com.twithu.orderliabilityagent.service.impl.ChatServiceImpl;
import com.twithu.orderliabilityagent.service.impl.SessionServiceImpl;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class JudgmentTaskTest {
    private final SessionMapper mapper = mock(SessionMapper.class);
    private final UserService users = mock(UserService.class);
    private final SessionFacade facade = mock(SessionFacade.class);
    private final LiabilityAgent agent = mock(LiabilityAgent.class);
    private final Session turn = Session.builder().id(7L).chatId("chat").userId(1L).build();

    @Test
    void activeTurnBlocksAnotherRequestBeforeInsert() {
        when(mapper.countBlockingTurns("chat", 1L)).thenReturn(1);
        var service = new SessionServiceImpl(mapper);
        assertThrows(BusinessException.class, () -> service.startTurn(1L, "chat", "投诉"));
        verify(mapper, never()).insert(any(Session.class));
    }

    @Test
    void unlocksBeforeInferenceAndFallsBackToLocalCommit() throws InterruptedException {
        RedissonClient redis = mock(RedissonClient.class);
        RLock lock = mock(RLock.class);
        when(redis.getLock(anyString())).thenReturn(lock);
        when(lock.tryLock(0L, TimeUnit.MILLISECONDS)).thenReturn(true);
        when(lock.isHeldByCurrentThread()).thenReturn(true);
        when(users.getLoginUser()).thenReturn(User.builder().id(1L).build());
        SessionService sessions = mock(SessionService.class);
        when(sessions.startTurn(1L, "chat", "投诉")).thenReturn(turn);
        JudgmentWorkflow workflow = mock(JudgmentWorkflow.class);
        var input = new JudgmentInput("投诉", "chat");
        when(workflow.execute(input)).thenReturn(new JudgmentRun("投诉")
                .stop(JudgmentOutput.Status.NEED_INPUT, "请补充订单号"));
        var mq = mock(RocketMQTemplate.class);
        when(mq.sendMessageInTransaction(anyString(), any(), any())).thenThrow(new IllegalStateException());
        var orchestrator = new LiabilityOrchestrator(redis, sessions, facade, workflow, users, mq);
        assertEquals("请补充订单号", orchestrator.execute("投诉", "chat").getData());

        var order = inOrder(sessions, lock, workflow, facade);
        order.verify(sessions).startTurn(1L, "chat", "投诉");
        order.verify(lock).unlock();
        order.verify(workflow).execute(input);
        var message = ArgumentCaptor.forClass(TraceMessage.class);
        order.verify(facade).finishWithTracesLocally(message.capture());
        assertTrue(message.getValue().isSuccess());
        assertFalse(message.getValue().isJudged());
    }

    private String stream(Flux<ChatResponse> chunks) {
        when(users.getLoginUser()).thenReturn(User.builder().id(1L).build());
        var request = new ChatSendRequest();
        request.setChatId("chat");
        request.setMessage("投诉");
        turn.setResult("原结论 R-02");
        turn.setReason("依据");
        var orchestrator = mock(LiabilityOrchestrator.class);
        when(orchestrator.executeTurn("投诉", "chat")).thenReturn(turn);
        when(agent.streamOutput("投诉", "原结论 R-02", "依据")).thenReturn(chunks);
        var chat = new ChatServiceImpl(mapper, mock(ChatMemoryMapper.class), users, facade, orchestrator, agent);
        var done = chat.streamSend(request).blockLast();
        assertNotNull(done);
        assertEquals("done", done.event());
        return done.data();
    }

    private ChatResponse chunk(String content, int tokens) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(content))),
                ChatResponseMetadata.builder().model("ollama").usage(new DefaultUsage(tokens, 1)).build());
    }

    @Test
    void presentationUsesFinalCumulativeUsageAndCurrentTurnOnly() {
        assertEquals("结论 R-02", stream(Flux.just(chunk("结论 ", 2), chunk("R-02", 5))));
        var trace = ArgumentCaptor.forClass(RunTrace.class);
        verify(facade).finishPresentation(trace.capture(), eq("结论 R-02"));
        assertEquals(7L, trace.getValue().getSessionId());
        assertEquals(6L, trace.getValue().getTotalTokens());
        verify(mapper, never()).selectList(any());
    }

    @Test
    void failedPresentationStillRecordsReportedUsageAndKeepsOriginal() {
        assertEquals("原结论 R-02", stream(Flux.just(chunk("片段", 2))
                .concatWith(Flux.error(new IllegalStateException()))));
        var trace = ArgumentCaptor.forClass(RunTrace.class);
        verify(facade).finishPresentation(trace.capture(), isNull());
        assertEquals(3L, trace.getValue().getTotalTokens());
    }
}
