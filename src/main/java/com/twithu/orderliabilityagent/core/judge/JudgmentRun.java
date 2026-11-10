package com.twithu.orderliabilityagent.core.judge;

import com.twithu.orderliabilityagent.core.judge.guard.ConfidenceScorer.ConfidenceReport;
import com.twithu.orderliabilityagent.core.judge.guard.JudgmentGuard.GuardReport;
import com.twithu.orderliabilityagent.entity.Rule;
import com.twithu.orderliabilityagent.entity.RunTrace;
import com.twithu.orderliabilityagent.model.dto.FieldDiff;
import com.twithu.orderliabilityagent.model.dto.JudgmentResult;
import com.twithu.orderliabilityagent.model.dto.judge.JudgmentOutput;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.ArrayList;
import java.util.List;

import static com.twithu.orderliabilityagent.model.dto.judge.JudgmentOutput.Status;

/** 每次执行独享，包含失败前已发生的模型调用。 */
final class JudgmentRun {
    private final List<RunTrace> traces = new ArrayList<>();
    String prompt;
    String orderNo;
    List<FieldDiff> differences = new ArrayList<>();
    List<Rule> rules = List.of();

    JudgmentRun(String prompt) {
        this.prompt = prompt;
    }

    JudgmentOutput stop(Status status, String response) {
        return finish(status, response, null, null, null);
    }

    JudgmentOutput finish(Status status, String response, JudgmentResult judgment,
                          ConfidenceReport confidence, GuardReport guard) {
        return new JudgmentOutput(status, response, prompt, orderNo, List.copyOf(differences),
                List.copyOf(rules), judgment, confidence, guard, List.copyOf(traces));
    }

    void trace(String step, String tool, long start, String detail) {
        traces.add(RunTrace.builder().step(step).tool(tool).detail(detail)
                .timeCost((int) (System.currentTimeMillis() - start))
                .needTokenRecord(0).promptTokens(0L).completionTokens(0L).totalTokens(0L).build());
    }

    void describeLastCall(String step, String detail) {
        if (!traces.isEmpty() && step.equals(traces.getLast().getStep())) {
            traces.getLast().setDetail(detail);
        }
    }

    // 在结构化校验的重试循环内计量，避免重复累加最终 responseEntity 的 Usage。
    ChatModel meter(ChatModel chatModel, String step) {
        return new ChatModel() {
            @Override
            public ChatOptions getOptions() {
                return chatModel.getOptions();
            }

            // @Override
            // public ChatOptions getDefaultOptions() {
            //     return chatModel.getDefaultOptions();
            // }

            @Override
            public ChatResponse call(Prompt request) {
                long start = System.currentTimeMillis();
                ChatResponse response = null;
                try {
                    response = chatModel.call(request);
                    return response;
                } finally {
                    var metadata = response == null ? null : response.getMetadata();
                    Usage usage = metadata == null ? null : metadata.getUsage();
                    String model = metadata == null ? null : metadata.getModel();
                    traces.add(RunTrace.modelTrace(step, model, usage, start,
                            response == null ? "调用失败" : null));
                }
            }
        };
    }
}
