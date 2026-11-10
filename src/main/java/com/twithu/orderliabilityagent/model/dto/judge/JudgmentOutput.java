package com.twithu.orderliabilityagent.model.dto.judge;

import com.twithu.orderliabilityagent.core.judge.guard.ConfidenceScorer.ConfidenceReport;
import com.twithu.orderliabilityagent.core.judge.guard.JudgmentGuard.GuardReport;
import com.twithu.orderliabilityagent.entity.Rule;
import com.twithu.orderliabilityagent.entity.RunTrace;
import com.twithu.orderliabilityagent.model.dto.FieldDiff;
import com.twithu.orderliabilityagent.model.dto.JudgmentResult;

import java.util.List;

public record JudgmentOutput(Status status, String response, String memoryInput, String orderNo,
                             List<FieldDiff> differences, List<Rule> rules, JudgmentResult judgment,
                             ConfidenceReport confidence, GuardReport guard, List<RunTrace> traces) {
    public enum Status {
        NEED_INPUT, JUDGED, REVIEW_REQUIRED, FAILED
    }

    public long totalTokens() {
        return traces.stream().filter(t -> Integer.valueOf(1).equals(t.getNeedTokenRecord()))
                .mapToLong(RunTrace::getTotalTokens).sum();
    }
}
