package com.twithu.orderliabilityagent.service;

import com.twithu.orderliabilityagent.entity.Session;
import com.twithu.orderliabilityagent.model.dto.TraceMessage;

import java.math.BigDecimal;

public interface SessionService {
    Session startTurn(Long userId, String chatId, String userInput);

    boolean finishTurn(TraceMessage message);

    void updatePresentation(Long sessionId, String result);

    Session createSession(Long userId, String chatId, String userInput);

    void markRunning(Long sessionId);

    void markCompleted(Long sessionId, Long totalTokens, BigDecimal costEstimate, Integer latencyMs);

    void appendTokens(Long sessionId, long extraTokens);

    void markFailed(Long sessionId, String errorMessage);

    void saveRemark(Long sessionId, String remark);
}
