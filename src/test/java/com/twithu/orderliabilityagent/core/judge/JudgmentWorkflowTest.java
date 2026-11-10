package com.twithu.orderliabilityagent.core.judge;

import com.twithu.orderliabilityagent.core.judge.evidence.OrderEvidenceRepository;
import com.twithu.orderliabilityagent.core.judge.evidence.OrderEvidenceTool;
import com.twithu.orderliabilityagent.core.judge.guard.ConfidenceScorer;
import com.twithu.orderliabilityagent.core.judge.guard.JudgmentGuard;
import com.twithu.orderliabilityagent.entity.Rule;
import com.twithu.orderliabilityagent.entity.RunTrace;
import com.twithu.orderliabilityagent.entity.Session;
import com.twithu.orderliabilityagent.mapper.RuleMapper;
import com.twithu.orderliabilityagent.model.dto.OrderEvidence;
import com.twithu.orderliabilityagent.model.dto.judge.JudgmentInput;
import com.twithu.orderliabilityagent.model.dto.judge.JudgmentOutput;
import com.twithu.orderliabilityagent.model.enums.Liability;
import com.twithu.orderliabilityagent.core.judge.rag.DocumentLoader;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.document.Document;
import org.springframework.core.io.ClassPathResource;

import java.util.ArrayDeque;
import java.util.List;
import java.util.Map;
import java.util.Queue;

