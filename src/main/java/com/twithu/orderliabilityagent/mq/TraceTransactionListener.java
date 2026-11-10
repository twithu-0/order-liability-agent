package com.twithu.orderliabilityagent.mq;

import cn.hutool.json.JSONUtil;
import com.twithu.orderliabilityagent.constants.MqConstant;
import com.twithu.orderliabilityagent.entity.Session;
import com.twithu.orderliabilityagent.mapper.SessionMapper;
import com.twithu.orderliabilityagent.model.dto.TraceMessage;
import com.twithu.orderliabilityagent.model.enums.SessionStatus;
import com.twithu.orderliabilityagent.service.SessionFacade;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.spring.annotation.RocketMQTransactionListener;
import org.apache.rocketmq.spring.core.RocketMQLocalTransactionListener;
import org.apache.rocketmq.spring.core.RocketMQLocalTransactionState;
import org.springframework.messaging.Message;

import java.nio.charset.StandardCharsets;
import java.util.Objects;

@Slf4j
@RequiredArgsConstructor
@RocketMQTransactionListener
public class TraceTransactionListener implements RocketMQLocalTransactionListener {

    private final SessionFacade sessionFacade;
    private final SessionMapper sessionMapper;

    @Override
    public RocketMQLocalTransactionState executeLocalTransaction(Message msg, Object arg) {
        TraceMessage finish = resolveMessage(msg, arg);
        if (finish == null || finish.getSessionId() == null) {
            log.error("事务消息载荷缺失 sessionId，直接回滚：{}", msg);
            return RocketMQLocalTransactionState.ROLLBACK;
        }
        try {
            sessionFacade.finishTurn(finish);
            return RocketMQLocalTransactionState.COMMIT;
        } catch (Exception e) {
            log.error("判责收尾落库失败，事务消息回滚：sessionId={}", finish.getSessionId(), e);
            return RocketMQLocalTransactionState.ROLLBACK;
        }
    }

    /** 消息只运送轨迹，轮次成功和失败都需要保留调用记录。 */
    @Override
    public RocketMQLocalTransactionState checkLocalTransaction(Message msg) {
        Long sessionId = resolveSessionId(msg);
        if (sessionId == null) {
            log.error("事务回查消息缺失 sessionId，回滚：{}", msg);
            return RocketMQLocalTransactionState.ROLLBACK;
        }
        Session session = sessionMapper.selectById(sessionId);
        if (session == null) {
            return RocketMQLocalTransactionState.ROLLBACK;
        }
        SessionStatus status = SessionStatus.of(session.getStatus());
        if (status == SessionStatus.COMPLETED || status == SessionStatus.FAILED) {
            return RocketMQLocalTransactionState.COMMIT;
        }
        return RocketMQLocalTransactionState.UNKNOWN;
    }

    private TraceMessage resolveMessage(Message msg, Object arg) {
        if (arg instanceof TraceMessage finish) {
            return finish;
        }
        try {
            Object payload = msg.getPayload();
            String json = payload instanceof byte[] bytes
                    ? new String(bytes, StandardCharsets.UTF_8)
                    : Objects.toString(payload, null);
            return json == null ? null : JSONUtil.toBean(json, TraceMessage.class);
        } catch (Exception e) {
            log.error("事务消息载荷解析失败", e);
            return null;
        }
    }

    private Long resolveSessionId(Message msg) {
        Object header = msg.getHeaders().get(MqConstant.HEADER_SESSION_ID);
        if (header != null) {
            try {
                return Long.parseLong(header.toString());
            } catch (NumberFormatException ignored) {
                // 头部被篡改/格式异常时走载荷兜底
            }
        }
        TraceMessage finish = resolveMessage(msg, null);
        return finish == null ? null : finish.getSessionId();
    }
}
