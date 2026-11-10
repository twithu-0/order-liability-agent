package com.twithu.orderliabilityagent.service.impl;

import cn.hutool.core.util.RandomUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.twithu.orderliabilityagent.common.BaseResponse;
import com.twithu.orderliabilityagent.common.exception.ErrorCode;
import com.twithu.orderliabilityagent.common.exception.ThrowUtil;
import com.twithu.orderliabilityagent.core.judge.LiabilityAgent;
import com.twithu.orderliabilityagent.core.judge.LiabilityOrchestrator;
import com.twithu.orderliabilityagent.entity.ChatMemory;
import com.twithu.orderliabilityagent.entity.RunTrace;
import com.twithu.orderliabilityagent.entity.Session;
import com.twithu.orderliabilityagent.entity.User;
import com.twithu.orderliabilityagent.mapper.ChatMemoryMapper;
import com.twithu.orderliabilityagent.mapper.SessionMapper;
import com.twithu.orderliabilityagent.model.dto.ChatSendRequest;
import com.twithu.orderliabilityagent.model.vo.ChatMessageVO;
import com.twithu.orderliabilityagent.model.vo.ChatVO;
import com.twithu.orderliabilityagent.service.ChatService;
import com.twithu.orderliabilityagent.service.SessionFacade;
import com.twithu.orderliabilityagent.service.UserService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** t_session 按 chatId 组合为展示历史，模型的活跃记忆由独立仓储维护。 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ChatServiceImpl implements ChatService {

    private static final String DEFAULT_TITLE = "新对话";
    private static final int TITLE_MAX_LEN = 20;
    private static final int CHUNK_SIZE = 12;
    private static final Duration PRESENT_TIMEOUT = Duration.ofSeconds(60);
    private static final Pattern RULE_ID_PATTERN = Pattern.compile("[A-Z]-\\d{2}");

    private final SessionMapper sessionMapper;
    private final ChatMemoryMapper chatMemoryMapper;
    private final UserService userService;
    private final SessionFacade sessionFacade;
    private final LiabilityOrchestrator orchestrator;
    private final LiabilityAgent agent;

    @Override
    public ChatVO createChat() {
        User user = userService.getLoginUser();
        String chatId = "chat_" + RandomUtil.randomString(4) + "_" + user.getId();
        return ChatVO.builder()
                .chatId(chatId)
                .title(DEFAULT_TITLE)
                .build();
    }

    @Override
    public List<ChatVO> listChats() {
        User user = userService.getLoginUser();
        List<Session> sessions = sessionMapper.selectList(new LambdaQueryWrapper<Session>()
                .eq(Session::getUserId, user.getId())
                .isNotNull(Session::getChatId)
                .orderByAsc(Session::getId));

        // 按 chatId 分组（保持首次出现顺序），每组首条 content 生成标题、末条时间作为最近活跃时间
        Map<String, List<Session>> grouped = new LinkedHashMap<>();
        for (Session session : sessions) {
            grouped.computeIfAbsent(session.getChatId(), k -> new ArrayList<>()).add(session);
        }
        List<ChatVO> chats = new ArrayList<>(grouped.size());
        for (Map.Entry<String, List<Session>> entry : grouped.entrySet()) {
            List<Session> rounds = entry.getValue();
            Session first = rounds.get(0);
            Session last = rounds.get(rounds.size() - 1);
            chats.add(ChatVO.builder()
                    .chatId(entry.getKey())
                    .title(deriveTitle(first.getContent()))
                    .createTime(first.getCreateTime())
                    .updateTime(last.getUpdateTime() != null ? last.getUpdateTime() : last.getCreateTime())
                    .build());
        }
        // 最近活跃的对话排最前
        chats.sort((a, b) -> {
            LocalDateTime ta = a.getUpdateTime() != null ? a.getUpdateTime() : a.getCreateTime();
            LocalDateTime tb = b.getUpdateTime() != null ? b.getUpdateTime() : b.getCreateTime();
            if (ta == null || tb == null) {
                return 0;
            }
            return tb.compareTo(ta);
        });
        return chats;
    }

    @Override
    public List<ChatMessageVO> history(String chatId) {
        User user = userService.getLoginUser();
        assertOwnership(chatId, user.getId());
        List<Session> rounds = sessionMapper.selectList(new LambdaQueryWrapper<Session>()
                .eq(Session::getChatId, chatId)
                .eq(Session::getUserId, user.getId())
                .orderByAsc(Session::getId));
        List<ChatMessageVO> messages = new ArrayList<>(rounds.size() * 2);
        for (Session round : rounds) {
            messages.add(ChatMessageVO.builder()
                    .role("USER")
                    .content(round.getContent())
                    .createTime(round.getCreateTime())
                    .build());
            // 失败/历史数据可能没有 result，只渲染用户消息，避免空气泡
            if (StringUtils.hasText(round.getResult())) {
                messages.add(ChatMessageVO.builder()
                        .role("ASSISTANT")
                        .content(round.getResult())
                        .createTime(round.getUpdateTime() != null ? round.getUpdateTime() : round.getCreateTime())
                        .build());
            }
        }
        return messages;
    }

    private String checkedChatId(ChatSendRequest request) {
        User user = userService.getLoginUser();
        String chatId = request.getChatId();
        if (sessionMapper.selectCount(new LambdaQueryWrapper<Session>().eq(Session::getChatId, chatId)) > 0) {
            assertOwnership(chatId, user.getId());
        }
        return chatId;
    }

    @Override
    public BaseResponse<String> send(ChatSendRequest request) {
        return orchestrator.execute(request.getMessage(), checkedChatId(request));
    }

    @Override
    public Flux<ServerSentEvent<String>> streamSend(ChatSendRequest request) {
        // 登录上下文仅在请求线程有效，流式部分只负责展示已提交的结果。
        String chatId = checkedChatId(request);
        Session session = orchestrator.executeTurn(request.getMessage(), chatId);
        String original = session.getResult();
        if (!StringUtils.hasText(session.getReason())) {
            return chunkStream(original);
        }
        return presentStream(request.getMessage(), original, session);
    }

    @Override
    // 双表同事务（A3）：t_session 与 t_chat_memory 要么都删要么都不删，第二张表失败时第一张回滚
    @Transactional(rollbackFor = Exception.class)
    public boolean deleteChat(String chatId) {
        User user = userService.getLoginUser();
        assertOwnership(chatId, user.getId());
        sessionMapper.delete(new LambdaQueryWrapper<Session>()
                .eq(Session::getChatId, chatId)
                .eq(Session::getUserId, user.getId()));
        // 同步清理 LLM 记忆，避免残留上下文。注意：不走 ChatMemoryRepository.deleteByConversationId，
        // 那里为保持记忆追加契约刻意空实现；这里是业务级删除，直接清表
        chatMemoryMapper.delete(new LambdaQueryWrapper<ChatMemory>()
                .eq(ChatMemory::getChatId, chatId));
        log.info("删除对话：userId={}, chatId={}", user.getId(), chatId);
        return true;
    }

    private Flux<ServerSentEvent<String>> presentStream(String userPrompt, String original, Session session) {
        return Flux.defer(() -> {
            StringBuilder aggregated = new StringBuilder();
            AtomicReference<Usage> usage = new AtomicReference<>();
            AtomicReference<String> model = new AtomicReference<>("ollama");
            long start = System.currentTimeMillis();
            Flux<ServerSentEvent<String>> deltas = Flux.defer(() ->
                            agent.streamOutput(userPrompt, original, session.getReason()))
                    .doOnNext(cr -> captureUsage(cr, usage, model))
                    .mapNotNull(cr -> cr.getResult() == null || cr.getResult().getOutput() == null
                            ? null : cr.getResult().getOutput().getText())
                    .filter(StringUtils::hasText)
                    .doOnNext(aggregated::append)
                    .map(text -> sse("delta", text));

            return deltas.timeout(PRESENT_TIMEOUT)
                    .doOnCancel(() -> savePresentation(session, model.get(), usage.get(), start, "取消", null))
                    .concatWith(Flux.defer(() -> {
                        String presented = aggregated.toString();
                        String result = presentGuard(original, presented);
                        savePresentation(session, model.get(), usage.get(), start,
                                "guardReplaced=" + !result.equals(presented), result);
                        return Flux.just(sse("done", result));
                    }))
                    .onErrorResume(e -> {
                        log.warn("流式表达失败，回退原结论，sessionId={}", session.getId(), e);
                        savePresentation(session, model.get(), usage.get(), start, "失败", null);
                        return Flux.just(sse("done", original));
                    });
        });
    }

    /** 固定话术切片流式：不走 LLM，纯代码模拟打字机效果 */
    private Flux<ServerSentEvent<String>> chunkStream(String text) {
        return Flux.fromIterable(splitChunks(text, CHUNK_SIZE))
                .delayElements(Duration.ofMillis(20))
                .map(chunk -> sse("delta", chunk))
                .concatWith(Flux.just(sse("done", text)));
    }

    /** 流式 chunk 中捕获 usage 与 model：usage 通常只在末 chunk 非零，取最后一个有效值 */
    private void captureUsage(ChatResponse cr, AtomicReference<Usage> usageRef, AtomicReference<String> modelRef) {
        if (cr == null || cr.getMetadata() == null) {
            return;
        }
        Usage usage = cr.getMetadata().getUsage();
        if (usage != null && (positive(usage.getTotalTokens())
                || positive(usage.getPromptTokens()) || positive(usage.getCompletionTokens()))) {
            usageRef.set(usage);
        }
        if (StringUtils.hasText(cr.getMetadata().getModel())) {
            modelRef.set(cr.getMetadata().getModel());
        }
    }

    private static boolean positive(Integer tokens) {
        return tokens != null && tokens > 0;
    }

    private void savePresentation(Session session, String model, Usage usage, long start,
                                  String detail, String result) {
        RunTrace trace = RunTrace.modelTrace("P9_PRESENT", model, usage, start, detail);
        trace.setSessionId(session.getId());
        try {
            sessionFacade.finishPresentation(trace, result);
        } catch (RuntimeException e) {
            log.error("流式展示保存失败，保留已提交的判责，sessionId={}", session.getId(), e);
        }
    }

    private static ServerSentEvent<String> sse(String event, String data) {
        return ServerSentEvent.<String>builder().event(event).data(data).build();
    }

    /**
     * 流式表达守卫：润色不得丢规则编号。原结论含规则编号而润色结果缺失时，整体替换回原结论。
     * 包级可见供单测。
     */
    static String presentGuard(String original, String presented) {
        if (!StringUtils.hasText(presented)) {
            return original;
        }
        Matcher matcher = RULE_ID_PATTERN.matcher(original);
        if (matcher.find() && !presented.contains(matcher.group())) {
            return original;
        }
        return presented;
    }

    /** 按固定字符数切片，包级可见供单测 */
    static List<String> splitChunks(String text, int size) {
        List<String> chunks = new ArrayList<>();
        if (!StringUtils.hasText(text)) {
            return chunks;
        }
        for (int i = 0; i < text.length(); i += size) {
            chunks.add(text.substring(i, Math.min(text.length(), i + size)));
        }
        return chunks;
    }

    /**
     * 归属校验：chatId 下必须存在当前用户的记录，否则视为不存在（不暴露他人对话是否存在）。
     */
    private void assertOwnership(String chatId, Long userId) {
        ThrowUtil.throwIf(!StringUtils.hasText(chatId), ErrorCode.PARAMS_ERROR, "chatId 不能为空");
        long mine = sessionMapper.selectCount(new LambdaQueryWrapper<Session>()
                .eq(Session::getChatId, chatId)
                .eq(Session::getUserId, userId));
        ThrowUtil.throwIf(mine == 0, ErrorCode.NOT_FOUND_ERROR, "对话不存在或已删除");
    }

    /**
     * 由首条用户消息生成对话标题：压缩空白、截取前 20 字。包级可见供单测。
     */
    static String deriveTitle(String content) {
        if (!StringUtils.hasText(content)) {
            return DEFAULT_TITLE;
        }
        String normalized = content.strip().replaceAll("\\s+", " ");
        return normalized.length() <= TITLE_MAX_LEN
                ? normalized
                : normalized.substring(0, TITLE_MAX_LEN) + "...";
    }
}
