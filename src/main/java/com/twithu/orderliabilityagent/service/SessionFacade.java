package com.twithu.orderliabilityagent.service;

import cn.hutool.core.collection.CollUtil;
import com.twithu.orderliabilityagent.constants.MqConstant;
import com.twithu.orderliabilityagent.core.judge.LiabilityAgent;
import com.twithu.orderliabilityagent.entity.MqConsumeRecord;
import com.twithu.orderliabilityagent.entity.RunTrace;
import com.twithu.orderliabilityagent.mapper.MqConsumeRecordMapper;
import com.twithu.orderliabilityagent.mapper.RunTraceMapper;
import com.twithu.orderliabilityagent.model.dto.TraceMessage;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
@RequiredArgsConstructor
public class SessionFacade {

    private final SessionService sessionService;
    private final LiabilityAgent agent;
    private final RunTraceMapper runTraceMapper;
    private final MqConsumeRecordMapper mqConsumeRecordMapper;

    @Transactional(rollbackFor = Exception.class)
    public void finishTurn(TraceMessage message) {
        if (!sessionService.finishTurn(message)) {
            return;
        }
        // 摘要必须随判责提交，异步轨迹延迟或进死信时仍能查询复核原因。
        if (message.getTaskSummary() != null) {
            runTraceMapper.insert(RunTrace.builder().sessionId(message.getSessionId())
                    .step("JUDGMENT_RUN").detail(message.getTaskSummary())
                    .timeCost(message.getLatencyMs()).needTokenRecord(0)
                    .promptTokens(0L).completionTokens(0L).totalTokens(0L).build());
        }
        agent.rememberTurn(message.getChatId(), message.getMemoryInput(), message.getResult(),
                message.isSuccess() && message.isJudged());
    }

    @Transactional(rollbackFor = Exception.class)
    public void finishPresentation(RunTrace trace, String result) {
        if (result != null) {
            sessionService.updatePresentation(trace.getSessionId(), result);
        }
        runTraceMapper.insert(trace);
        sessionService.appendTokens(trace.getSessionId(), trace.getTotalTokens());
    }

    @Transactional(rollbackFor = Exception.class)
    public void persistTraces(TraceMessage message) {
        MqConsumeRecord record = MqConsumeRecord.builder()
                .bizKey(message.getSessionId() + MqConstant.BIZ_KEY_TRACE_SUFFIX)
                .consumerGroup(MqConstant.TRACE_CONSUMER_GROUP)
                .build();
        try {
            mqConsumeRecordMapper.insert(record);
        } catch (DuplicateKeyException e) {
            log.info("轨迹消息重复投递，幂等跳过：bizKey={}", record.getBizKey());
            return;
        }
        if (CollUtil.isNotEmpty(message.getTraces())) {
            for (RunTrace trace : message.getTraces()) {
                // sessionId 以消息为准，不信任载荷内嵌值，防串会话
                trace.setSessionId(message.getSessionId());
                runTraceMapper.insert(trace);
            }
        }
        sessionService.appendTokens(message.getSessionId(),
                message.getTotalTokens() == null ? 0L : message.getTotalTokens());
    }

    @Transactional(rollbackFor = Exception.class)
    public void finishWithTracesLocally(TraceMessage message) {
        finishTurn(message);
        persistTraces(message);
    }
}
