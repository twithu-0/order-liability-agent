package com.twithu.orderliabilityagent.mq;

import cn.hutool.core.util.RandomUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.twithu.orderliabilityagent.MyTest;
import com.twithu.orderliabilityagent.constants.MqConstant;
import com.twithu.orderliabilityagent.entity.MqConsumeRecord;
import com.twithu.orderliabilityagent.entity.RunTrace;
import com.twithu.orderliabilityagent.entity.Session;
import com.twithu.orderliabilityagent.mapper.MqConsumeRecordMapper;
import com.twithu.orderliabilityagent.mapper.RunTraceMapper;
import com.twithu.orderliabilityagent.mapper.SessionMapper;
import com.twithu.orderliabilityagent.model.dto.TraceMessage;
import com.twithu.orderliabilityagent.model.enums.SessionStatus;
import com.twithu.orderliabilityagent.service.SessionService;
import jakarta.annotation.Resource;
import org.apache.rocketmq.client.producer.LocalTransactionState;
import org.apache.rocketmq.client.producer.TransactionSendResult;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.junit.jupiter.api.Test;
import org.springframework.messaging.support.MessageBuilder;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.apache.rocketmq.spring.core.RocketMQLocalTransactionState.COMMIT;
import static org.apache.rocketmq.spring.core.RocketMQLocalTransactionState.UNKNOWN;

/**
 * 事务消息 + 轨迹异步化 + 幂等重试死信集成测试（B2/B3/B4 验收），需本机 RocketMQ/MySQL/Redis 已启动。
 * ① COMMIT：收尾落库成功，消费者异步落 trace + 原子累加 token，最终 total_tokens 与 trace 求和一致；
 * ② ROLLBACK：本地事务中途失败（PENDING 非法流转 COMPLETED），结论/状态回滚，trace 永不落库；
 * ③ 回查：直接调 checkLocalTransaction 验证状态机作答；
 * ④ 幂等：同一消息重复消费，trace 不重插、token 不重加；
 * ⑤ 重试→死信：毒消息（step=null 违反 NOT NULL）重试 3 次后进死信，告警 + remark 留痕，耗时约 2 分钟。
 * ⑤ 前置：死信 topic 默认只写不可读，需先执行一次授权（预创建即可）：
 * .\mqadmin.cmd updateTopic -n 127.0.0.1:9876 -c DefaultCluster -t '%DLQ%liability-trace-consumer' -p 6
 * 真实崩溃回查（发半消息后杀进程，观察 Broker 日志 CheckTransactionState）需手动演练，见 upgrade.md B2。
 */
@MyTest
class TraceTransactionMessageTest {

    @Resource
    private RocketMQTemplate rocketMQTemplate;
    @Resource
    private SessionService sessionService;
    @Resource
    private SessionMapper sessionMapper;
    @Resource
    private RunTraceMapper runTraceMapper;
    @Resource
    private MqConsumeRecordMapper mqConsumeRecordMapper;
    @Resource
    private TraceConsumer traceConsumer;
    @Resource
    private TraceTransactionListener transactionListener;

    /** 两条轨迹：LLM 步骤 token=6 + 非 LLM 步骤 token=0，汇总应为 6 */
    private List<RunTrace> sampleTraces(Long sessionId) {
        RunTrace llm = RunTrace.builder()
                .sessionId(sessionId).step("P2_EXTRACT").model("deepseek-chat")
                .promptTokens(4L).completionTokens(2L).totalTokens(6L)
                .timeCost(10).detail("集成测试轨迹").build();
        llm.setNeedTokenRecord(1);
        RunTrace tool = RunTrace.builder()
                .sessionId(sessionId).step("P4_EVIDENCE").tool("getOrderEvidence")
                .promptTokens(0L).completionTokens(0L).totalTokens(0L)
                .timeCost(1).detail("集成测试轨迹").build();
        tool.setNeedTokenRecord(0);
        return List.of(llm, tool);
    }

