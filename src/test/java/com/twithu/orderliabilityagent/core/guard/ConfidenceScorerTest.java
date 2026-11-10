package com.twithu.orderliabilityagent.core.guard;

import com.twithu.orderliabilityagent.core.judge.guard.ConfidenceScorer;
import com.twithu.orderliabilityagent.entity.Rule;
import com.twithu.orderliabilityagent.model.dto.FieldDiff;
import com.twithu.orderliabilityagent.model.dto.JudgmentResult;
import com.twithu.orderliabilityagent.model.enums.Liability;
import org.junit.jupiter.api.Test;
import org.springframework.ai.document.Document;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P8 可信度打分器单测：三维打分 + 特殊规则豁免。纯单元测试，不启动 Spring 上下文。
 */
class ConfidenceScorerTest {

    private final ConfidenceScorer scorer = new ConfidenceScorer();

    private static final String BRANCHES = """
            [{"when":{"firstBadHop":"OURS"},"liability":"OURS_PRIMARY"},
             {"when":{"firstBadHop":"CHANNEL"},"liability":"CHANNEL_PRIMARY"},
             {"when":{"firstBadHop":"SUPPLIER"},"liability":"SUPPLIER_PRIMARY"},
             {"when":{"firstBadHop":"NONE"},"liability":"UNDETERMINED"},
             {"when":{"firstBadHop":"EVIDENCE_GAP"},"liability":"UNDETERMINED"}]
            """;

    private Rule rule(String defaultLiability) {
        return Rule.builder().ruleId("R-02").branchesJson(BRANCHES)
                .defaultLiability(Liability.of(defaultLiability)).status(1).build();
    }

    private JudgmentResult judgment(Liability liability, String reason, String result, Double confidence) {
        JudgmentResult r = new JudgmentResult();
        r.setRuleId("R-02");
        r.setLiability(liability);
        r.setSecondaryLiability(Liability.NONE);
        r.setReason(reason);
        r.setResult(result);
        r.setConfidence(confidence);
        return r;
    }

    private List<FieldDiff> diffs(String hop) {
        return List.of(new FieldDiff("bedType", "大床", "大床", "双床", "双床", hop));
    }

    private Document doc(String ruleId, double similarity, double rerank) {
        return new Document("t-" + ruleId, Map.of("rule_id", ruleId, "rerank_score", rerank))
                .mutate().score(similarity).build();
    }

    @Test
    void specialOverrideExemptsBranchMismatch() {
        ConfidenceScorer.ConfidenceReport report = scorer.score(
                judgment(Liability.OURS_PRIMARY, "渠道展示双床与我司下发大床不一致，按特殊规则归我司", "我认为是我司责任", 0.9),
                rule("SUPPLIER_PRIMARY"), diffs("CHANNEL"), List.of(doc("R-02", 0.85, 0.90)), "去哪儿");
        assertTrue(report.specialOverride());
        assertEquals(1.0, report.consistencyScore(), 1e-9);
        assertEquals("HIGH", report.tier());
    }

    @Test
    void nonSpecialChannelMismatchPenalized() {
        ConfidenceScorer.ConfidenceReport report = scorer.score(
                judgment(Liability.OURS_PRIMARY, "渠道展示双床与我司下发大床不一致", "我认为是我司责任", 0.9),
                rule("SUPPLIER_PRIMARY"), diffs("CHANNEL"), List.of(doc("R-02", 0.85, 0.90)), "携程");
        assertFalse(report.specialOverride());
        assertEquals(0.6, report.consistencyScore(), 1e-9);
    }

    @Test
    void supplierHopEvidenceWeaker() {
        List<FieldDiff> supplier = List.of(new FieldDiff("bedType", "大床", "大床", "大床", "双床", "SUPPLIER"));
        ConfidenceScorer.ConfidenceReport report = scorer.score(
                judgment(Liability.SUPPLIER_PRIMARY, "链路一致但实际双床", "供应商责任", 0.9),
                rule("SUPPLIER_PRIMARY"), supplier, List.of(doc("R-02", 0.85, 0.90)), "携程");
        assertEquals(0.7, report.evidenceScore(), 1e-9);
    }

    @Test
    void evidenceGapLowEvidence() {
        ConfidenceScorer.ConfidenceReport report = scorer.score(
                judgment(Liability.UNDETERMINED, "缺失跳双床无法定位", "无法确定责任方", 0.5),
                rule("SUPPLIER_PRIMARY"), diffs("EVIDENCE_GAP"), List.of(doc("R-02", 0.85, 0.90)), "携程");
        assertEquals(0.3, report.evidenceScore(), 1e-9);
    }

    @Test
    void freeTextFieldDeduction() {
        List<FieldDiff> freeText = List.of(
                new FieldDiff("hotelName", "京州大酒店", "京州大酒店", "京州大洒店", "京州大酒店", "CHANNEL"));
        ConfidenceScorer.ConfidenceReport report = scorer.score(
                judgment(Liability.CHANNEL_PRIMARY, "渠道展示京州大洒店与下发京州大酒店不一致", "渠道责任", 0.9),
                rule("SUPPLIER_PRIMARY"), freeText, List.of(doc("R-02", 0.85, 0.90)), "携程");
        assertEquals(0.9, report.evidenceScore(), 1e-9);
    }

    @Test
    void ruleCompetitionDeduction() {
        ConfidenceScorer.ConfidenceReport report = scorer.score(
                judgment(Liability.CHANNEL_PRIMARY, "渠道展示双床与下发大床不一致", "渠道责任", 0.9),
                rule("SUPPLIER_PRIMARY"), diffs("CHANNEL"),
                List.of(doc("R-02", 0.85, 0.90), doc("R-03", 0.80, 0.88)), "携程");
        assertEquals(0.9, report.ruleScore(), 1e-9);
    }

    @Test
    void undeterminedRuleCapsRuleScore() {
        ConfidenceScorer.ConfidenceReport report = scorer.score(
                judgment(Liability.UNDETERMINED, "证据不足双床", "无法确定责任方", 0.5),
                rule("UNDETERMINED"), diffs("CHANNEL"), List.of(doc("R-02", 0.85, 0.90)), "携程");
        assertEquals(0.5, report.ruleScore(), 1e-9);
    }

    @Test
    void selfReportDeviationPenalty() {
        ConfidenceScorer.ConfidenceReport report = scorer.score(
                judgment(Liability.UNDETERMINED, "缺失跳双床无法定位", "无法确定责任方", 0.3),
                rule("SUPPLIER_PRIMARY"), diffs("EVIDENCE_GAP"), List.of(doc("R-02", 0.85, 0.90)), "携程");
        assertTrue(report.deductions().stream().anyMatch(s -> s.contains("自报置信度")));
        assertEquals(0.95, report.consistencyScore(), 1e-9);
    }

    @Test
    void matchedBranchHighConfidence() {
        ConfidenceScorer.ConfidenceReport report = scorer.score(
                judgment(Liability.CHANNEL_PRIMARY, "渠道展示双床与下发大床不一致", "渠道责任", 0.9),
                rule("SUPPLIER_PRIMARY"), diffs("CHANNEL"), List.of(doc("R-02", 0.85, 0.90)), "携程");
        assertEquals(1.0, report.score(), 1e-9);
        assertEquals("HIGH", report.tier());
        assertTrue(report.deductions().isEmpty());
    }
}
