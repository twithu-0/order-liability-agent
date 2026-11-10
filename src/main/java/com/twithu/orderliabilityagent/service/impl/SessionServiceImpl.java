package com.twithu.orderliabilityagent.service.impl;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.twithu.orderliabilityagent.common.exception.ErrorCode;
import com.twithu.orderliabilityagent.common.exception.ThrowUtil;
import com.twithu.orderliabilityagent.entity.Session;
import com.twithu.orderliabilityagent.mapper.SessionMapper;
import com.twithu.orderliabilityagent.model.dto.TraceMessage;
import com.twithu.orderliabilityagent.model.enums.SessionStatus;
import com.twithu.orderliabilityagent.service.SessionService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.Objects;

@Service
@RequiredArgsConstructor
public class SessionServiceImpl extends ServiceImpl<SessionMapper, Session> implements SessionService {

    private static final int ERROR_MESSAGE_MAX = 1000;
    private final SessionMapper sessionMapper;

    /** 调用方在对话锁内提交此短事务，释放锁后由 RUNNING 阻止并发轮次。 */
    @Override
    @Transactional(rollbackFor = Exception.class)
    public Session startTurn(Long userId, String chatId, String userInput) {
        ThrowUtil.throwIf(sessionMapper.countBlockingTurns(chatId, userId) > 0,
                ErrorCode.OPERATION_ERROR, "当前对话不可用或还有判责请求在处理中，请稍后重试。");
        Session turn = createSession(userId, chatId, userInput);
        markRunning(turn.getId());
        turn.setStatus(SessionStatus.RUNNING.getCode());
        return turn;
    }

    @Override
    public boolean finishTurn(TraceMessage message) {
        SessionStatus target = message.isSuccess() ? SessionStatus.COMPLETED : SessionStatus.FAILED;
        String error = truncate(message.getErrorMessage(), ERROR_MESSAGE_MAX);
        if (sessionMapper.finishTurn(message, target.getCode(), error) == 1) {
            return true;
        }
        Session existing = sessionMapper.selectById(message.getSessionId());
        ThrowUtil.throwIf(existing == null || !target.getCode().equals(existing.getStatus())
                        || !Objects.equals(message.getResult(), existing.getResult()),
                ErrorCode.OPERATION_ERROR, "轮次已失效，无法提交结果");
        return false;
    }

    @Override
    public void updatePresentation(Long sessionId, String result) {
        ThrowUtil.throwIf(sessionMapper.updatePresentation(sessionId, result) != 1,
                ErrorCode.OPERATION_ERROR, "轮次已失效，无法更新展示内容");
    }

    @Override
    public Session createSession(Long userId, String chatId, String userInput) {
        ThrowUtil.throwIf(userInput == null || userInput.isBlank(),
                ErrorCode.PARAMS_ERROR, "客服输入不能为空");
        ThrowUtil.throwIf(chatId == null || chatId.isBlank(),
                ErrorCode.PARAMS_ERROR, "chatId 不能为空");
        Session session = Session.builder()
                .content(userInput)
                .userId(userId)
                .chatId(chatId)
                .status(SessionStatus.PENDING.getCode())
                .build();
        sessionMapper.insert(session);
        return session;
    }

    @Override
    public void markRunning(Long sessionId) {
        Session session = sessionMapper.selectById(sessionId);
        if (Objects.equals(session.getStatus(), SessionStatus.RUNNING.getCode())) {
            return;
        }
        ThrowUtil.throwIf(!Objects.equals(session.getStatus(), SessionStatus.PENDING.getCode()),
                ErrorCode.OPERATION_ERROR,
                "非法状态流转：" + session.getStatus() + " → RUNNING");
        ThrowUtil.throwIf(sessionMapper.casStatus(sessionId, SessionStatus.PENDING.getCode(),
                SessionStatus.RUNNING.getCode()) != 1, ErrorCode.OPERATION_ERROR, "轮次启动失败");
    }

    @Override
    public void markCompleted(Long sessionId, Long totalTokens,
                              BigDecimal costEstimate, Integer latencyMs) {
        Session session = getById(sessionId);
        if (Objects.equals(session.getStatus(), SessionStatus.COMPLETED.getCode())) {
            return;
        }
        ThrowUtil.throwIf(!Objects.equals(session.getStatus(), SessionStatus.RUNNING.getCode()),
                ErrorCode.OPERATION_ERROR,
                "非法状态流转：" + session.getStatus() + " → COMPLETED");
        sessionMapper.casCompleted(sessionId, SessionStatus.RUNNING.getCode(),
                SessionStatus.COMPLETED.getCode(), totalTokens, latencyMs);
    }

    @Override
    public void appendTokens(Long sessionId, long extraTokens) {
        if (extraTokens <= 0) {
            return;
        }
        sessionMapper.appendTokens(sessionId, extraTokens);
    }

    @Override
    public void markFailed(Long sessionId, String errorMessage) {
        Session session = getById(sessionId);
        if (Objects.equals(session.getStatus(), SessionStatus.FAILED.getCode())) {
            return;
        }
        ThrowUtil.throwIf(Objects.equals(session.getStatus(), SessionStatus.COMPLETED.getCode()),
                ErrorCode.OPERATION_ERROR, "会话已完成，不能转为 FAILED");
        String safeMessage = truncate(errorMessage, ERROR_MESSAGE_MAX);
        sessionMapper.casFailed(sessionId, SessionStatus.PENDING.getCode(), SessionStatus.RUNNING.getCode(),
                SessionStatus.FAILED.getCode(), safeMessage);
    }

    @Override
    public void saveRemark(Long sessionId, String remark) {
        sessionMapper.updateRemark(sessionId, truncate(remark, ERROR_MESSAGE_MAX));
    }

    /**
     * 截断文本到最大长度，超长部分以省略号结尾。
     */
    private String truncate(String text, int maxLength) {
        if (text == null) {
            return null;
        }
        if (text.length() <= maxLength) {
            return text;
        }
        return text.substring(0, maxLength) + "...(truncated)";
    }
}
