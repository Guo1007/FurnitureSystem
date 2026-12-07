package gcy.system.task;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import gcy.system.entity.pojo.CommentAppend;
import gcy.system.entity.pojo.GoodsComment;
import gcy.system.entity.pojo.ReviewComment;
import gcy.system.entity.pojo.User;
import gcy.system.mapper.CommentAppendMapper;
import gcy.system.mapper.GoodsCommentMapper;
import gcy.system.mapper.ReviewCommentMapper;
import gcy.system.mapper.UserMapper;
import gcy.system.service.AiReviewAsyncService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;

/**
 * AI 审核漏审兜底调度器。
 * <p>
 * 主业务提交后通过 Spring {@code @Async} 触发即时 AI 审核；
 * 若异步任务因进程重启或瞬时异常未完成，本调度器每 5 分钟扫描一次滞留超过 2 分钟的待审记录并补审，
 * 避免记录永久卡在待审核状态，且无需引入外部消息队列中间件。
 * </p>
 *
 * @author 郭名城
 * @date 2026-12-07
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class AiReviewCompensationScheduler {

    /**
     * 每轮各类最多补审条数，避免大模型调用突发过载
     */
    private static final int BATCH_LIMIT = 20;

    /**
     * 宽限时间（分钟）：刚提交的记录交给主路径 @Async 处理，超此时长仍待审才兜底介入
     */
    private static final int GRACE_MINUTES = 2;

    private final GoodsCommentMapper goodsCommentMapper;

    private final CommentAppendMapper commentAppendMapper;

    private final ReviewCommentMapper reviewCommentMapper;

    private final UserMapper userMapper;

    private final AiReviewAsyncService aiReviewAsyncService;

    @Scheduled(fixedDelay = 300_000, initialDelay = 60_000)
    public void compensatePendingReviews() {
        LocalDateTime cutoff = LocalDateTime.now().minusMinutes(GRACE_MINUTES);
        compensateGoodsComments(cutoff);
        compensateCommentAppends(cutoff);
        compensateReviewComments(cutoff);
        compensateNicknames();
    }

    private void compensateGoodsComments(LocalDateTime cutoff) {
        List<GoodsComment> pending = goodsCommentMapper.selectList(
                new LambdaQueryWrapper<GoodsComment>()
                        .select(GoodsComment::getId)
                        .eq(GoodsComment::getStatus, 0)
                        .le(GoodsComment::getCreateTime, cutoff)
                        .last("LIMIT " + BATCH_LIMIT));
        if (pending.isEmpty()) {
            return;
        }
        log.info("AI审核兜底扫描到 {} 条滞留商品评价", pending.size());
        for (GoodsComment item : pending) {
            try {
                aiReviewAsyncService.reviewGoodsComment(item.getId());
            } catch (Exception e) {
                log.error("兜底审核商品评价异常: id={}", item.getId(), e);
            }
        }
    }

    private void compensateCommentAppends(LocalDateTime cutoff) {
        List<CommentAppend> pending = commentAppendMapper.selectList(
                new LambdaQueryWrapper<CommentAppend>()
                        .select(CommentAppend::getId)
                        .eq(CommentAppend::getStatus, 0)
                        .le(CommentAppend::getAppendTime, cutoff)
                        .last("LIMIT " + BATCH_LIMIT));
        if (pending.isEmpty()) {
            return;
        }
        log.info("AI审核兜底扫描到 {} 条滞留追评", pending.size());
        for (CommentAppend item : pending) {
            try {
                aiReviewAsyncService.reviewCommentAppend(item.getId());
            } catch (Exception e) {
                log.error("兜底审核追评异常: id={}", item.getId(), e);
            }
        }
    }

    private void compensateReviewComments(LocalDateTime cutoff) {
        List<ReviewComment> pending = reviewCommentMapper.selectList(
                new LambdaQueryWrapper<ReviewComment>()
                        .select(ReviewComment::getId)
                        .eq(ReviewComment::getStatus, 0)
                        .le(ReviewComment::getCreateTime, cutoff)
                        .last("LIMIT " + BATCH_LIMIT));
        if (pending.isEmpty()) {
            return;
        }
        log.info("AI审核兜底扫描到 {} 条滞留评价回复", pending.size());
        for (ReviewComment item : pending) {
            try {
                aiReviewAsyncService.reviewReviewComment(item.getId());
            } catch (Exception e) {
                log.error("兜底审核评价回复异常: id={}", item.getId(), e);
            }
        }
    }

    private void compensateNicknames() {
        List<User> pending = userMapper.selectList(
                new LambdaQueryWrapper<User>()
                        .select(User::getId, User::getPendingNickname)
                        .eq(User::getNicknameReviewStatus, 1)
                        .isNotNull(User::getPendingNickname)
                        .last("LIMIT " + BATCH_LIMIT));
        if (pending.isEmpty()) {
            return;
        }
        log.info("AI审核兜底扫描到 {} 条待审核昵称", pending.size());
        for (User user : pending) {
            try {
                aiReviewAsyncService.reviewNickname(user.getId(), user.getPendingNickname());
            } catch (Exception e) {
                log.error("兜底审核昵称异常: userId={}", user.getId(), e);
            }
        }
    }
}
