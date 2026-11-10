package com.twithu.orderliabilityagent.core.judge;

import com.twithu.orderliabilityagent.advisor.TokenUsageAdvisor;
import com.twithu.orderliabilityagent.entity.Rule;
import com.twithu.orderliabilityagent.model.dto.ExtractResult;
import com.twithu.orderliabilityagent.model.dto.FieldDiff;
import com.twithu.orderliabilityagent.model.dto.JudgmentResult;
import com.twithu.orderliabilityagent.model.dto.PreprocessResult;
import com.twithu.orderliabilityagent.core.judge.rag.AdvisorFactory;
import com.twithu.orderliabilityagent.core.judge.rag.DocumentLoader;
import com.twithu.orderliabilityagent.advisor.LoggerAdvisor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ResponseEntity;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.rag.Query;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.stream.Collectors;

@Component
public class JudgmentModel {
    private final ChatModel deepSeekChatModel;
    private final DocumentLoader documentLoader;

    public JudgmentModel(ChatModel deepSeekChatModel, DocumentLoader documentLoader) {
        this.deepSeekChatModel = deepSeekChatModel;
        this.documentLoader = documentLoader;
    }

    // 判责中间结果不进入对话记忆。每次实际调用由本轮的模型装饰器计量。
    private ChatClient client(JudgmentRun run, String step) {
        return ChatClient.builder(run.meter(deepSeekChatModel, step))
                .defaultAdvisors(new LoggerAdvisor(), new TokenUsageAdvisor()).build();
    }

    public String compress(JudgmentRun run, String prompt, List<Message> history) {
        Query query = Query.builder().text(prompt).history(history).build();
        return AdvisorFactory.createCompressionTransformer(run.meter(deepSeekChatModel, "P1_COMPRESS"))
                .transform(query).text();
    }

    public String rewrite(JudgmentRun run, String prompt) {
        return AdvisorFactory.createRewriteTransformer(run.meter(deepSeekChatModel, "P6_REWRITE"))
                .transform(new Query(prompt)).text();
    }

    private final String judgeTemplate = """
            supplier: {supplier}
            channel: {channel}
            complaint: {complaint}
            diffList: {diffList}
            rules:
            {rules}
            """;

    ResponseEntity<ChatResponse, JudgmentResult> judge(
            JudgmentRun run, String supplier, String channel, String complaint,
            List<FieldDiff> diffList, List<Rule> rules) {
        ObjectMapper objectMapper = new ObjectMapper();
        String diffJsonStr = objectMapper.writeValueAsString(diffList);
        String complaintJsonStr = objectMapper.writeValueAsString(complaint);
        String ruleText = rules.stream()
                .map(r -> r.getRuleId() + " " + r.getName() + "\n" + r.getContentMd()
                        + "\n分支裁决: " + r.getBranchesJson())
                .collect(Collectors.joining("\n---\n"));
        // 判责自包含（事实+diff+规则全文），不需要历史；无记忆 client 避免规则全文进记忆
        return client(run, "P7_JUDGE").prompt()
                .system(documentLoader.loadResource("classpath:prompt/judgePrompt.txt"))
                .user(promptUserSpec -> promptUserSpec.text(judgeTemplate)
                        .param("supplier", supplier)
                        .param("channel", channel)
                        .param("complaint", complaintJsonStr)
                        .param("diffList", diffJsonStr)
                        .param("rules", ruleText))
                .call()
                .responseEntity(JudgmentResult.class, spec -> spec.validateSchema());
    }

    private final String template = """
            originalUserPrompt:{userPrompt}.
            Identified attributes from the originalUserPrompt:
            orderNo:{orderNo},channelName:{customerName},supplierName:{supplierName}.
            """;

    ResponseEntity<ChatResponse, ExtractResult> extract(JudgmentRun run, PreprocessResult preprocessResult) {
        // 多轮上下文已由压缩器合并进 normalizedInput，无需 Advisor 注入历史
        return client(run, "P2_EXTRACT").prompt()
                .system(documentLoader.loadResource("classpath:prompt/extractPrompt.txt"))
                .user(promptUserSpec -> promptUserSpec.text(template)
                        .param("userPrompt", preprocessResult.getNormalizedInput())
                        .param("orderNo", preprocessResult.getOrderNoHint())
                )
                .call()
                .responseEntity(ExtractResult.class, spec -> spec.validateSchema().useProviderStructuredOutput());
    }
}
