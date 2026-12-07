package gcy.system.task;

import gcy.system.mapper.OrderMapper;
import gcy.system.service.IOrderService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 未支付订单超时自动取消调度器。
 * <p>
 * 每分钟扫描一次超时未支付的订单，自动取消并释放库存。
 * 超时时间可通过配置 {@code order.payment-timeout-minutes} 设置，默认 1440 分钟（24 小时）。
 * 单笔取消由数据库状态条件更新（CAS）保证幂等。
 * </p>
 *
 * @author 郭名城
 * @date 2026-07-30
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class OrderTimeoutScheduler {

    private final OrderMapper orderMapper;

    private final IOrderService orderService;

    @Value("${order.payment-timeout-minutes:1440}")
    private int paymentTimeoutMinutes;

    /**
     * 每分钟执行一次超时订单扫描。
     */
    @Scheduled(cron = "0 * * * * *", zone = "Asia/Shanghai")
    public void cancelTimeoutOrders() {
        try {
            LocalDateTime cutoff = LocalDateTime.now().minusMinutes(paymentTimeoutMinutes);
            List<Long> timeoutOrderIds = orderMapper.selectTimeoutOrders(cutoff);
            if (timeoutOrderIds.isEmpty()) {
                return;
            }
            log.info("发现 {} 个超时未支付订单，准备自动取消，超时阈值: {} 分钟", timeoutOrderIds.size(), paymentTimeoutMinutes);
            int cancelled = 0;
            int failed = 0;
            for (Long orderId : timeoutOrderIds) {
                try {
                    var result = orderService.cancelTimeoutOrder(orderId);
                    if (result.getSuccess()) {
                        cancelled++;
                    } else {
                        failed++;
                        log.warn("自动取消订单失败: orderId={}, msg={}", orderId, result.getMsg());
                    }
                } catch (Exception e) {
                    failed++;
                    log.error("自动取消订单异常: orderId={}", orderId, e);
                }
            }
            log.info("超时订单自动取消完成: 成功={}, 失败={}, 总数={}", cancelled, failed, timeoutOrderIds.size());
        } catch (Exception e) {
            log.error("超时取消定时任务执行失败", e);
        }
    }
}
