package gcy.system.service.Impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import gcy.system.entity.dto.Result;
import gcy.system.entity.pojo.Coupon;
import gcy.system.entity.pojo.User;
import gcy.system.entity.pojo.UserCoupon;
import gcy.system.entity.vo.CouponItemVO;
import gcy.system.entity.vo.UserCouponVO;
import gcy.system.mapper.CouponMapper;
import gcy.system.mapper.UserCouponMapper;
import gcy.system.mapper.UserMapper;
import gcy.system.service.ICouponService;
import gcy.system.utils.CouponUtil;
import gcy.system.utils.SimpleRedisLock;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

import static gcy.system.utils.RedisConstants.COUPON_CLAIM_LOCK_KEY;

/**
 * 用户端优惠券服务实现。
 * <p>
 * 领券以 MySQL 作为单一事实来源：外层用轻量用户级防重锁避免同一用户并发双击绕过限领，
 * 内层在同一数据库事务内执行 {@code UPDATE coupon SET claimed_count = claimed_count + 1 WHERE ...}
 * 条件更新防超发并写入 {@code user_coupon}，任一步失败自动回滚，零缓存双写漂移。
 * </p>
 *
 * @author 郭名城
 * @date 2026-09-20
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CouponServiceImpl implements ICouponService {

    private static final long CLAIM_LOCK_LEASE_SECONDS = 10L;

    private final CouponMapper couponMapper;

    private final UserCouponMapper userCouponMapper;

    private final UserMapper userMapper;

    private final SimpleRedisLock simpleRedisLock;

    private final PlatformTransactionManager txManager;

    // ==================== 可领券列表 ====================

    @Override
    public Result getClaimableList(Long userId) {
        // 定向发放券（issue_type=2）不进领券中心，也不参与公开限量/限领计数。
        List<Coupon> coupons = couponMapper.selectList(new LambdaQueryWrapper<Coupon>()
                .eq(Coupon::getStatus, 1)
                .eq(Coupon::getIssueType, 1)
                .orderByAsc(Coupon::getClaimStart)
                .orderByDesc(Coupon::getId));

        int regDays = regDaysOf(userId);
        // 用户已领各券数量（couponId -> 已领数），一次批量查询避免 N+1
        Map<Long, Long> userClaimed = coupons.isEmpty() ? Map.of()
                : userCouponMapper.selectList(new LambdaQueryWrapper<UserCoupon>()
                        .eq(UserCoupon::getUserId, userId)
                        .in(UserCoupon::getCouponId,
                                coupons.stream().map(Coupon::getId).collect(Collectors.toList())))
                .stream()
                .collect(Collectors.groupingBy(UserCoupon::getCouponId, Collectors.counting()));

        List<CouponItemVO> result = coupons.stream()
                .map(c -> toClaimableVO(c, userClaimed.getOrDefault(c.getId(), 0L), regDays,
                        claimedCountOf(c)))
                .filter(Objects::nonNull) // 过滤掉不满足人群的券
                .collect(Collectors.toList());

        return Result.ok(result);
    }

    private long claimedCountOf(Coupon c) {
        return c.getClaimedCount() == null ? 0L : c.getClaimedCount().longValue();
    }

    private CouponItemVO toClaimableVO(Coupon c, Long userClaimedCount, int regDays, long claimedCount) {
        int state = resolveState(c, userClaimedCount, regDays, claimedCount);
        if (state == 4) {
            return null; // 不满足人群，隐藏
        }
        CouponItemVO vo = new CouponItemVO();
        vo.setId(c.getId());
        vo.setName(c.getName());
        vo.setType(c.getType());
        vo.setTypeText(typeText(c.getType()));
        vo.setAmountText(amountText(c));
        vo.setMinThreshold(c.getMinThreshold());
        vo.setScopeText(scopeText(c));
        vo.setValidText(validText(c));
        vo.setPerUserLimit(c.getPerUserLimit());
        vo.setClaimedCount((int) claimedCount);
        vo.setState(state);
        vo.setStateText(stateText(state, c, claimedCount));
        return vo;
    }

    /**
     * 状态判定。4=人群不满足(隐藏)，0=可领，1=未开始，2=已结束/已领完，3=已领取。
     */
    private int resolveState(Coupon c, long userClaimedCount, int regDays, long claimedCount) {
        if (!matchTarget(c, regDays)) {
            return 4;
        }
        // totalCount <= 0 视为「不限量」，与数据库 CAS 条件保持一致。
        long totalCount = c.getTotalCount() == null ? 0L : c.getTotalCount().longValue();
        if (totalCount > 0 && claimedCount >= totalCount) {
            return 2; // 已领完
        }
        if (userClaimedCount >= c.getPerUserLimit()) {
            return 3;
        }
        LocalDateTime now = LocalDateTime.now();
        if (c.getClaimStart() != null && now.isBefore(c.getClaimStart())) {
            return 1;
        }
        if (c.getClaimEnd() != null && now.isAfter(c.getClaimEnd())) {
            return 2;
        }
        return 0;
    }

    private boolean matchTarget(Coupon c, int regDays) {
        if (c.getTargetType() == null || c.getTargetType() == 0) {
            return true;
        }
        int targetDays = c.getTargetDays() == null ? 0 : c.getTargetDays();
        if (c.getTargetType() == 1) {
            return regDays <= targetDays;       // 新用户
        }
        return regDays > targetDays;             // 老用户
    }

    // ==================== 我的券 ====================

    @Override
    public Result getMyCoupons(Long userId, Integer status) {
        LambdaQueryWrapper<UserCoupon> wrapper = new LambdaQueryWrapper<UserCoupon>()
                .eq(UserCoupon::getUserId, userId)
                .orderByDesc(UserCoupon::getGotTime);
        if (status != null) {
            wrapper.eq(UserCoupon::getStatus, status);
        }
        List<UserCoupon> list = userCouponMapper.selectList(wrapper);
        if (list.isEmpty()) {
            return Result.ok(list);
        }
        return Result.ok(toUserCouponVOs(list));
    }

    @Override
    public Result getMyCouponsPage(Long userId, Integer status, Integer type, Long current, Long size) {
        long pageNo = (current != null && current > 0) ? current : 1L;
        long pageSize = (size != null && size > 0) ? size : 10L;

        // 券类型在券模板 coupon 上而非 user_coupon，按类型过滤需先取该类型模板ID；
        // 模板由后台维护、数量很小，IN 列表可控。
        List<Long> typeCouponIds = null;
        if (type != null) {
            typeCouponIds = couponMapper.selectList(new LambdaQueryWrapper<Coupon>()
                            .select(Coupon::getId)
                            .eq(Coupon::getType, type))
                    .stream().map(Coupon::getId).collect(Collectors.toList());
            if (typeCouponIds.isEmpty()) {
                // 该类型下一张券模板都没有，必定是空页，不必再查一次
                Page<UserCouponVO> emptyPage = new Page<>(pageNo, pageSize, 0);
                emptyPage.setRecords(new ArrayList<>());
                return Result.ok(emptyPage);
            }
        }

        LambdaQueryWrapper<UserCoupon> wrapper = new LambdaQueryWrapper<UserCoupon>()
                .eq(UserCoupon::getUserId, userId)
                .orderByDesc(UserCoupon::getGotTime);
        if (status != null) {
            wrapper.eq(UserCoupon::getStatus, status);
        }
        if (typeCouponIds != null) {
            wrapper.in(UserCoupon::getCouponId, typeCouponIds);
        }

        Page<UserCoupon> result = userCouponMapper.selectPage(new Page<>(pageNo, pageSize), wrapper);
        // 分页元信息沿用 count 查询的结果，只替换 records 为 VO
        Page<UserCouponVO> voPage = new Page<>(result.getCurrent(), result.getSize(), result.getTotal());
        voPage.setRecords(toUserCouponVOs(result.getRecords()));
        return Result.ok(voPage);
    }

    /**
     * 领取记录补全为展示 VO：关联券模板、纠正过期状态。
     * 全量（选券弹窗）与分页（我的卡券）共用，避免同一张券的展示字段或状态不一致。
     */
    private List<UserCouponVO> toUserCouponVOs(List<UserCoupon> list) {
        if (list == null || list.isEmpty()) {
            return new ArrayList<>();
        }
        List<Long> couponIds = list.stream().map(UserCoupon::getCouponId).distinct().collect(Collectors.toList());
        Map<Long, Coupon> couponMap = couponMapper.selectByIds(couponIds).stream()
                .collect(Collectors.toMap(Coupon::getId, c -> c));

        LocalDateTime now = LocalDateTime.now();
        // 过期纠正：先收集 id，一条 IN(...) 批量 UPDATE，避免读接口里逐条写库
        Set<Long> expiredIds = list.stream()
                .filter(uc -> uc.getStatus() == 0 && uc.getExpireTime() != null && uc.getExpireTime().isBefore(now))
                .map(UserCoupon::getId)
                .collect(Collectors.toSet());
        if (!expiredIds.isEmpty()) {
            userCouponMapper.update(null, new LambdaUpdateWrapper<UserCoupon>()
                    .in(UserCoupon::getId, expiredIds)
                    .set(UserCoupon::getStatus, 2));
        }

        return list.stream()
                .map(uc -> {
                    // 同步内存状态，保证本次返回给前端的就是纠正后的状态
                    if (expiredIds.contains(uc.getId())) {
                        uc.setStatus(2);
                    }
                    Coupon c = couponMap.get(uc.getCouponId());
                    UserCouponVO vo = new UserCouponVO();
                    vo.setUserCouponId(uc.getId());
                    vo.setCouponId(uc.getCouponId());
                    vo.setName(c != null ? c.getName() : "已下架");
                    vo.setType(c != null ? c.getType() : null);
                    vo.setAmountText(c != null ? amountText(c) : "");
                    vo.setScopeText(c != null ? scopeText(c) : "全场");
                    vo.setScope(c != null ? c.getScope() : 0);
                    vo.setTypeId(c != null ? c.getTypeId() : null);
                    vo.setMinThreshold(c != null ? c.getMinThreshold() : BigDecimal.ZERO);
                    vo.setAmount(c != null ? c.getAmount() : null);
                    vo.setDiscount(c != null ? c.getDiscount() : null);
                    vo.setCapAmount(c != null ? c.getCapAmount() : null);
                    vo.setStackable(c != null && c.getStackable() != null ? c.getStackable() : 0);
                    vo.setStatus(uc.getStatus());
                    vo.setStatusText(statusText(uc.getStatus()));
                    vo.setExpireTime(uc.getExpireTime());
                    vo.setGotTime(uc.getGotTime());
                    vo.setUseTime(uc.getUseTime());
                    return vo;
                })
                .collect(Collectors.toList());
    }

    // ==================== 领取 ====================

    @Override
    public Result claim(Long userId, Long couponId) {
        String lockKey = COUPON_CLAIM_LOCK_KEY + couponId + ":" + userId;
        String lockToken = simpleRedisLock.tryLock(lockKey, CLAIM_LOCK_LEASE_SECONDS);
        if (lockToken == null) {
            return Result.fail("领取处理中，请勿重复点击");
        }
        try {
            // 事务收在锁内层：保证提交完成后再释放防重锁
            return new TransactionTemplate(txManager).execute(status -> doClaim(userId, couponId));
        } finally {
            simpleRedisLock.unlock(lockKey, lockToken);
        }
    }

    private Result doClaim(Long userId, Long couponId) {
        Coupon c = couponMapper.selectById(couponId);
        if (c == null || (c.getDeleted() != null && c.getDeleted() == 1)) {
            return Result.fail("优惠券不存在");
        }
        if (c.getStatus() != null && c.getStatus() == 0) {
            return Result.fail("优惠券已停用");
        }
        // 定向券不接受主动领取：列表已过滤，此处为第二道防线，防止直接拿 ID 调接口领取。
        if (c.getIssueType() != null && c.getIssueType() == 2) {
            return Result.fail("该优惠券不支持领取");
        }
        LocalDateTime now = LocalDateTime.now();
        if (c.getClaimStart() != null && now.isBefore(c.getClaimStart())) {
            return Result.fail("不在领取时间范围内");
        }
        if (c.getClaimEnd() != null && now.isAfter(c.getClaimEnd())) {
            return Result.fail("领取已结束");
        }
        if (!matchTarget(c, regDaysOf(userId))) {
            return Result.fail(targetText(c));
        }

        // 每人限领校验（外层用户+券级防重锁保证同一用户串行检查与落库）
        int limit = c.getPerUserLimit() == null ? 1 : c.getPerUserLimit();
        long userClaimed = userCouponMapper.selectCount(new LambdaQueryWrapper<UserCoupon>()
                .eq(UserCoupon::getCouponId, couponId)
                .eq(UserCoupon::getUserId, userId));
        if (userClaimed >= limit) {
            return Result.fail("已达每人限领次数");
        }

        // 数据库条件更新 CAS 防超发：与写入 user_coupon 位于同一事务，写失败自动整体回滚
        int rows = couponMapper.incrementClaimedCount(couponId);
        if (rows == 0) {
            return Result.fail("已被领取完");
        }

        UserCoupon uc = new UserCoupon();
        uc.setUserId(userId);
        uc.setCouponId(couponId);
        uc.setStatus(0);
        uc.setGotTime(now);
        uc.setExpireTime(resolveExpireTime(c, now));
        userCouponMapper.insert(uc);
        return Result.okMsg("领取成功");
    }

    private LocalDateTime resolveExpireTime(Coupon c, LocalDateTime now) {
        // 统一走 CouponUtil：定向发放路径复用同一套过期时间规则，避免两处漂移
        return CouponUtil.resolveExpireTime(c, now);
    }

    // ==================== 工具方法 ====================

    private int regDaysOf(Long userId) {
        User user = userMapper.selectById(userId);
        if (user == null || user.getCreateTime() == null) {
            return 0;
        }
        long days = ChronoUnit.DAYS.between(user.getCreateTime().toLocalDate(), LocalDateTime.now().toLocalDate());
        return (int) Math.max(0, days);
    }

    private String typeText(Integer type) {
        if (type != null && type == 2) return "折扣券";
        if (type != null && type == 3) return "无门槛券";
        return "满减券";
    }

    private String amountText(Coupon c) {
        return CouponUtil.amountText(c);
    }

    private String scopeText(Coupon c) {
        return CouponUtil.scopeText(c);
    }

    private String validText(Coupon c) {
        // 起算说法用「领取后」：这是给「我的卡券」页看的，用户确实是领来的
        return CouponUtil.validText(c, "领取后");
    }

    private String stateText(int state, Coupon c, long claimedCount) {
        return switch (state) {
            case 1 -> "即将开始";
            case 2 -> c.getTotalCount() != null && c.getTotalCount() > 0 && claimedCount >= c.getTotalCount()
                    ? "已领完" : "已结束";
            case 3 -> "已领取";
            default -> "可领";
        };
    }

    private String statusText(Integer status) {
        if (status != null && status == 1) return "已使用";
        if (status != null && status == 2) return "已过期";
        return "未使用";
    }

    private String targetText(Coupon c) {
        if (c.getTargetType() != null && c.getTargetType() == 1) return "仅新用户可领取";
        if (c.getTargetType() != null && c.getTargetType() == 2) return "仅老用户可领取";
        return "不符合领取条件";
    }
}