import static com.twithu.orderliabilityagent.model.dto.judge.JudgmentOutput.Status.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class JudgmentWorkflowTest {
    private static final String PROMPT = "MT12345678 实际为大床";
    private static final String FACTS = """
            {"originalUserPrompt":"床型不符","dimension":"room","orderNO":"MT12345678",
             "channelName":"携程","supplierName":"供应商","hotelName":"酒店","hotelAddress":"地址",
             "phone":"123","disputedFieldList":["bed"],"promisedValue":["双床"],
             "actualValue":["大床"],"complaint":"床型不符"}
            """;
    private static final String DECISION = """
            {"ruleId":"R-02","liability":"CHANNEL_PRIMARY","secondaryLiability":"NONE",
             "reason":"渠道展示双床，供应商和我司均为大床。","result":"渠道主责 R-02",
             "evidenceCited":["bed"],"confidence":0.95}
            """;
    private final Queue<String> replies = new ArrayDeque<>();
    private final ChatMemory history = mock(ChatMemory.class);
    private final RuleRetrieval retrieval = mock(RuleRetrieval.class);
    private final RuleMapper rules = mock(RuleMapper.class);
    private final Map<String, String> source = Map.of("bed", "大床", "breakfast", "单早");
    private OrderEvidence evidence = new OrderEvidence("MT12345678", "携程", "供应商", source,
            Map.of("bed", "大床", "breakfast", "双早"), Map.of("bed", "双床", "breakfast", "双早"), Map.of());
    private JudgmentWorkflow workflow;

    @BeforeEach
    void setUp() {
        JudgmentMemory memory = mock(JudgmentMemory.class);
        when(memory.window()).thenReturn(history);
        DocumentLoader loader = mock(DocumentLoader.class);
        when(loader.loadResource(anyString())).thenAnswer(call ->
                new ClassPathResource(call.getArgument(0, String.class).substring("classpath:".length())));
        OrderEvidenceRepository repository = mock(OrderEvidenceRepository.class);
        when(repository.find("MT12345678")).thenAnswer(call -> evidence);
        ChatModel scripted = request -> new ChatResponse(
                List.of(new Generation(new AssistantMessage(replies.remove()))),
                ChatResponseMetadata.builder().model("scripted").usage(new DefaultUsage(4, 2)).build());
        var doc = new Document("床型", Map.of("rule_id", "R-02", "rerank_score", 0.95))
                .mutate().score(0.95).build();
        when(retrieval.retrieveRules(anyString(), anyString())).thenReturn(List.of(doc));
        Rule rule = Rule.builder().ruleId("R-02").name("床型").defaultLiability(Liability.CHANNEL_PRIMARY)
                .branchesJson("""
                        [{"when":{"firstBadHop":"CHANNEL"},"liability":"CHANNEL_PRIMARY"},
                         {"when":{"firstBadHop":"OURS"},"liability":"OURS_PRIMARY"}]
                        """).build();
        when(rules.selectList(any())).thenReturn(List.of(rule));
        workflow = new JudgmentWorkflow(memory, new JudgmentModel(scripted, loader), retrieval,
                new OrderEvidenceTool(repository), rules, new JudgmentGuard(), new ConfidenceScorer());
    }

    private JudgmentOutput execute(String... responses) {
        replies.addAll(List.of(responses));
        return workflow.execute(new JudgmentInput(PROMPT, "chat"));
    }

    @Test
    void noOrderDoesNotInvokeModel() {
        var output = workflow.execute(new JudgmentInput("实际大床", "chat"));
        assertEquals(NEED_INPUT, output.status());
        assertEquals(0, output.totalTokens());
        verifyNoInteractions(retrieval, rules);
    }

    @Test
    void missingActualValueAfterAlignment() {
        var output = execute(FACTS.replace("[\"bed\"]", "[\"bed\",\"bed\",\"breakfast\"]"));
        assertEquals(NEED_INPUT, output.status());
        assertTrue(output.response().contains("breakfast"));
        assertEquals(6, output.totalTokens());
        verifyNoInteractions(retrieval);
    }

    @Test
    void missingOrderEvidenceIsTimedEvenOnFailure() {
        evidence = null;
        var output = execute();
        assertEquals(FAILED, output.status());
        assertEquals("P4_EVIDENCE", output.traces().getFirst().getStep());
        assertNull(output.judgment());
    }

    @Test
    void noRuleNeedsReviewWithoutInventingJudgment() {
        when(retrieval.retrieveRules(anyString(), anyString())).thenReturn(List.of());
        var output = execute(FACTS, "床型");
        assertEquals(REVIEW_REQUIRED, output.status());
        assertNull(output.judgment());
        assertEquals(12, output.totalTokens());
        verifyNoInteractions(rules);
    }

    @Test
    void compressionAndSchemaRetryAreCountedOncePerCall() {
        when(history.get("chat")).thenReturn(List.of(new UserMessage("MT12345678")));
        var output = execute(PROMPT, "{\"disputedFieldList\":123}", FACTS, "床型", DECISION);
        assertEquals(JUDGED, output.status());
        assertEquals(List.of("P1_COMPRESS", "P2_EXTRACT", "P2_EXTRACT", "P6_REWRITE", "P7_JUDGE"),
                output.traces().stream().filter(RunTrace::isModelStep).map(RunTrace::getStep).toList());
        assertEquals(30, output.totalTokens());
        assertEquals("R-02", output.judgment().getRuleId());
        assertFalse(output.guard().needsReview());
        verify(history, never()).add(anyString(), anyList());
    }

    @Test
    void specialChannelRetainsOverride() {
        evidence = new OrderEvidence("MT12345678", "去哪儿", "供应商", source, source,
                Map.of("bed", "双床"), Map.of());
        var output = execute(FACTS, "床型", DECISION.replace("CHANNEL_PRIMARY", "OURS_PRIMARY")
                .replace("渠道主责", "我司主责"));
        assertEquals(JUDGED, output.status());
        assertTrue(output.confidence().specialOverride());
    }

    @Test
    void conflictingFieldsPreserveReviewAndLinkRepeatedJudgments() {
        var output = execute(FACTS.replace("[\"bed\"]", "[\"bed\",\"breakfast\"]")
                .replace("[\"大床\"]", "[\"大床\",\"单早\"]"), "床型", DECISION);
        assertEquals(REVIEW_REQUIRED, output.status());
        assertEquals("CHANNEL", output.differences().getFirst().firstBadHop());
        assertEquals("OURS", output.differences().getLast().firstBadHop());
        var turn = Session.builder().id(1L).userId(2L).chatId("chat").build();
        var message = JudgmentTask.finish(turn, output, 10);
        assertTrue(message.isSuccess());
        assertFalse(message.isJudged());
        assertEquals(output.judgment().getReason(), message.getReason());
        var root = RunTrace.builder().id(11L).sessionId(1L).step("JUDGMENT_RUN")
                .detail(message.getTaskSummary()).build();
        var task = JudgmentTask.fromRoot(root);
        assertEquals(output.guard().issues(), task.review().issues());
        assertEquals(11L, task.step(root, RunTrace.builder().id(12L).sessionId(1L).build()).parentStepId());
        turn.setId(2L);
        var next = JudgmentTask.fromRoot(RunTrace.builder()
                .detail(JudgmentTask.finish(turn, output, 10).getTaskSummary()).build());
        assertFalse(task.dispute().closed());
        assertEquals(task.dispute().caseId(), next.dispute().caseId());
        assertNotEquals(task.run(), next.run());
    }

    @Test
    void modelFailureKeepsUsageWithoutPartialJudgment() {
        var output = execute(FACTS, "床型", "{}");
        assertEquals(FAILED, output.status());
        assertNull(output.judgment());
        assertNull(output.confidence());
        assertEquals(18, output.totalTokens());
        assertEquals("P7_JUDGE", output.traces().getLast().getStep());
    }

    @Test
    void incompleteSnapshotTriggersGuardReview() {
        evidence = new OrderEvidence("MT12345678", "携程", "供应商", null, source, source, Map.of());
        var output = execute(FACTS, "床型", DECISION);
        assertEquals(REVIEW_REQUIRED, output.status());
        assertTrue(output.guard().needsReview());
        assertEquals("EVIDENCE_GAP", output.differences().getFirst().firstBadHop());
    }
}