    private TraceMessage successMessage(Session session) {
        return TraceMessage.builder()
                .sessionId(session.getId())
                .chatId(session.getChatId())
                .success(true)
                .result("我认为是渠道主责。（事务消息测试）")
                .totalTokens(6L)
                .latencyMs(1)
                .memoryInput("事务消息测试输入")
                .judged(true)
                .traces(sampleTraces(session.getId()))
                .build();
    }

    private TransactionSendResult send(TraceMessage finish) {
        return rocketMQTemplate.sendMessageInTransaction(
                MqConstant.TRACE_DESTINATION,
                MessageBuilder.withPayload(finish)
                        .setHeader(MqConstant.HEADER_SESSION_ID, String.valueOf(finish.getSessionId()))
                        .build(),
                finish);
    }

    private long traceCount(Long sessionId) {
        return runTraceMapper.selectCount(new LambdaQueryWrapper<RunTrace>()
                .eq(RunTrace::getSessionId, sessionId));
    }

    private long consumeRecordCount(Long sessionId) {
        return mqConsumeRecordMapper.selectCount(new LambdaQueryWrapper<MqConsumeRecord>()
                .eq(MqConsumeRecord::getBizKey, sessionId + MqConstant.BIZ_KEY_TRACE_SUFFIX));
    }

    /** 轮询等待消费者异步落库最终一致（上限 10s） */
    private boolean awaitTraceConsistent(Long sessionId, long expectedTraces, long expectedTokens) throws InterruptedException {
        for (int i = 0; i < 50; i++) {
            Session s = sessionMapper.selectById(sessionId);
            if (traceCount(sessionId) == expectedTraces
                    && s.getTotalTokens() != null && s.getTotalTokens() == expectedTokens) {
                return true;
            }
            Thread.sleep(200);
        }
        return false;
    }

    @Test
    void commitPathWritesDbAndConsumerPersistsTraces() throws InterruptedException {
        Session session = sessionService.createSession(1L,
                "txcommit" + RandomUtil.randomNumbers(4), "事务消息COMMIT测试");
        sessionService.markRunning(session.getId());

        TransactionSendResult result = send(successMessage(session));

        assertEquals(LocalTransactionState.COMMIT_MESSAGE, result.getLocalTransactionState());
        Session saved = sessionMapper.selectById(session.getId());
        assertEquals(SessionStatus.COMPLETED.getCode(), saved.getStatus());
        assertEquals("我认为是渠道主责。（事务消息测试）", saved.getResult());
        // B3：收尾事务只写基线 0，trace 与汇总由消费者异步落库，轮询等待最终一致（上限 10s）
        assertTrue(awaitTraceConsistent(session.getId(), 2, 6L), "消费者应在 10s 内落齐 2 条 trace 且 total_tokens=6");
        // B3 验收：total_tokens 与 trace 表求和一致
        long traceSum = runTraceMapper.selectList(new LambdaQueryWrapper<RunTrace>()
                        .eq(RunTrace::getSessionId, session.getId())
                        .eq(RunTrace::getNeedTokenRecord, 1))
                .stream().mapToLong(RunTrace::getTotalTokens).sum();
        assertEquals(traceSum, sessionMapper.selectById(session.getId()).getTotalTokens());
    }

    @Test
    void rollbackPathLeavesDbAndTracesUntouched() throws InterruptedException {
        // 故意停在 PENDING：finishJudgment 里 markCompleted 非法流转抛异常，
        // 先写的 result 必须随本地事务一起回滚（A1），半消息 ROLLBACK 后消费者永远收不到
        Session session = sessionService.createSession(1L,
                "txrollback" + RandomUtil.randomNumbers(4), "事务消息ROLLBACK测试");

        TransactionSendResult result = send(successMessage(session));

        assertEquals(LocalTransactionState.ROLLBACK_MESSAGE, result.getLocalTransactionState());
        Session saved = sessionMapper.selectById(session.getId());
        assertEquals(SessionStatus.PENDING.getCode(), saved.getStatus());
        assertNull(saved.getResult());
        // 回滚的消息不投递：trace 一条都不落，token 不加
        Thread.sleep(1000);
        assertEquals(0L, traceCount(session.getId()));
        assertNull(sessionMapper.selectById(session.getId()).getTotalTokens());
    }

