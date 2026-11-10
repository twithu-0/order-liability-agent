package com.twithu.orderliabilityagent.core.judge;

import com.twithu.orderliabilityagent.common.BaseResponse;
import com.twithu.orderliabilityagent.common.ResultUtil;
import com.twithu.orderliabilityagent.common.exception.BusinessException;
import com.twithu.orderliabilityagent.common.exception.ErrorCode;
import com.twithu.orderliabilityagent.constants.MqConstant;
import com.twithu.orderliabilityagent.entity.Session;
import com.twithu.orderliabilityagent.entity.User;
import com.twithu.orderliabilityagent.model.dto.TraceMessage;
import com.twithu.orderliabilityagent.model.dto.judge.JudgmentInput;
import com.twithu.orderliabilityagent.model.dto.judge.JudgmentOutput;
import com.twithu.orderliabilityagent.model.enums.SessionStatus;
import com.twithu.orderliabilityagent.service.SessionFacade;
import com.twithu.orderliabilityagent.service.SessionService;
import com.twithu.orderliabilityagent.service.UserService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.rocketmq.client.producer.LocalTransactionState;
import org.apache.rocketmq.client.producer.TransactionSendResult;
import org.apache.rocketmq.spring.core.RocketMQTemplate;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.messaging.support.MessageBuilder;
import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;

@Slf4j
@Component
@RequiredArgsConstructor
public class LiabilityOrchestrator {
    private static final String CHAT_LOCK_PREFIX = "liability:chat:lock:";
    private final RedissonClient redissonClient;
    private final SessionService sessionService;
    private final SessionFacade sessionFacade;
    private final JudgmentWorkflow workflow;
    private final UserService userService;
    private final RocketMQTemplate rocketMQTemplate;

    public BaseResponse<String> execute(String userPrompt, String chatId) {
        return ResultUtil.success(executeTurn(userPrompt, chatId).getResult());
    }

    /** 流式展示必须绑定本轮，不能在释放锁后再查最近一轮。 */
    public Session executeTurn(String userPrompt, String chatId) {
        Session turn = startTurn(userService.getLoginUser(), userPrompt, chatId);
        long start = System.currentTimeMillis();
        try {
            // 执行判责主流程
            JudgmentOutput output = workflow.execute(new JudgmentInput(userPrompt, chatId));
            TraceMessage message = JudgmentTask.finish(turn, output, (int) (System.currentTimeMillis() - start));
            sendFinishTransaction(message);
            turn.setStatus((message.isSuccess() ? SessionStatus.COMPLETED : SessionStatus.FAILED).getCode());
            turn.setOrderNo(message.getOrderNo());
            turn.setConfidenceScore(message.getConfidenceScore());
            turn.setResult(message.getResult());
            turn.setReason(message.getReason());
            return turn;
        } catch (RuntimeException e) {
            log.error("判责收尾失败，sessionId={}", turn.getId(), e);
            sessionService.markFailed(turn.getId(), "判责收尾失败");
            turn.setStatus(SessionStatus.FAILED.getCode());
            turn.setResult("判责收尾落库失败，请稍后重试或转人工处理。");
            return turn;
        }
    }

    private Session startTurn(User user, String userPrompt, String chatId) {
        RLock lock = redissonClient.getLock(CHAT_LOCK_PREFIX + chatId);
        boolean locked = false;
        try {
            locked = lock.tryLock(0L, TimeUnit.MILLISECONDS);// 时间设为0，使用看门狗管理时间
            if (!locked) {
                log.warn("chatId={} 上一轮判责尚未结束，本轮请求被拒绝", chatId);
                throw new BusinessException(ErrorCode.OPERATION_ERROR, "当前对话还有判责请求在处理中，请等待上一条回复完成后重试。");
            }
            return sessionService.startTurn(user.getId(), chatId, userPrompt);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("chatId={} 等待判责锁时被中断", chatId, e);
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "判责请求处理被中断，请稍后重试。");
        } finally {
            if (locked && lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }

    private void sendFinishTransaction(TraceMessage finish) {
        TransactionSendResult sendResult;
        try {
            sendResult = rocketMQTemplate.sendMessageInTransaction(
                    MqConstant.TRACE_DESTINATION,
                    MessageBuilder
                            .withPayload(finish)
                            .setHeader(MqConstant.HEADER_SESSION_ID, String.valueOf(finish.getSessionId()))
                            .build(),
                    finish);
        } catch (Exception e) {// todo 有异常
            log.warn("收尾事务消息发送失败，降级为直接本地事务收尾：sessionId={}", finish.getSessionId(), e);
            sessionFacade.finishWithTracesLocally(finish);
            return;
        }
        if (sendResult == null || sendResult.getLocalTransactionState() != LocalTransactionState.COMMIT_MESSAGE) {
            throw new BusinessException(ErrorCode.SYSTEM_ERROR, "判责收尾落库失败，请稍后重试或转人工处理。");
        }
    }
}
