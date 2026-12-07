package gcy.system.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import gcy.system.entity.pojo.Notification;
import gcy.system.mapper.NotificationMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;

/**
 * 评论回复站内通知异步服务。
 * <p>
 * 替代原 RocketMQ 评论回复监听链路，使用 Spring {@code @Async} 线程池异步写入站内通知，
 * 并内置幂等校验防止重复生成通知。
 * </p>
 *
 * @author 郭名城
 * @date 2026-12-07
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CommentReplyNotifyService {

    private final NotificationMapper notificationMapper;

    /**
     * 异步保存评论回复站内通知（带幂等去重）。
     */
    @Async
    public void sendReplyNotificationAsync(Long targetUserId, Long reviewId, Long goodsId,
                                           Long reviewCommentId, String content) {
        try {
            Long exists = notificationMapper.selectCount(
                    new LambdaQueryWrapper<Notification>()
                            .eq(Notification::getUserId, targetUserId)
                            .eq(Notification::getType, "comment_reply")
                            .eq(Notification::getReviewCommentId, reviewCommentId));
            if (exists != null && exists > 0) {
                log.info("重复评论回复通知，跳过: userId={}, reviewCommentId={}", targetUserId, reviewCommentId);
                return;
            }
            Notification notification = new Notification();
            notification.setUserId(targetUserId);
            notification.setTitle("收到新回复");
            notification.setContent(content);
            notification.setType("comment_reply");
            notification.setReviewId(reviewId);
            notification.setGoodsId(goodsId);
            notification.setReviewCommentId(reviewCommentId);
            notification.setCreateTime(LocalDateTime.now());
            notificationMapper.insert(notification);
            log.info("评论回复通知已保存: userId={}, reviewId={}", targetUserId, reviewId);
        } catch (Exception e) {
            log.error("保存评论回复通知失败: userId={}, reviewCommentId={}", targetUserId, reviewCommentId, e);
        }
    }
}
