package gcy.ai.tools;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.agent.tool.ToolSpecifications;
import gcy.system.entity.pojo.Furniture;
import gcy.system.entity.pojo.FurnitureType;
import gcy.system.entity.vo.CouponOptionVO;
import gcy.system.entity.vo.UserCouponVO;
import gcy.system.mapper.*;
import gcy.system.service.ICouponService;
import gcy.system.service.IOrderService;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link FurnitureTools#pickSuggestedCoupons} 用券组合规则单元测试。
 */
class FurnitureToolsTest {

    @BeforeAll
    static void initMybatisPlusLambdaCache() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        if (TableInfoHelper.getTableInfo(Furniture.class) == null) {
            TableInfoHelper.initTableInfo(assistant, Furniture.class);
        }
        if (TableInfoHelper.getTableInfo(FurnitureType.class) == null) {
            TableInfoHelper.initTableInfo(assistant, FurnitureType.class);
        }
    }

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

    @Test
    void shouldExposeOnlySceneAsRequiredInToolSchema() throws NoSuchMethodException {
        Method method = FurnitureTools.class.getMethod(
                "planFurnitureSet",
                String.class, String.class, Integer.class, String.class, String.class, String.class);
        ToolSpecification spec = ToolSpecifications.toolSpecificationFrom(method);

        assertEquals(List.of("scene"), spec.parameters().required());
        Map<String, ?> props = spec.parameters().properties();
        assertTrue(props.containsKey("scene"));
        assertTrue(props.containsKey("budget"));
        assertTrue(props.containsKey("avoidIds"));
        assertTrue(props.containsKey("requiredItems"));
        assertTrue(props.containsKey("bedPreference"));
        assertFalse(props.containsKey("memoryId"));
    }

    @Test
    void shouldParseBedPreferenceStrictly() {
        assertEquals(FurnitureSetPlanner.BedPreference.ANY, FurnitureTools.parseBedPreference(null));
        assertEquals(FurnitureSetPlanner.BedPreference.ANY, FurnitureTools.parseBedPreference("  "));
        assertEquals(FurnitureSetPlanner.BedPreference.SINGLE, FurnitureTools.parseBedPreference("Single"));
        assertEquals(FurnitureSetPlanner.BedPreference.SINGLE, FurnitureTools.parseBedPreference("单人床"));
        assertEquals(FurnitureSetPlanner.BedPreference.DOUBLE, FurnitureTools.parseBedPreference("double"));
        assertEquals(FurnitureSetPlanner.BedPreference.DOUBLE, FurnitureTools.parseBedPreference("双人"));
        assertNull(FurnitureTools.parseBedPreference("king"));
        assertNull(FurnitureTools.parseBedPreference("三人床"));
    }

    @Test
    void shouldAskBudgetWhenBudgetIsNullAndRejectInvalidBedPreference() {
        FurnitureMapper furnitureMapper = mock(FurnitureMapper.class);
        FurnitureTypeMapper typeMapper = mock(FurnitureTypeMapper.class);
        when(typeMapper.selectList(any())).thenReturn(List.of(bedroomType()));
        FurnitureTools tools = newTools(furnitureMapper, typeMapper);

        String noBudget = tools.planFurnitureSet("ai:chat:1:conv", "卧室", null, null, "衣柜,电脑桌", "single");
        assertTrue(noBudget.contains("预算"));
        assertFalse(noBudget.contains("[套装]"));
        verify(furnitureMapper, never()).selectList(any());

        String invalidPref = tools.planFurnitureSet("ai:chat:1:conv", "卧室", 8000, null, null, "king");
        assertTrue(invalidPref.contains("床型偏好"));
        assertFalse(invalidPref.contains("[套装]"));
        verify(furnitureMapper, never()).selectList(any());

        when(typeMapper.selectList(any())).thenReturn(List.of(studyType()));
        String nonBedroomPref = tools.planFurnitureSet("ai:chat:1:conv", "书房", 8000, null, null, "single");
        assertTrue(nonBedroomPref.contains("仅适用于「卧室」"));
        assertFalse(nonBedroomPref.contains("[套装]"));
        verify(furnitureMapper, never()).selectList(any());
    }

    @Test
    void shouldNotEmitSetTagWhenRequirementsAreUnmetOrBudgetTooLow() {
        FurnitureMapper furnitureMapper = mock(FurnitureMapper.class);
        FurnitureTypeMapper typeMapper = mock(FurnitureTypeMapper.class);
        when(typeMapper.selectList(any())).thenReturn(List.of(bedroomType()));

        List<Furniture> bedroom = List.of(
                furniture(477L, "铁艺双人床", "3375.00", 2L, 1, 20),
                furniture(3L, "席梦思床垫", "100.00", 2L, 1, 10),
                furniture(5L, "衣柜", "500.00", 2L, 0, 5)
        );
        when(furnitureMapper.selectList(any())).thenReturn(bedroom).thenReturn(List.of()).thenReturn(bedroom);

        FurnitureTools tools = newTools(furnitureMapper, typeMapper);

        String unmetRes = tools.planFurnitureSet("ai:chat:1:conv", "卧室", 8000, null, "衣柜,电脑桌", "single");
        assertFalse(unmetRes.contains("[套装]"));
        assertTrue(unmetRes.contains("床（单人）"));
        assertTrue(unmetRes.contains("电脑桌"));

        String lowBudgetRes = tools.planFurnitureSet("ai:chat:1:conv", "卧室", 1000, null, null, null);
        assertFalse(lowBudgetRes.contains("[套装]"));
        assertTrue(lowBudgetRes.contains("核心家具"));
        assertTrue(lowBudgetRes.contains("3975.00"));
    }

    @Test
    void shouldIncludeCrossSeriesRequiredItemAndMatchTagWithPickedItems() {
        FurnitureMapper furnitureMapper = mock(FurnitureMapper.class);
        FurnitureTypeMapper typeMapper = mock(FurnitureTypeMapper.class);
        when(typeMapper.selectList(any())).thenReturn(List.of(bedroomType()));

        List<Furniture> bedroom = List.of(
                furniture(471L, "奶油风双人床", "1304.29", 2L, 0, 0),
                furniture(3L, "席梦思床垫", "100.00", 2L, 1, 0),
                furniture(5L, "衣柜", "500.00", 2L, 0, 0),
                furniture(8L, "床头柜", "200.00", 2L, 0, 0)
        );
        List<Furniture> crossSeries = List.of(
                furniture(809L, "玻璃电脑桌", "618.15", 3L, 1, 25),
                furniture(999L, "高价餐边柜", "900.00", 4L, 1, 99)
        );
        when(furnitureMapper.selectList(any())).thenReturn(bedroom).thenReturn(crossSeries);

        FurnitureTools tools = newTools(furnitureMapper, typeMapper);
        String out = tools.planFurnitureSet("ai:chat:1:conv", "卧室", 8000, null, "衣柜,电脑桌", null);

        verify(furnitureMapper, times(2)).selectList(any());
        int start = out.indexOf("[套装]") + "[套装]".length();
        int end = out.indexOf("[/套装]");
        assertTrue(start >= "[套装]".length() && end > start);

        JSONObject payload = JSONUtil.parseObj(out.substring(start, end));
        List<Long> tagIds = payload.getJSONArray("items").stream()
                .map(o -> ((JSONObject) o).getLong("id"))
                .toList();
        assertEquals(List.of(471L, 5L, 809L, 3L, 8L), tagIds);
        assertFalse(tagIds.contains(999L));
        assertEquals(0, payload.getBigDecimal("total").compareTo(new BigDecimal("2722.44")));
        assertEquals(8000, payload.getInt("budget"));
    }

    private static FurnitureTools newTools(FurnitureMapper furnitureMapper, FurnitureTypeMapper typeMapper) {
        return new FurnitureTools(
                furnitureMapper,
                typeMapper,
                mock(SkuMapper.class),
                mock(SkuSpecMapper.class),
                mock(SpecGroupMapper.class),
                mock(SpecValueMapper.class),
                mock(FavoriteMapper.class),
                mock(IOrderService.class),
                mock(ICouponService.class),
                mock(OrderItemMapper.class),
                mock(CartItemMapper.class)
        );
    }

    private static FurnitureType bedroomType() {
        FurnitureType type = new FurnitureType();
        type.setId(2L);
        type.setName("卧室系列");
        type.setDeleted(0);
        return type;
    }

    private static FurnitureType studyType() {
        FurnitureType type = new FurnitureType();
        type.setId(3L);
        type.setName("书房系列");
        type.setDeleted(0);
        return type;
    }

    private static Furniture furniture(long id, String name, String price, long typeId, int rec, int sales) {
        Furniture f = new Furniture();
        f.setId(id);
        f.setFName(name);
        f.setPrice(new BigDecimal(price));
        f.setTypeId(typeId);
        f.setStock(10);
        f.setIsRecommended(rec);
        f.setSaleCount(sales);
        return f;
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
