package com.twithu.orderliabilityagent.core.judge;

import com.twithu.orderliabilityagent.entity.RunTrace;
import com.twithu.orderliabilityagent.entity.Session;
import com.twithu.orderliabilityagent.model.dto.TraceMessage;
import com.twithu.orderliabilityagent.model.dto.judge.JudgmentOutput;
import tools.jackson.databind.ObjectMapper;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static com.twithu.orderliabilityagent.model.dto.judge.JudgmentOutput.Status;

/**
 * V1 在现有表上记录任务。一个轮次执行一次，复判和申诉生成新轮次。
 * 任务摘要是根步骤，与轮次一起提交。子步骤通过 session_id 关联根步骤。
 */
public record JudgmentTask(Conversation conversation, long turnId, DisputeCase dispute, AgentRun run,
                           Judgment judgment, ReviewTicket review) {
    private static final ObjectMapper JSON = new ObjectMapper();

    public record Conversation(long userId, String chatId) {}
    public record DisputeCase(String caseId, String orderNo, boolean closed) {}
    public record AgentRun(long runId, String traceId, Status status) {}
    public record AgentStep(long stepId, Long parentStepId, long runId, String step) {}
    public record Judgment(String ruleId, String liability, String secondaryLiability, String tier) {}
    public record ReviewTicket(long runId, List<String> issues) {}

    public AgentStep step(RunTrace root, RunTrace trace) {
        if (!root.getSessionId().equals(run.runId()) || !trace.getSessionId().equals(run.runId())
                || !"JUDGMENT_RUN".equals(root.getStep())) {
            throw new IllegalArgumentException("步骤与任务不匹配");
        }
        return new AgentStep(trace.getId(), root.getId().equals(trace.getId()) ? null : root.getId(),
                run.runId(), trace.getStep());
    }

    public static TraceMessage finish(Session turn, JudgmentOutput output, int elapsed) {
        var result = output.judgment();
        var status = output.status();
        var conversation = new Conversation(turn.getUserId(), turn.getChatId());
        // 同一用户、对话和订单共享案件。尚无订单号时只记录轮次。
        String caseId = output.orderNo() == null ? null : UUID.nameUUIDFromBytes(
                (turn.getUserId() + ":" + turn.getChatId() + ":" + output.orderNo())
                        .getBytes(StandardCharsets.UTF_8)).toString();
        var dispute = caseId == null ? null : new DisputeCase(caseId, output.orderNo(), status == Status.JUDGED);
        var run = new AgentRun(turn.getId(), UUID.randomUUID().toString(), status);
        var judgment = result == null ? null : new Judgment(result.getRuleId(),
                result.getLiability().name(),
                result.getSecondaryLiability() == null ? null : result.getSecondaryLiability().name(),
                output.confidence().tier());
        var review = status == Status.REVIEW_REQUIRED ? new ReviewTicket(turn.getId(),
                output.guard() == null ? List.of(output.response()) : output.guard().issues()) : null;
        var task = new JudgmentTask(conversation, turn.getId(), dispute, run, judgment, review);
        return TraceMessage.builder().sessionId(turn.getId()).chatId(turn.getChatId())
                .success(status != Status.FAILED).judged(status == Status.JUDGED)
                .orderNo(output.orderNo()).result(output.response())
                .reason(result == null ? null : result.getReason())
                .confidenceScore(output.confidence() == null ? null :
                        BigDecimal.valueOf(output.confidence().score()).setScale(2, RoundingMode.HALF_UP))
                .errorMessage(status == Status.FAILED ? output.response() : null)
                .taskSummary(JSON.writeValueAsString(task))
                .memoryInput(output.memoryInput()).totalTokens(output.totalTokens())
                .latencyMs(elapsed).traces(output.traces()).build();
    }

    public static JudgmentTask fromRoot(RunTrace root) {
        return JSON.readValue(root.getDetail(), JudgmentTask.class);
    }
}
