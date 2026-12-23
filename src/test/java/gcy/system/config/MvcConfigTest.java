package gcy.system.config;

import gcy.system.config.properties.CorsProperties;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.lang.reflect.Method;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * {@link MvcConfig} 线程池与异步异常处理器单元测试。
 */
class MvcConfigTest {

    @Test
    void shouldConfigureGracefulShutdownAndPrimaryAsyncExecutor() {
        MvcConfig config = new MvcConfig(new CorsProperties());
        ThreadPoolTaskExecutor taskExecutor = (ThreadPoolTaskExecutor) config.taskExecutor();
        ThreadPoolTaskExecutor aiReviewExecutor = (ThreadPoolTaskExecutor) config.aiReviewExecutor();
        ThreadPoolTaskExecutor mvcAsyncExecutor = config.mvcAsyncExecutor();

        try {
            assertEquals(4, taskExecutor.getCorePoolSize());
            assertEquals(8, taskExecutor.getMaxPoolSize());
            assertEquals("async-", taskExecutor.getThreadNamePrefix());

            assertEquals(2, aiReviewExecutor.getCorePoolSize());
            assertEquals(4, aiReviewExecutor.getMaxPoolSize());
            assertEquals("ai-review-", aiReviewExecutor.getThreadNamePrefix());

            assertEquals("mvc-async-", mvcAsyncExecutor.getThreadNamePrefix());

            // 测试未注入 CGLIB 代理时直接调用返回不同实例，但均应正常初始化并可关闭
            assertDoesNotThrow(() -> config.getAsyncUncaughtExceptionHandler().handleUncaughtException(
                    new RuntimeException("boom"), sampleMethod(), "secret-code"));
            assertSame(taskExecutor.getClass(), config.getAsyncExecutor().getClass());
        } finally {
            taskExecutor.shutdown();
            aiReviewExecutor.shutdown();
            mvcAsyncExecutor.shutdown();
        }
    }

    @Test
    void aiReviewExecutorShouldDropInsteadOfRunningOnCallerThreadWhenSaturated() throws InterruptedException {
        MvcConfig config = new MvcConfig(new CorsProperties());
        ThreadPoolTaskExecutor aiReviewExecutor = (ThreadPoolTaskExecutor) config.aiReviewExecutor();
        CountDownLatch blocker = new CountDownLatch(1);
        CountDownLatch workersStarted = new CountDownLatch(4);

        try {
            // 占满 4 个线程 + 100 队列容量（共 104 个任务）
            for (int i = 0; i < 4; i++) {
                aiReviewExecutor.execute(() -> {
                    workersStarted.countDown();
                    try {
                        blocker.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
            workersStarted.await(2, TimeUnit.SECONDS);
            for (int i = 0; i < 100; i++) {
                aiReviewExecutor.execute(() -> {
                });
            }

            // 第 105 个任务触发拒绝策略：不得在调用线程同步执行
            AtomicBoolean ranInCallerThread = new AtomicBoolean(false);
            Thread callerThread = Thread.currentThread();
            aiReviewExecutor.execute(() -> {
                if (Thread.currentThread() == callerThread) {
                    ranInCallerThread.set(true);
                }
            });
            assertFalse(ranInCallerThread.get());
        } finally {
            blocker.countDown();
            aiReviewExecutor.shutdown();
        }
    }

    private Method sampleMethod() {
        try {
            return MvcConfigTest.class.getDeclaredMethod("shouldConfigureGracefulShutdownAndPrimaryAsyncExecutor");
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException(e);
        }
    }
}
