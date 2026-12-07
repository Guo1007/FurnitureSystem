package gcy.ai.tools;

import gcy.system.entity.vo.CouponOptionVO;
import gcy.system.entity.vo.UserCouponVO;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link FurnitureTools#pickSuggestedCoupons} 用券组合规则单元测试。
 */
class FurnitureToolsTest {

    @Test
    void shouldNeverMixNonStackableAndStackableCoupons() {
        CouponOptionVO nonStack = option(1L, "50");
        CouponOptionVO stack1 = option(2L, "20");
        CouponOptionVO stack2 = option(3L, "15");

        Map<Long, UserCouponVO> meta = Map.of(
                1L, coupon(1L, 1, 0), // 不可叠加满减 50
                2L, coupon(2L, 1, 1), // 可叠加满减 20
                3L, coupon(3L, 1, 1)  // 可叠加满减 15
        );

        FurnitureTools.CouponSuggestion res = FurnitureTools.pickSuggestedCoupons(
                List.of(nonStack, stack1, stack2), meta, 3,
                ids -> ids.stream()
                        .map(id -> id == 1L ? new BigDecimal("50") : (id == 2L ? new BigDecimal("20") : new BigDecimal("15")))
                        .reduce(BigDecimal.ZERO, BigDecimal::add));

        // 不可叠加单张 50 > 可叠加组合 35，只能推荐单张 1L，绝不能把 2L/3L 混进来
        assertEquals(List.of(1L), res.couponIds());
        assertEquals(new BigDecimal("50"), res.totalDiscount());
    }

    @Test
    void shouldChooseStackableComboWhenItBeatsNonStackable() {
        CouponOptionVO nonStack = option(1L, "30");
        CouponOptionVO stack1 = option(2L, "25");
        CouponOptionVO stack2 = option(3L, "20");

        Map<Long, UserCouponVO> meta = Map.of(
                1L, coupon(1L, 1, 0),
                2L, coupon(2L, 1, 1),
                3L, coupon(3L, 1, 1)
        );

        FurnitureTools.CouponSuggestion res = FurnitureTools.pickSuggestedCoupons(
                List.of(nonStack, stack1, stack2), meta, 3,
                ids -> ids.stream()
                        .map(id -> id == 1L ? new BigDecimal("30") : (id == 2L ? new BigDecimal("25") : new BigDecimal("20")))
                        .reduce(BigDecimal.ZERO, BigDecimal::add));

        assertEquals(List.of(2L, 3L), res.couponIds());
        assertEquals(new BigDecimal("45"), res.totalDiscount());
    }

    @Test
    void shouldEnforceAtMostOneDiscountCouponAndStackCap() {
        CouponOptionVO disc1 = option(10L, "80");
        CouponOptionVO disc2 = option(11L, "60");
        CouponOptionVO flat1 = option(12L, "30");
        CouponOptionVO flat2 = option(13L, "10");

        Map<Long, UserCouponVO> meta = Map.of(
                10L, coupon(10L, 2, 1), // 可叠加折扣券
                11L, coupon(11L, 2, 1), // 可叠加折扣券（应跳过）
                12L, coupon(12L, 1, 1), // 可叠加满减券
                13L, coupon(13L, 1, 1)  // 超出 stackCap=2（应跳过）
        );

        FurnitureTools.CouponSuggestion res = FurnitureTools.pickSuggestedCoupons(
                List.of(disc1, disc2, flat1, flat2), meta, 2,
                ids -> new BigDecimal("110"));

        assertEquals(List.of(10L, 12L), res.couponIds());
        assertEquals(new BigDecimal("110"), res.totalDiscount());
    }

    @Test
    void shouldPreferSingleNonStackableOnTie() {
        CouponOptionVO nonStack = option(1L, "40");
        CouponOptionVO stack1 = option(2L, "20");
        CouponOptionVO stack2 = option(3L, "20");

        Map<Long, UserCouponVO> meta = Map.of(
                1L, coupon(1L, 1, 0),
                2L, coupon(2L, 1, 1),
                3L, coupon(3L, 1, 1)
        );

        FurnitureTools.CouponSuggestion res = FurnitureTools.pickSuggestedCoupons(
                List.of(nonStack, stack1, stack2), meta, 3,
                ids -> new BigDecimal("40"));

        assertEquals(List.of(1L), res.couponIds());
    }

    @Test
    void shouldHandleEmptyOptions() {
        FurnitureTools.CouponSuggestion res = FurnitureTools.pickSuggestedCoupons(
                List.of(), Map.of(), 3, ids -> BigDecimal.ZERO);
        assertTrue(res.couponIds().isEmpty());
        assertEquals(BigDecimal.ZERO, res.totalDiscount());
    }

    private static CouponOptionVO option(Long id, String estimate) {
        CouponOptionVO vo = new CouponOptionVO();
        vo.setUserCouponId(id);
        vo.setUsable(true);
        vo.setEstimate(new BigDecimal(estimate));
        return vo;
    }

    private static UserCouponVO coupon(Long id, int type, int stackable) {
        UserCouponVO vo = new UserCouponVO();
        vo.setUserCouponId(id);
        vo.setType(type);
        vo.setStackable(stackable);
        return vo;
    }
}