    @Test
    void checkAnswersBySessionState() {
        Session session = sessionService.createSession(1L,
                "txcheck" + RandomUtil.randomNumbers(4), "事务消息回查测试");
        sessionService.markRunning(session.getId());
        TraceMessage finish = successMessage(session);
        org.springframework.messaging.Message<TraceMessage> msg = MessageBuilder.withPayload(finish)
                .setHeader(MqConstant.HEADER_SESSION_ID, String.valueOf(session.getId()))
                .build();

        // 还在 RUNNING：本地事务未结束，答 UNKNOWN 让 Broker 过会儿再问
        assertEquals(UNKNOWN, transactionListener.checkLocalTransaction(msg));
        // 到终态后答 COMMIT
        sessionService.markCompleted(session.getId(), 0L, null, 1);
        assertEquals(COMMIT, transactionListener.checkLocalTransaction(msg));
    }

    @Test
    void redeliveryIsIdempotent() throws InterruptedException {
        Session session = sessionService.createSession(1L,
                "txidem" + RandomUtil.randomNumbers(4), "幂等防重测试");
        sessionService.markRunning(session.getId());
        TraceMessage finish = successMessage(session);
        assertEquals(LocalTransactionState.COMMIT_MESSAGE, send(finish).getLocalTransactionState());
        assertTrue(awaitTraceConsistent(session.getId(), 2, 6L), "首次消费应落齐 trace");

        // 模拟 RocketMQ 重复投递：同一消息再消费一次（业务键不变，msgId 变了也拦得住）
        traceConsumer.onMessage(finish);

        assertEquals(2L, traceCount(session.getId()));
        assertEquals(6L, sessionMapper.selectById(session.getId()).getTotalTokens());
        assertEquals(1L, consumeRecordCount(session.getId()));
    }

    @Test
    void poisonMessageRetriesThenLandsInDlq() throws InterruptedException {
        Session session = sessionService.createSession(1L,
                "txdlq" + RandomUtil.randomNumbers(4), "死信兜底测试");
        sessionService.markRunning(session.getId());
        // 毒消息：step=null 违反 t_run_trace.step NOT NULL，落库必失败；
        // 收尾事务不受影响（COMMIT），消费端重试 3 次（约 10s+30s+1m）后进死信
        RunTrace poison = RunTrace.builder()
                .sessionId(session.getId()).model("deepseek-chat")
                .promptTokens(0L).completionTokens(0L).totalTokens(0L)
                .timeCost(1).detail("毒消息：step 缺失").build();
        poison.setNeedTokenRecord(1);
        TraceMessage finish = TraceMessage.builder()
                .sessionId(session.getId()).chatId(session.getChatId())
                .success(true).result("死信测试结论").totalTokens(0L)
                .latencyMs(1).memoryInput("死信测试输入").judged(true)
                .traces(List.of(poison)).build();
        assertEquals(LocalTransactionState.COMMIT_MESSAGE, send(finish).getLocalTransactionState());

        // 轮询等死信消费者留痕（重试间隔固定，上限 150s）
        boolean dlqHandled = false;
        for (int i = 0; i < 150; i++) {
            Session s = sessionMapper.selectById(session.getId());
            if (s.getRemark() != null && s.getRemark().contains("死信")) {
                dlqHandled = true;
                break;
            }
            Thread.sleep(1000);
        }
        assertTrue(dlqHandled, "毒消息应在重试 3 次后进死信并留痕（确认已执行 mqadmin 死信 topic 授权）");
        // 已 COMPLETED 的会话保留判决，不标失败（A5）；trace 一条没落，消费记录随失败事务回滚
        Session saved = sessionMapper.selectById(session.getId());
        assertEquals(SessionStatus.COMPLETED.getCode(), saved.getStatus());
        assertEquals("死信测试结论", saved.getResult());
        assertEquals(0L, traceCount(session.getId()));
        assertEquals(0L, consumeRecordCount(session.getId()));
    }
}