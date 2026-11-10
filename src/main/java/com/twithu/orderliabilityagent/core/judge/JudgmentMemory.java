package com.twithu.orderliabilityagent.core.judge;

import com.twithu.orderliabilityagent.custom.CustomJdbcChatMemoryRepository;
import org.springframework.ai.chat.memory.ChatMemory;
import org.springframework.ai.chat.memory.MessageWindowChatMemory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Map;

import static com.twithu.orderliabilityagent.custom.CustomJdbcChatMemoryRepository.MAX_MESSAGE;

@Component
public class JudgmentMemory {
    private final ChatMemory chatMemory;
    private final CustomJdbcChatMemoryRepository chatMemoryRepository;

    public JudgmentMemory(CustomJdbcChatMemoryRepository repository) {
        chatMemoryRepository = repository;
        chatMemory = MessageWindowChatMemory.builder()
                .chatMemoryRepository(repository).maxMessages(MAX_MESSAGE).build();
    }

    ChatMemory window() {
        return chatMemory;
    }

    /** 先归档已结案的上下文，再追加本轮消息，避免窗口重新带入旧消息。 */
    @Transactional(rollbackFor = Exception.class)
    public void rememberTurn(String chatId, String userPrompt, String assistantReply, boolean completed) {
        if (chatId == null || chatId.isBlank()
                || userPrompt == null || userPrompt.isBlank()
                || assistantReply == null || assistantReply.isBlank()) {
            return;
        }
        if (completed) {
            chatMemoryRepository.markActiveCompleted(chatId);
        }
        Map<String, Object> metadata = Map.of(CustomJdbcChatMemoryRepository.METADATA_COMPLETED, completed);
        List<Message> turn = List.of(
                UserMessage.builder().text(userPrompt).metadata(metadata).build(),
                AssistantMessage.builder().content(assistantReply).properties(metadata).build());
        chatMemory.add(chatId, turn);
    }
}
