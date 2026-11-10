package com.twithu.orderliabilityagent.core.judge;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.twithu.orderliabilityagent.advisor.TokenUsageAdvisor;
import com.twithu.orderliabilityagent.core.judge.rag.AdvisorFactory;
import com.twithu.orderliabilityagent.advisor.LoggerAdvisor;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.advisor.MessageChatMemoryAdvisor;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.vectorstore.pgvector.PgVectorStore;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

/** 普通聊天由 Spring AI 管理记忆，判责只在轮次提交时追加一次。 */
@Component
public class LiabilityAgent {
    private final ChatClient chatClient;
    private final PgVectorStore pgVectorStore;
    private final JudgmentMemory memory;
    private final ChatClient outputChatClient;

    public LiabilityAgent(ChatModel deepSeekChatModel, PgVectorStore pgVectorStore,
                          JudgmentMemory memory, ChatModel ollamaChatModel) {
        this.pgVectorStore = pgVectorStore;
        this.memory = memory;
        chatClient = ChatClient.builder(deepSeekChatModel)
                .defaultAdvisors(MessageChatMemoryAdvisor.builder(memory.window()).build(),
                        new LoggerAdvisor(), new TokenUsageAdvisor())
                .build();
        outputChatClient = ChatClient.builder(ollamaChatModel)
                .defaultAdvisors(new LoggerAdvisor(), new TokenUsageAdvisor()).build();
    }

    public void rememberTurn(String chatId, String userPrompt, String reply, boolean completed) {
        memory.rememberTurn(chatId, userPrompt, reply, completed);
    }

    private final String presentTemplate = """
            你是酒店客服判责助手。下面的判责结论已经过证据比对和规则守卫校验，请把它改写成面向客人的回复。
            要求：
            - 不得改变责任方、规则编号和结论语义，只润色措辞
            - 语气专业、有同理心、简洁，不超过 200 字
            - 保留规则编号引用，结尾原样附上固定提示语"（结论仅供参考，如有异议请人工复核。）"
            - 直接输出回复正文，不要 JSON、不要标题、不要解释你在做什么
            - 必须把结论放在回复开头，例如“我认为是渠道责任，经核查...”、“目前我无法确定责任方，经核查...”

            用户原始问题：{userPrompt}
            判责结论：{result}
            判责依据：{reason}
            """;

    public Flux<ChatResponse> streamOutput(String userPrompt, String result, String reason) {
        return outputChatClient.prompt()
                .user(promptUserSpec -> promptUserSpec.text(presentTemplate)
                        .param("userPrompt", userPrompt)
                        .param("result", result)
                        .param("reason", reason == null ? "" : reason))
                .stream()
                .chatResponse();
    }

    public String chatWithRag(String userPrompt, String chatId, String dimension) {
        return chatClient.prompt()
                .advisors(advisor -> advisor.param(ChatMemory.CONVERSATION_ID, chatId))
                .advisors(AdvisorFactory.createRetrievalAdvisor(pgVectorStore, dimension))
                .system("从已有的知识文档返回最相关的文档内容")
                .user(userPrompt)
                .call()
                .content();
    }

    public String chat(String prompt, String chatId) {
        String res = chatClient.prompt(prompt)
                .advisors(advisor -> advisor.param(ChatMemory.CONVERSATION_ID, chatId))
                .call()
                .content();
        System.out.println(res);
        return res;
    }

    /**
     * 抽取用户输入的关键信息
     */
    public void chatOutputStructure(String prompt, String chatId) {
        Action res = chatClient.prompt(prompt)
                .advisors(advisor -> advisor.param(ChatMemory.CONVERSATION_ID, chatId))
                .system("你需要从用户输入中抽取关键信息，并用结构化json输出。当相关信息不存在时，设置为null返回，不要自己编造数据")
                .call()
                .entity(Action.class);
        System.out.println(res);
    }

    record Action(@JsonProperty("时间") String AAA, @JsonProperty("地点") String BBB) {
    }
}
