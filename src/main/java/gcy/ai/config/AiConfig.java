package gcy.ai.config;

import dev.langchain4j.community.store.embedding.redis.RedisEmbeddingStore;
import dev.langchain4j.data.document.Document;
import dev.langchain4j.data.document.DocumentSplitter;
import dev.langchain4j.data.document.Metadata;
import dev.langchain4j.data.document.splitter.DocumentSplitters;
import dev.langchain4j.data.segment.TextSegment;
import dev.langchain4j.memory.chat.ChatMemoryProvider;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.model.embedding.EmbeddingModel;
import dev.langchain4j.rag.content.retriever.ContentRetriever;
import dev.langchain4j.rag.content.retriever.EmbeddingStoreContentRetriever;
import dev.langchain4j.store.embedding.EmbeddingStore;
import dev.langchain4j.store.embedding.EmbeddingStoreIngestor;
import dev.langchain4j.store.memory.chat.ChatMemoryStore;
import gcy.ai.model.SanitizingStreamingChatModel;
import gcy.ai.util.ToolArgumentSanitizer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;

import static gcy.system.utils.RedisConstants.EMBEDDING_INGESTED_KEY;
import static gcy.system.utils.RedisConstants.EMBEDDING_WILDCARD_KEY;

/**
 * AI聊天功能配置类。
 * <p>
 * 配置 LangChain4j 的聊天记忆、向量存储、RAG内容检索等组件。
 * 使用 Redis 作为聊天记忆和向量嵌入的持久化存储。
 * </p>
 * <p>
 * RAG 知识库与 Tool Calling 分工策略：
 * - Tool Calling 负责产品数据（商品、库存、价格）查询，始终从数据库实时获取最新数据
 * - RAG 知识库负责静态政策/FAQ（如退换货规则、配送说明、系统功能简介），启动时从 classpath:content 目录加载
 * - 通过文档内容 SHA-256 哈希控制增量刷新：内容未变直接复用向量，修改文档重启即自动清旧重摄入
 * - 直接使用 Spring Resource 读取 Markdown/TXT，避免引入重型的 {@code langchain4j-easy-rag}（含未使用的 ONNX/Tika）
 * </p>
 *
 * @author 郭名城
 * @date 2026-07-30
 */
@Slf4j
@Configuration
@RequiredArgsConstructor
public class AiConfig {

    /**
     * 向量Embedding数据有效期，30天
     */
    private static final Duration EMBEDDING_TTL = Duration.ofDays(30);

    /**
     * 「已摄入」哈希标记 key 的有效期，25天，刻意短于向量本身的 30 天。
     * <p>
     * 标记先过期可确保到期前自动重刷，避免标记仍在而向量已过期导致静默退化成空知识库。
     * </p>
     */
    private static final Duration EMBEDDING_MARK_TTL = Duration.ofDays(25);

    private final ChatMemoryStore redisChatMemoryStore;

    private final RedisEmbeddingStore redisEmbeddingStore;

    private final StringRedisTemplate stringRedisTemplate;

    /**
     * 创建聊天记忆提供者（每个会话保留最近 40 条消息的上下文窗口）。
     */
    @Bean
    public ChatMemoryProvider chatMemoryProvider() {
        return memoryId -> MessageWindowChatMemory.builder()
                .id(memoryId)
                .chatMemoryStore(redisChatMemoryStore)
                // 40 条窗口可覆盖多轮套装规划与修正（单次规划约消耗 4~6 条消息）
                .maxMessages(40)
                .build();
    }

    /**
     * 创建会清洗工具调用参数的流式模型装饰器。
     */
    @Bean
    public StreamingChatModel sanitizingStreamingChatModel(
            @Qualifier("openAiStreamingChatModel") StreamingChatModel openAiStreamingChatModel,
            ToolArgumentSanitizer toolArgumentSanitizer) {
        return new SanitizingStreamingChatModel(openAiStreamingChatModel, toolArgumentSanitizer);
    }

