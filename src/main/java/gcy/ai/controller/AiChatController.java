package gcy.ai.controller;

import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.store.memory.chat.ChatMemoryStore;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import gcy.ai.aiservice.FurnitureAiService;
import gcy.system.entity.dto.Result;
import gcy.system.entity.dto.UserDTO;
import gcy.system.utils.UserHolder;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static gcy.system.utils.RedisConstants.AI_CHAT_MEMORY_KEY;

/**
 * AI聊天控制器，处理用户与AI助手的对话交互。
 * <p>
 * 提供基于SSE（Server-Sent Events）的流式聊天接口，支持多轮对话上下文管理。
 * 每次对话通过 conversationId 标识，首次请求自动生成会话ID并通过元事件返回给客户端。
 * </p>
 *
 * @author 郭名城
 * @date 2026-07-30
 */
@Tag(name = "AI聊天", description = "AI聊天相关接口")
@Slf4j
@RestController
@RequiredArgsConstructor
@RequestMapping("/ai")
public class AiChatController {

    private final FurnitureAiService furnitureAiService;

    /**
     * 会话记忆存储，用于流式聊天失败重试前回滚已写入的用户消息。
     */
    private final ChatMemoryStore chatMemoryStore;

    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * AI流式聊天接口，以SSE格式实时推送AI回复内容。
     * <p>
     * 客户端发送用户消息后，服务端通过SSE流逐步返回AI生成的回复文本。
     * 若请求中未携带 conversationId，则自动创建新会话并通过 meta 事件返回会话ID；
     * 若携带已有 conversationId，则基于历史对话上下文继续交互。
     * </p>
     *
     * @param request 聊天请求体，包含用户消息内容和可选的会话ID
     * @return SSE格式的响应流，包含meta事件（新会话时）、content事件（AI回复片段）、
     * [DONE]结束标记以及异常时的error事件
     */
    @Operation(summary = "AI流式聊天")
    @PostMapping(value = "/chat/stream", produces = "text/event-stream;charset=utf-8")
    public Flux<String> chatStream(@Parameter(description = "请求体") @Valid @RequestBody ChatRequest request) {
        String message = request.getMessage();
        if (message == null || message.trim().isEmpty()) {
            return Flux.just(errorJson("消息内容不能为空"));
        }
        UserDTO user = UserHolder.getUser();
        Long userId = (user != null) ? user.getId() : 0L;
        String conversationId = request.getConversationId();
        boolean isNew = false;
        if (conversationId == null || conversationId.isEmpty()) {
            conversationId = UUID.randomUUID().toString().replace("-", "");
            isNew = true;
        }
        String memoryId = AI_CHAT_MEMORY_KEY + userId + ":" + conversationId;
        log.debug("AI chat: userId={}, conversationId={}, isNew={}, message={}",
                userId, conversationId, isNew, message);
        Flux<String> metaEvent = isNew
                ? Flux.just(metaJson(conversationId))
                : Flux.empty();
        // 直接传递用户原始提问，避免往 UserMessage 拼接收藏列表导致记忆膨胀与 RAG 检索向量被稀释；
        // 模型需要参考用户收藏时，按需调用 FurnitureTools.queryUserFavorites(@ToolMemoryId) 即可。
        // 记录本次是否已经向客户端吐出过内容。中途失败时重发会造成内容重复、
        // token 翻倍、工具被重复执行，因此只在「尚未输出任何内容」的连接建立阶段才重试。
        AtomicBoolean emitted = new AtomicBoolean(false);
        Flux<String> chatStream = furnitureAiService.streamChat(memoryId, message)
                .map(s -> {
                    emitted.set(true);
                    return contentJson(s);
                })
                .concatWith(Flux.just("[DONE]"))
                .onErrorResume(e -> {
                    if (emitted.get()) {
                        log.error("AI聊天流式中途失败，已输出内容，不再重试以免重复: {}", e.getMessage());
                        return Flux.just(errorJson("AI客服响应中断，请稍后再试"));
                    }
                    // 首次失败多为冷启动（模型唤醒/连接重建），此时尚未输出任何内容，
                    // 重试一次用户无感知。但必须先回滚本轮已写入记忆的消息，否则会污染
                    // 后续多轮对话上下文。
                    log.error("AI聊天连接阶段失败，回滚本轮记忆后重试一次（冷启动唤醒）: {}", e.getMessage(), e);
                    rollbackFailedTurn(memoryId);
                    return furnitureAiService.streamChat(memoryId, message)
                            .map(this::contentJson)
                            .concatWith(Flux.just("[DONE]"))
                            .onErrorResume(e2 -> {
                                log.error("AI自动重试仍失败: {}", e2.getMessage(), e2);
                                return Flux.just(errorJson("AI客服暂时无法响应，请稍后再试"));
                            });
                });
        return Flux.concat(metaEvent, chatStream);
    }

