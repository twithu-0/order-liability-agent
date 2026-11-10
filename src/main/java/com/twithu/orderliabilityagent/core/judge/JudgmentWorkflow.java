package com.twithu.orderliabilityagent.core.judge;

import cn.hutool.core.collection.CollUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.twithu.orderliabilityagent.common.exception.BusinessException;
import com.twithu.orderliabilityagent.core.judge.evidence.EvidenceComparator;
import com.twithu.orderliabilityagent.core.judge.evidence.OrderEvidenceTool;
import com.twithu.orderliabilityagent.core.judge.guard.ConfidenceScorer;
import com.twithu.orderliabilityagent.core.judge.guard.JudgmentGuard;
import com.twithu.orderliabilityagent.entity.Rule;
import com.twithu.orderliabilityagent.mapper.RuleMapper;
import com.twithu.orderliabilityagent.model.dto.ExtractResult;
import com.twithu.orderliabilityagent.model.dto.FieldDiff;
import com.twithu.orderliabilityagent.model.dto.JudgmentResult;
import com.twithu.orderliabilityagent.model.dto.OrderEvidence;
import com.twithu.orderliabilityagent.model.dto.PreprocessResult;
import com.twithu.orderliabilityagent.model.dto.judge.JudgmentInput;
import com.twithu.orderliabilityagent.model.dto.judge.JudgmentOutput;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.document.Document;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.*;
import java.util.stream.Collectors;

import static com.twithu.orderliabilityagent.constants.RuleConstant.SPECIAL_RULE_ID_LIST;
import static com.twithu.orderliabilityagent.model.dto.judge.JudgmentOutput.Status.*;

@Slf4j
@Component
@RequiredArgsConstructor
public class JudgmentWorkflow {
    private final JudgmentMemory memory;
    private final JudgmentModel model;
    private final RuleRetrieval retrieval;
    private final OrderEvidenceTool orderEvidenceTool;
    private final RuleMapper ruleMapper;
    private final JudgmentGuard judgmentGuard;
    private final ConfidenceScorer confidenceScorer;

    /** 执行判责流程：压缩、抽取、比对证据、RAG检索、判责等 **/
    public JudgmentOutput execute(JudgmentInput input) {
        JudgmentRun run = new JudgmentRun(input.userPrompt());
        try {
            run.prompt = model.compress(run, run.prompt, memory.window().get(input.chatId()));
            return evaluate(run);
        } catch (BusinessException e) {
            return run.stop(FAILED, e.getMessage());
        } catch (Exception e) {
            log.error("判责流程异常", e);
            return run.stop(FAILED, "判责流程异常，请稍后重试或转人工处理。");
        }
    }

    private JudgmentOutput evaluate(JudgmentRun run) {
        //校验输入的订单号信息
        PreprocessResult preResult = UserPromptPreprocess.extract(run.prompt);
        if (!preResult.isLiabilityRequest()) {
            return run.stop(NEED_INPUT,
                    "请补充订单号（MT开头+8位数字）后再次提问。");
        }

        run.orderNo = preResult.getOrderNoHint();
        // LLM抽取核心争议点等信息
        ExtractResult extractResult = model.extract(run, preResult).entity();
        // 向db补充抽取结果。不影响主流程。
        run.describeLastCall("P2_EXTRACT", "dimension=" + extractResult.getDimension()
                + ", field=" + extractResult.getDisputedFieldList());
        alignDisputedFields(extractResult);

        // 追问缺失的实际值，承诺值可从渠道展示快照补齐。
        List<String> disputedFields = extractResult.getDisputedFieldList();
        if (CollUtil.isEmpty(disputedFields)) {
            return run.stop(NEED_INPUT,
                    "已收到订单 " + run.orderNo + "，请补充：具体是哪个信息不一致（如床型、早餐、电话），以及客人实际遇到的情况。");
        }
        // 逐字段追问：每个争议点都有实际值才进入比对
        List<String> actualValues = extractResult.getActualValueList();
        List<String> missing = new ArrayList<>();
        for (int i = 0; i < disputedFields.size(); i++) {
            if (!StringUtils.hasText(actualValues.get(i))) {
                missing.add(disputedFields.get(i));
            }
        }
        if (!missing.isEmpty()) {
            return run.stop(NEED_INPUT,
                    "已收到订单 " + run.orderNo + "，请补充以下争议点客人实际遇到的情况：" + String.join("、", missing));
        }
        // 获取订单证据
        long t4 = System.currentTimeMillis();
        OrderEvidence evidence;
        try {
            evidence = orderEvidenceTool.getOrderEvidence(run.orderNo);
        } finally {
            run.trace("P4_EVIDENCE", "getOrderEvidence", t4, "orderNo=" + run.orderNo);
        }
        extractResult.setCustomer(evidence.channel());
        extractResult.setSupplier(evidence.supplier());

        return compareEvidence(run, evidence, extractResult);
    }