    /**
     * 创建向量嵌入存储实例：按知识库文档 SHA-256 哈希决定复用或自动重建向量。
     */
    @Bean
    public EmbeddingStore<TextSegment> embeddingStore(ObjectProvider<EmbeddingModel> embeddingModelProvider) {
        EmbeddingModel embeddingModel = embeddingModelProvider.getIfAvailable();
        if (embeddingModel == null) {
            log.error("未找到 EmbeddingModel bean，跳过知识库摄入，RAG 不会生效（AI 对话仍可用）。"
                    + "请检查 langchain4j.open-ai.embedding-model 配置与 EMBEDDING_KEY");
            return redisEmbeddingStore;
        }

        List<Document> documents;
        String contentHash;
        try {
            documents = loadKnowledgeDocuments();
            if (documents.isEmpty()) {
                log.warn("classpath:content 下未找到知识库文档，跳过摄入");
                return redisEmbeddingStore;
            }
            contentHash = computeContentHash(documents);
        } catch (Exception e) {
            log.error("知识库文档加载失败，跳过摄入，AI 将以无知识库模式运行", e);
            return redisEmbeddingStore;
        }

        String ingestedHash = stringRedisTemplate.opsForValue().get(EMBEDDING_INGESTED_KEY);
        if (contentHash.equals(ingestedHash)) {
            log.info("知识库文档未变化（hash={}），跳过 Embedding 摄入", contentHash.substring(0, 12));
            return redisEmbeddingStore;
        }

        log.info("检测到知识库首次加载或内容变更（old={}, new={}），开始重建向量...",
                ingestedHash == null ? "none" : ingestedHash.substring(0, Math.min(12, ingestedHash.length())),
                contentHash.substring(0, 12));

        // 清理旧向量键，避免更新文档后旧切片残留污染检索
        Set<String> oldKeys = scanEmbeddingKeys();
        if (!oldKeys.isEmpty()) {
            stringRedisTemplate.delete(oldKeys);
            log.info("已清理旧知识库向量 key 共 {} 个", oldKeys.size());
        }

        DocumentSplitter splitter = DocumentSplitters.recursive(500, 100);
        EmbeddingStoreIngestor ingestor = EmbeddingStoreIngestor.builder()
                .embeddingModel(embeddingModel)
                .embeddingStore(redisEmbeddingStore)
                .documentSplitter(splitter)
                .build();
        try {
            ingestor.ingest(documents);
        } catch (Exception e) {
            log.error("知识库向量摄入失败，跳过摄入，AI 将以无知识库模式运行", e);
            return redisEmbeddingStore;
        }

        Set<String> embeddingKeys = scanEmbeddingKeys();
        if (!embeddingKeys.isEmpty()) {
            for (String key : embeddingKeys) {
                stringRedisTemplate.expire(key, EMBEDDING_TTL);
            }
            log.info("已为 {} 个向量 key 设置过期时间 {} 天", embeddingKeys.size(), EMBEDDING_TTL.toDays());
        }
        stringRedisTemplate.opsForValue().set(EMBEDDING_INGESTED_KEY, contentHash, EMBEDDING_MARK_TTL);
        log.info("知识库文档摄入完成（docs={}，hash={}），向量有效期 {} 天，哈希标记有效期 {} 天",
                documents.size(), contentHash.substring(0, 12),
                EMBEDDING_TTL.toDays(), EMBEDDING_MARK_TTL.toDays());
        return redisEmbeddingStore;
    }

    /**
     * 创建 RAG 内容检索器。
     */
    @Bean
    public ContentRetriever contentRetriever(EmbeddingStore<TextSegment> embeddingStore,
                                             ObjectProvider<EmbeddingModel> embeddingModelProvider) {
        EmbeddingModel embeddingModel = embeddingModelProvider.getIfAvailable();
        if (embeddingModel == null) {
            log.error("未找到 EmbeddingModel bean，RAG 检索将始终返回空结果（AI 对话仍可用）");
            return query -> List.of();
        }
        return EmbeddingStoreContentRetriever.builder()
                .embeddingModel(embeddingModel)
                .embeddingStore(embeddingStore)
                // 商品数据走工具实时查询，RAG 只补充静态政策；阈值太低会把无关政策每轮塞进上下文
                .minScore(0.65)
                .maxResults(2)
                .build();
    }

    /**
     * 从 classpath:content 加载全部 .md 与 .txt 知识库文档（按文件名排序保证哈希稳定）。
     */
    private List<Document> loadKnowledgeDocuments() throws IOException {
        PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
        List<Resource> resources = new ArrayList<>();
        resources.addAll(Arrays.asList(resolver.getResources("classpath*:content/*.md")));
        resources.addAll(Arrays.asList(resolver.getResources("classpath*:content/*.txt")));
        resources.sort(Comparator.comparing(r -> r.getFilename() == null ? "" : r.getFilename()));

        List<Document> docs = new ArrayList<>();
        for (Resource resource : resources) {
            if (!resource.exists() || !resource.isReadable()) {
                continue;
            }
            String text = resource.getContentAsString(StandardCharsets.UTF_8);
            if (text.isBlank()) {
                continue;
            }
            String fileName = resource.getFilename() != null ? resource.getFilename() : "knowledge.md";
            docs.add(Document.from(text, Metadata.from("file_name", fileName)));
        }
        return docs;
    }

    /**
     * 计算全部知识库文档内容的 SHA-256 哈希，用于判断重启时是否需要重新摄入。
     */
    private String computeContentHash(List<Document> documents) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            for (Document doc : documents) {
                String name = doc.metadata().getString("file_name");
                if (name != null) {
                    md.update(name.getBytes(StandardCharsets.UTF_8));
                    md.update((byte) '\n');
                }
                md.update(doc.text().getBytes(StandardCharsets.UTF_8));
                md.update((byte) '\n');
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }

    /**
     * 用 SCAN 扫描向量键，避免 KEYS 阻塞单线程 Redis。
     */
    private Set<String> scanEmbeddingKeys() {
        Set<String> keys = new HashSet<>();
        try (Cursor<String> cursor = stringRedisTemplate.scan(
                ScanOptions.scanOptions().match(EMBEDDING_WILDCARD_KEY).count(100).build())) {
            while (cursor.hasNext()) {
                keys.add(cursor.next());
            }
        }
        return keys;
    }
}