    /**
     * 删除指定会话的记忆。
     * <p>
     * 会话记录本身存在前端 localStorage，这里清理的是 Redis 里的模型上下文。
     * memoryId 必须用当前登录用户的 userId 现拼：若直接接受前端传来的完整 key，
     * 用户就能构造别人的 key 删掉别人的会话。
     *
     * @param conversationId 会话ID
     * @return 删除结果
     */
    @Operation(summary = "删除AI会话记忆")
    @DeleteMapping("/chat/{conversationId}")
    public Result deleteConversation(
            @Parameter(description = "会话ID") @PathVariable String conversationId) {
        UserDTO user = UserHolder.getUser();
        Long userId = (user != null) ? user.getId() : 0L;
        String memoryId = AI_CHAT_MEMORY_KEY + userId + ":" + conversationId;
        chatMemoryStore.deleteMessages(memoryId);
        log.info("已清理会话记忆: userId={}, conversationId={}", userId, conversationId);
        return Result.okMsg("已删除");
    }

    /**
     * 回滚失败轮次写入会话记忆的消息，供流式聊天失败重试前调用。
     * <p>
     * 流式调用在进入时就把用户消息写进了会话记忆；如果模型已经返回工具调用，
     * LangChain4j 还会在真正执行工具之前先把 AiMessage 写进记忆。失败时记忆末尾
     * 可能是：UserMessage、UserMessage + AiMessage(toolCalls)，或再加上若干条
     * ToolExecutionResultMessage（前面的工具成功、后面的失败）。只删最后一条
     * UserMessage 会留下没有对应 tool result 的悬空 tool_call，重试时同一条用户
     * 消息还会再追加一次，导致后续请求携带非法历史。这里把本轮的半截消息整体退回。
     *
     * @param memoryId 会话记忆ID
     */
    private void rollbackFailedTurn(String memoryId) {
        try {
            List<ChatMessage> messages = chatMemoryStore.getMessages(memoryId);
            if (messages == null || messages.isEmpty()) {
                return;
            }
            List<ChatMessage> remaining = new ArrayList<>(messages);
            int removed = 0;
            // 先移除本轮已执行成功、但整轮最终失败的工具结果
            while (!remaining.isEmpty()
                    && remaining.get(remaining.size() - 1) instanceof ToolExecutionResultMessage) {
                remaining.remove(remaining.size() - 1);
                removed++;
            }
            // 再移除带工具调用、但没有完整 tool result 的 AiMessage
            while (!remaining.isEmpty()
                    && remaining.get(remaining.size() - 1) instanceof AiMessage ai
                    && ai.hasToolExecutionRequests()) {
                remaining.remove(remaining.size() - 1);
                removed++;
            }
            // 最后移除本轮追加的用户消息
            if (!remaining.isEmpty()
                    && remaining.get(remaining.size() - 1) instanceof UserMessage) {
                remaining.remove(remaining.size() - 1);
                removed++;
            }
            if (removed > 0) {
                chatMemoryStore.updateMessages(memoryId, remaining);
                log.info("已回滚失败轮次的会话记忆: memoryId={}, 移除 {} 条, 剩余 {} 条",
                        memoryId, removed, remaining.size());
            }
        } catch (Exception e) {
            // 回滚失败不应阻断重试，记录日志即可
            log.warn("回滚失败轮次的会话记忆失败: memoryId={}", memoryId, e);
        }
    }

    /**
     * 构建元信息JSON，用于在新建会话时通知客户端会话ID。
     *
     * @param conversationId 新生成的会话唯一标识
     * @return 包含 type 为 "meta" 和 conversationId 的JSON字符串
     */
    private String metaJson(String conversationId) {
        try {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("type", "meta");
            node.put("conversationId", conversationId);
            return objectMapper.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            return "{\"type\":\"meta\"}";
        }
    }

    /**
     * 构建AI回复内容的JSON，用于封装单个流式文本片段。
     *
     * @param content AI生成的文本片段内容
     * @return 包含 content 字段的JSON字符串
     */
    private String contentJson(String content) {
        try {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("content", content);
            return objectMapper.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            return "{\"content\":\"\"}";
        }
    }

    /**
     * 构建错误信息JSON，用于向前端返回异常提示。
     *
     * @param errorMsg 错误描述信息
     * @return 包含 error 字段的JSON字符串
     */
    private String errorJson(String errorMsg) {
        try {
            ObjectNode node = objectMapper.createObjectNode();
            node.put("error", errorMsg);
            return objectMapper.writeValueAsString(node);
        } catch (JsonProcessingException e) {
            return "{\"error\":\"序列化异常\"}";
        }
    }

    /**
     * AI聊天请求数据传输对象，封装前端发送的聊天请求参数。
     *
     * @author 郭名城
     * @date 2026-07-30
     */
    @Data
    public static class ChatRequest {
        /**
         * 用户输入的消息内容
         */
        @NotBlank(message = "消息内容不能为空")
        private String message;
        /**
         * 会话唯一标识，首次请求时可为空，服务端将自动生成
         */
        private String conversationId;
    }

}
