package gcy.ai.task;

import gcy.ai.aiservice.PingAiService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;

/**
 * AI服务保活调度器（可通过 {@code ai.keep-alive.enabled} 开关与 {@code ai.keep-alive.interval-ms} 控制间隔）。
 * <p>
 * 定期向大模型发送轻量心跳请求，保持模型实例热态与本地HTTP连接池复用，
 * 消除长时间空闲后首次对话失败的冷启动问题。
 * 心跳走独立的 {@link PingAiService}：不写会话记忆、不做 RAG 检索。
 * </p>
 *
 * @author 郭名城
 * @date 2026-09-24
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "ai.keep-alive", name = "enabled", havingValue = "true", matchIfMissing = true)
public class AiKeepAliveScheduler {

    private final PingAiService pingAiService;

    /**
     * 按配置间隔发送轻量心跳（默认 30 分钟，平衡冷启动防护与 token 成本）。
     */
    @Scheduled(fixedDelayString = "${ai.keep-alive.interval-ms:1800000}", initialDelay = 90_000)
    public void heartbeat() {
        try {
            List<String> parts = pingAiService
                    .ping("ping")
                    .collectList()
                    .block(Duration.ofSeconds(30));
            log.info("AI保活心跳成功: {}", String.join("", parts));
        } catch (Exception e) {
            log.warn("AI保活心跳失败（下次调度将继续尝试）: {}", e.getMessage());
        }
    }
}