    private JudgmentOutput compareEvidence(JudgmentRun run, OrderEvidence evidence, ExtractResult extractResult) {
        List<String> disputedFields = extractResult.getDisputedFieldList();
        List<String> actualValues = extractResult.getActualValueList();
        // 客人实际体验值以本次投诉抽取为准，覆盖/补齐快照中的 customerActual
        Map<String, String> actual = new HashMap<>();
        for (int i = 0; i < disputedFields.size(); i++) {
            actual.put(disputedFields.get(i), actualValues.get(i));
        }

        evidence = new OrderEvidence(evidence.orderNo(), evidence.channel(), evidence.supplier(),
                evidence.supplierSource(), evidence.ourTransfer(), evidence.channelDisplay(), actual);

        // P5 比对证据：每个争议字段逐跳 diff，整体 firstBadHop 取最靠前出错环节
        long t5 = System.currentTimeMillis();
        List<FieldDiff> diffList = run.differences;
        for (String disputedField : disputedFields) {
            diffList.add(EvidenceComparator.diff(disputedField, evidence));
        }
        String aggregatedHop = EvidenceComparator.aggregateHop(diffList);
        StringJoiner hopDetail = new StringJoiner(", ");
        for (FieldDiff d : diffList) {
            hopDetail.add(d.field() + ":" + d.firstBadHop());
        }
        run.trace("P5_DIFF", null, t5,
                "firstBadHop=[" + hopDetail + "], aggregated=" + aggregatedHop);

        return retrieveAndJudge(run, evidence, extractResult);
    }

    private JudgmentOutput retrieveAndJudge(JudgmentRun run, OrderEvidence evidence, ExtractResult extractResult) {
        List<FieldDiff> diffList = run.differences;
        String retrievalQuery = model.rewrite(run, run.prompt);
        long t6 = System.currentTimeMillis();
        List<Document> retrievedRules = retrieval.retrieveRules(retrievalQuery, extractResult.getDimension());
        List<String> ruleIds = retrievedRules.stream()
                .map(d -> Objects.toString(d.getMetadata().get("rule_id"), null))
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
        run.trace("P6_RETRIEVAL", "pgvector", t6, "候选规则=" + ruleIds);
        if (ruleIds.isEmpty()) {
            return run.stop(REVIEW_REQUIRED, "未检索到相关规则，无法判责，请转人工处理。");
        }
        // 特殊规则只在正常召回后加入候选。
        ruleIds.addAll(SPECIAL_RULE_ID_LIST);
        List<Rule> rules = ruleMapper.selectList(new LambdaQueryWrapper<Rule>()
                .in(Rule::getRuleId, ruleIds)
                .eq(Rule::getStatus, 1));

        run.rules = rules;
        if (rules.isEmpty()) {
            return run.stop(REVIEW_REQUIRED, "数据库未检索到相关规则，无法判责，请转人工处理。");
        }
        JudgmentResult judgment = model.judge(run, extractResult.getSupplier(),
                extractResult.getCustomer(), extractResult.getComplaint(), diffList, rules).entity();
        //向db补充判责结果，不影响主流程
        run.describeLastCall("P7_JUDGE", "ruleId=" + judgment.getRuleId()
                + ", liability=" + judgment.getLiability());
        long t8 = System.currentTimeMillis();
        Rule hitRule = rules.stream()
                .filter(r -> Objects.equals(r.getRuleId(), judgment.getRuleId()))
                .findFirst().orElse(null);
        //代码守卫检查，先检查规则幻觉和判决一致性，再计算可信度评分，再根据分数处理判责结果
        JudgmentGuard.GuardReport guard =
                judgmentGuard.check(judgment, rules, diffList, evidence.channel());
        ConfidenceScorer.ConfidenceReport confidence =
                confidenceScorer.score(judgment, hitRule, diffList, retrievedRules, evidence.channel());
        guard = judgmentGuard.checkWithScore(judgment, guard, confidence);

        run.trace("P8_GUARD", null, t8,
                "needsReview=" + guard.needsReview() + ", issues=" + guard.issues());
        run.trace("P8_CONFIDENCE", null, t8,
                "score=" + String.format("%.2f", confidence.score()) + ", tier=" + confidence.tier()
                        + ", evidence=" + String.format("%.2f", confidence.evidenceScore())
                        + ", rule=" + String.format("%.2f", confidence.ruleScore())
                        + ", consistency=" + String.format("%.2f", confidence.consistencyScore())
                        + ", specialOverride=" + confidence.specialOverride()
                        + ", deductions=" + confidence.deductions());
        return run.finish(guard.needsReview() ? REVIEW_REQUIRED : JUDGED,
                userFacingResult(judgment, rules), judgment, confidence, guard);
    }

    static void alignDisputedFields(ExtractResult r) {
        List<String> fields = r.getDisputedFieldList();
        if (CollUtil.isEmpty(fields)) {
            return;
        }
        List<String> cleaned = fields.stream()
                .filter(StringUtils::hasText)
                .distinct()
                .limit(2)
                .toList();
        r.setDisputedFieldList(cleaned);
        r.setPromisedValueList(alignValues(r.getPromisedValueList(), cleaned.size()));
        r.setActualValueList(alignValues(r.getActualValueList(), cleaned.size()));
    }

    private static List<String> alignValues(List<String> values, int size) {
        List<String> aligned = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            aligned.add(values != null && i < values.size() ? values.get(i) : null);
        }
        return aligned;
    }

    /** 模型未生成展示文案时，使用已通过守卫校验的责任方和规则。 */
    static String userFacingResult(JudgmentResult judgment, List<Rule> rules) {
        if (StringUtils.hasText(judgment.getResult())) {
            return judgment.getResult();
        }
        String ruleName = rules.stream()
                .filter(r -> Objects.equals(r.getRuleId(), judgment.getRuleId()))
                .map(Rule::getName)
                .findFirst()
                .orElse("");
        return "我认为是" + judgment.getLiability().getDesc() + "。引用规则 "
                + judgment.getRuleId() + " " + ruleName + "。（结论仅供参考，如有异议请人工复核。）";
    }
}
