package gcy.system.config;

import gcy.system.config.properties.CorsProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.aop.interceptor.AsyncUncaughtExceptionHandler;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.scheduling.annotation.AsyncConfigurer;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.util.StringUtils;
import org.springframework.web.servlet.config.annotation.AsyncSupportConfigurer;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.ThreadPoolExecutor;

/**
 * MVC 配置类：CORS 跨域映射、异步请求线程池与 {@code @Async} 执行器配置。
 *
 * @author 郭名城
 * @date 2026-07-30
 */
@Slf4j
@Configuration
@EnableConfigurationProperties(CorsProperties.class)
public class MvcConfig implements WebMvcConfigurer, AsyncConfigurer {

    /**
     * 跨域来源白名单，取自 {@code app.cors.allowed-origins}；空白时回落为「不放行任何跨域来源」。
     * <p>
     * 必须用 {@code @ConfigurationProperties} 绑定而非 {@code @Value}：YAML 列表在 Environment 中
     * 展开为带下标的 key，{@code @Value} 拿不到，会导致白名单静默为空、全站跨域 403。
     */
    private final CorsProperties corsProperties;

    /**
     * 构造注入跨域白名单配置。
     */
    public MvcConfig(CorsProperties corsProperties) {
        this.corsProperties = corsProperties;
    }

    /**
     * 注册 CORS 映射：仅放行白名单来源，允许携带凭证，预检缓存 3600 秒。
     */
    @Override
    public void addCorsMappings(CorsRegistry registry) {
        List<String> origins = new ArrayList<>();
        if (corsProperties != null && corsProperties.getAllowedOrigins() != null) {
            for (String o : corsProperties.getAllowedOrigins()) {
                if (StringUtils.hasText(o)) {
                    origins.add(o.trim());
                }
            }
        }

        if (origins.isEmpty()) {
            // 未配置白名单时不允许任何跨域来源，避免退化成全通配
            log.warn("未配置 app.cors.allowed-origins，已禁用所有跨域来源；请在 application.yml 中补充前端域名");
            registry.addMapping("/**")
                    .allowedOrigins()
                    .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS")
                    .allowedHeaders("*")
                    .allowCredentials(true)
                    .maxAge(3600);
            return;
        }

        log.info("CORS 白名单已生效: {}", origins);
        registry.addMapping("/**")
                .allowedOrigins(origins.toArray(new String[0]))
                .allowedMethods("GET", "POST", "PUT", "DELETE", "OPTIONS")
                .allowedHeaders("*")
                .allowCredentials(true)
                .maxAge(3600);
    }

    /**
     * 配置异步请求支持。
     */
    @Override
    public void configureAsyncSupport(AsyncSupportConfigurer configurer) {
        configurer.setTaskExecutor(mvcAsyncExecutor());
        configurer.setDefaultTimeout(60_000);
    }

    /**
     * 指定默认 {@code @Async} 执行器，与 {@link #taskExecutor()} 保持同一实例。
     */
    @Override
    public Executor getAsyncExecutor() {
        return taskExecutor();
    }

    /**
     * {@code @Async} 返回 {@code void} 时的全局未捕获异常兜底处理器。
     * 仅记录方法名、参数个数与异常堆栈，避免把验证码/邮箱等敏感参数原样打入日志。
     */
    @Override
    public AsyncUncaughtExceptionHandler getAsyncUncaughtExceptionHandler() {
        return (ex, method, params) -> log.error(
                "异步任务执行异常: method={}.{}, paramCount={}",
                method.getDeclaringClass().getSimpleName(),
                method.getName(),
                params.length,
                ex);
    }

    /**
     * 应用中默认注入的异步任务执行器（{@link Primary}）。
     */
    @Bean
    @Primary
    public Executor taskExecutor() {
        return buildExecutor(4, 8, 200, "async-", new ThreadPoolExecutor.CallerRunsPolicy());
    }

    /**
     * AI 内容/昵称异步审核专用线程池（与邮件等通用异步任务隔离，防止大模型慢请求阻塞验证码发送）。
     * 队列满时记录告警并直接丢弃，交由 {@code AiReviewCompensationScheduler} 定时补审，避免反咬 Tomcat 请求线程。
     */
    @Bean("aiReviewExecutor")
    public Executor aiReviewExecutor() {
        return buildExecutor(2, 4, 100, "ai-review-", (runnable, pool) ->
                log.warn("AI 审核线程池队列已满（active={}, queueSize={}），放弃本次即时提交并交由定时兜底补审",
                        pool.getActiveCount(), pool.getQueue().size()));
    }

    /**
     * MVC 异步请求专用线程池。
     */
    @Bean
    public ThreadPoolTaskExecutor mvcAsyncExecutor() {
        return buildExecutor(2, 4, 50, "mvc-async-", new ThreadPoolExecutor.CallerRunsPolicy());
    }

    private ThreadPoolTaskExecutor buildExecutor(int corePoolSize, int maxPoolSize, int queueCapacity,
                                                 String threadNamePrefix, RejectedExecutionHandler rejectedHandler) {
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(corePoolSize);
        executor.setMaxPoolSize(maxPoolSize);
        executor.setQueueCapacity(queueCapacity);
        executor.setThreadNamePrefix(threadNamePrefix);
        executor.setRejectedExecutionHandler(rejectedHandler);
        executor.setWaitForTasksToCompleteOnShutdown(true);
        executor.setAwaitTerminationSeconds(30);
        executor.initialize();
        return executor;
    }

}
