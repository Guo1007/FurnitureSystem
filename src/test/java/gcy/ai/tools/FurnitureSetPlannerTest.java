package gcy.ai.tools;

import gcy.system.entity.pojo.Furniture;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link FurnitureSetPlanner} 单元测试。
 */
class FurnitureSetPlannerTest {

    @Test
    void picksCoreFurnitureBeforeAccessories() {
        List<Furniture> candidates = List.of(
                f(748, "复古床尾凳", "958.71", 1, 30),
                f(660, "带LED镜梳妆台", "1187.53", 1, 30),
                f(760, "实木边框穿衣镜", "141.91", 1, 28),
                f(669, "白色烤漆梳妆台", "1999.41", 1, 28),
                f(471, "奶油风双人床", "1304.29", 0, 0),
                f(460, "松木双人床", "7538.90", 1, 10),
                f(3, "席梦思床垫", "100.00", 1, 0),
                f(5, "衣柜", "500.00", 0, 0),
                f(554, "开放式衣柜", "1551.06", 0, 0),
                f(619, "带USB床头柜", "165.36", 0, 6)
        );

        FurnitureSetPlanner.Plan plan =
                FurnitureSetPlanner.plan("卧室系列", candidates, 5000, Set.of());

        List<String> names = plan.picked().stream().map(Furniture::getFName).toList();
        assertEquals(List.of("奶油风双人床", "席梦思床垫", "衣柜", "带USB床头柜"),
                names.subList(0, 4));
        assertTrue(plan.total().compareTo(BigDecimal.valueOf(5000)) <= 0);
        assertTrue(plan.missingCore().isEmpty());
    }

    @Test
    void doesNotFallBackToAccessoriesWhenCoreIsUnaffordable() {
        List<Furniture> candidates = List.of(
                f(1, "奶油风双人床", "1304.29", 0, 0),
                f(748, "复古床尾凳", "958.71", 1, 30)
        );

        FurnitureSetPlanner.Plan plan =
                FurnitureSetPlanner.plan("卧室系列", candidates, 500, Set.of());

        assertTrue(plan.picked().isEmpty());
        assertFalse(plan.missingCore().isEmpty());
        assertEquals("床", plan.missingCore().get(0).name());
        assertEquals(0, plan.coreMinimum().compareTo(new BigDecimal("1304.29")));
    }

    @Test
    void returnsEmptyWhenPrimaryCoreCannotFit() {
        List<Furniture> candidates = List.of(
                f(1, "奶油风双人床", "1304.29", 0, 0),
                f(3, "席梦思床垫", "100.00", 1, 0),
                f(5, "衣柜", "500.00", 0, 0)
        );

        FurnitureSetPlanner.Plan plan =
                FurnitureSetPlanner.plan("卧室系列", candidates, 1000, Set.of());

        assertTrue(plan.picked().isEmpty());
        assertTrue(plan.missingCore().stream().anyMatch(m -> "床".equals(m.name())));
        assertEquals(0, plan.coreMinimum().compareTo(new BigDecimal("1904.29")));
    }

    @Test
    void keepsPartialCoreSetWhenCompleteSetIsUnaffordable() {
        List<Furniture> candidates = List.of(
                f(1, "奶油风双人床", "1304.29", 0, 0),
                f(3, "席梦思床垫", "100.00", 1, 0),
                f(5, "衣柜", "500.00", 0, 0),
                f(619, "带USB床头柜", "165.36", 0, 6)
        );

        FurnitureSetPlanner.Plan plan =
                FurnitureSetPlanner.plan("卧室系列", candidates, 1600, Set.of());

        List<String> names = plan.picked().stream().map(Furniture::getFName).toList();
        assertEquals(3, names.size());
        assertTrue(names.contains("奶油风双人床"));
        assertTrue(names.contains("席梦思床垫"));
        assertTrue(names.contains("带USB床头柜"));
        assertTrue(plan.missingCore().stream().anyMatch(m -> "衣柜".equals(m.name())));
        assertTrue(plan.total().compareTo(BigDecimal.valueOf(1600)) <= 0);
    }

    @Test
    void prefersCompleteCoreSetOverPremiumPrimaryItem() {
        List<Furniture> candidates = List.of(
                f(460, "松木双人床", "7538.90", 1, 10),
                f(471, "奶油风双人床", "1304.29", 0, 0),
                f(529, "乳胶床垫", "700.56", 1, 23),
                f(569, "实木衣柜", "4530.12", 1, 6),
                f(597, "北欧床头柜", "272.65", 1, 23)
        );

        FurnitureSetPlanner.Plan plan =
                FurnitureSetPlanner.plan("卧室系列", candidates, 8000, Set.of());

        List<Long> ids = plan.picked().stream().map(Furniture::getId).toList();
        assertTrue(ids.contains(471L));
        assertFalse(ids.contains(460L));
        assertTrue(ids.contains(569L));
        assertTrue(plan.missingCore().isEmpty());
        assertTrue(plan.total().compareTo(BigDecimal.valueOf(8000)) <= 0);
    }

    @Test
    void respectsAvoidIds() {
        List<Furniture> candidates = List.of(
                f(1, "奶油风双人床", "1304.29", 0, 0),
                f(2, "橡胶木大床", "1502.48", 0, 0)
        );

        FurnitureSetPlanner.Plan plan =
                FurnitureSetPlanner.plan("卧室系列", candidates, 5000, Set.of(1L));

        assertEquals(1, plan.picked().size());
        assertEquals(2L, plan.picked().get(0).getId());
    }

    @Test
    void dedupesAccessoryCategories() {
        List<Furniture> candidates = List.of(
                f(471, "奶油风双人床", "1304.29", 0, 0),
                f(3, "席梦思床垫", "100.00", 1, 0),
                f(5, "衣柜", "500.00", 0, 0),
                f(619, "带USB床头柜", "165.36", 0, 6),
                f(10, "简约梳妆台", "600.00", 0, 0),
                f(11, "轻奢梳妆台", "700.00", 0, 0),
                f(12, "实木边框穿衣镜", "141.91", 0, 0),
                f(13, "可旋转穿衣镜", "150.00", 0, 0)
        );

        FurnitureSetPlanner.Plan plan =
                FurnitureSetPlanner.plan("卧室系列", candidates, 5000, Set.of());

        long vanityCount = plan.picked().stream()
                .filter(f -> f.getFName().contains("梳妆台")).count();
        long mirrorCount = plan.picked().stream()
                .filter(f -> f.getFName().contains("镜")).count();
        assertEquals(1, vanityCount);
        assertEquals(1, mirrorCount);
        assertTrue(plan.picked().size() <= 6);
    }

    @Test
    void neverExceedsBudget() {
        List<Furniture> candidates = List.of(
                f(748, "复古床尾凳", "958.71", 1, 30),
                f(660, "带LED镜梳妆台", "1187.53", 1, 30),
                f(471, "奶油风双人床", "1304.29", 0, 0),
                f(3, "席梦思床垫", "100.00", 1, 0),
                f(5, "衣柜", "500.00", 0, 0),
                f(619, "带USB床头柜", "165.36", 0, 6)
        );

        for (int budget : new int[]{500, 1000, 2000, 5000, 10000}) {
            FurnitureSetPlanner.Plan plan =
                    FurnitureSetPlanner.plan("卧室系列", candidates, budget, Set.of());
            assertTrue(plan.total().compareTo(BigDecimal.valueOf(budget)) <= 0,
                    "budget=" + budget + ", total=" + plan.total());
        }
    }

    @Test
    void singleBedPreferenceExcludesDoubleAndNeutralBedsWithoutMattressFallback() {
        List<Furniture> candidates = List.of(
                f(471, "奶油风双人床", "1304.29", 1, 20),
                f(479, "松木床", "2457.31", 1, 15),
                f(480, "儿童上下床", "2285.75", 1, 10),
                f(457, "黑胡桃木大床", "3473.24", 0, 5),
                f(3, "席梦思床垫", "100.00", 1, 30),
                f(5, "衣柜", "500.00", 0, 10)
        );

        FurnitureSetPlanner.Plan plan = FurnitureSetPlanner.plan(
                "卧室系列", candidates, List.of(), 8000, Set.of(),
                List.of("衣柜"), FurnitureSetPlanner.BedPreference.SINGLE);

        assertTrue(plan.picked().isEmpty());
        assertEquals(BigDecimal.ZERO, plan.total());
        assertFalse(plan.unmetRequirements().isEmpty());
        assertTrue(plan.unmetRequirements().stream()
                .anyMatch(u -> u.name().contains("单人") && u.reason().contains("单人")));
    }

    @Test
    void singleBedPreferencePicksExplicitSingleBedAndDoublePicksDoubleBed() {
        List<Furniture> candidates = List.of(
                f(471, "奶油风双人床", "1304.29", 1, 20),
                f(479, "松木床", "1100.00", 1, 18),
                f(901, "北欧实木单人床", "1400.00", 0, 5),
                f(3, "席梦思床垫", "100.00", 1, 0),
                f(5, "衣柜", "500.00", 0, 0)
        );

        FurnitureSetPlanner.Plan singlePlan = FurnitureSetPlanner.plan(
                "卧室系列", candidates, List.of(), 5000, Set.of(),
                List.of(), FurnitureSetPlanner.BedPreference.SINGLE);
        assertTrue(singlePlan.unmetRequirements().isEmpty());
        assertEquals(901L, singlePlan.picked().get(0).getId());
        assertTrue(singlePlan.picked().stream().noneMatch(item -> item.getId() == 471L || item.getId() == 479L));

        FurnitureSetPlanner.Plan doublePlan = FurnitureSetPlanner.plan(
                "卧室系列", candidates, List.of(), 5000, Set.of(),
                List.of(), FurnitureSetPlanner.BedPreference.DOUBLE);
        assertTrue(doublePlan.unmetRequirements().isEmpty());
        assertEquals(471L, doublePlan.picked().get(0).getId());
    }

    @Test
    void mergesCoreRequiredItemsAndDeduplicatesCrossSeriesRequiredItems() {
        List<Furniture> bedroom = List.of(
                f(471, "奶油风双人床", "1304.29", 0, 0),
                f(3, "席梦思床垫", "100.00", 1, 0),
                f(5, "衣柜", "500.00", 1, 50),
                f(569, "实木衣柜", "2000.00", 0, 5),
                f(8, "床头柜", "200.00", 0, 0),
                f(660, "带LED镜梳妆台", "600.00", 1, 30),
                f(669, "白色烤漆梳妆台", "700.00", 1, 20)
        );
        List<Furniture> study = List.of(
                f(809, "玻璃电脑桌", "618.15", 1, 25),
                f(4, "书桌", "90.00", 0, 0)
        );

        FurnitureSetPlanner.Plan plan = FurnitureSetPlanner.plan(
                "卧室系列", bedroom, study, 8000, Set.of(),
                List.of("实木衣柜", "电脑桌", "书桌", "梳妆台", "床"),
                FurnitureSetPlanner.BedPreference.ANY);

        assertTrue(plan.unmetRequirements().isEmpty());
        List<Long> ids = plan.picked().stream().map(Furniture::getId).toList();
        assertEquals(ids.size(), Set.copyOf(ids).size());
        assertTrue(ids.contains(471L));
        assertTrue(ids.contains(569L));
        assertFalse(ids.contains(5L));
        assertEquals(1, plan.picked().stream().filter(i -> i.getFName().contains("衣柜")).count());
        assertEquals(1, plan.picked().stream().filter(i -> i.getFName().contains("电脑桌") || i.getFName().contains("书桌")).count());
        assertTrue(ids.contains(809L));
        assertEquals(1, plan.picked().stream().filter(i -> i.getFName().contains("梳妆台")).count());
        assertEquals(0, sumPrices(plan.picked()).compareTo(plan.total()));
    }

    @Test
    void matchesQualifiedKeywordPreciselyWithoutBroadCategoryFallback() {
        List<Furniture> bedroom = List.of(
                f(471, "奶油风双人床", "1304.29", 0, 0),
                f(5, "衣柜", "500.00", 0, 0)
        );
        List<Furniture> study = List.of(
                f(809, "玻璃电脑桌", "618.15", 1, 25)
        );

        FurnitureSetPlanner.Plan unmetPlan = FurnitureSetPlanner.plan(
                "卧室系列", bedroom, study, 8000, Set.of(),
                List.of("电动升降电脑桌"), FurnitureSetPlanner.BedPreference.ANY);
        assertTrue(unmetPlan.picked().isEmpty());
        assertEquals(1, unmetPlan.unmetRequirements().size());
        assertEquals("电动升降电脑桌", unmetPlan.unmetRequirements().get(0).name());

        List<Furniture> studyWithLift = List.of(
                f(809, "玻璃电脑桌", "618.15", 1, 25),
                f(834, "电动升降书桌", "1701.40", 0, 10)
        );
        FurnitureSetPlanner.Plan matchedPlan = FurnitureSetPlanner.plan(
                "卧室系列", bedroom, studyWithLift, 8000, Set.of(),
                List.of("电动升降电脑桌"), FurnitureSetPlanner.BedPreference.ANY);
        assertTrue(matchedPlan.unmetRequirements().isEmpty());
        assertTrue(matchedPlan.picked().stream().anyMatch(i -> i.getId() == 834L));
        assertTrue(matchedPlan.picked().stream().noneMatch(i -> i.getId() == 809L));
    }

    @Test
    void tightBudgetPrioritizesMandatoryItemsOverOptionalCoreItems() {
        List<Furniture> bedroom = List.of(
                f(471, "奶油风双人床", "1304.29", 0, 0),
                f(3, "席梦思床垫", "300.00", 1, 0),
                f(5, "衣柜", "500.00", 0, 0),
                f(8, "床头柜", "250.00", 0, 0)
        );
        List<Furniture> study = List.of(
                f(809, "玻璃电脑桌", "618.15", 1, 25)
        );

        // 强制项最低合计 1304.29 + 500 + 618.15 = 2422.44 <= 2500；全核心+电脑桌 = 2972.44 > 2500
        FurnitureSetPlanner.Plan tightPlan = FurnitureSetPlanner.plan(
                "卧室系列", bedroom, study, 2500, Set.of(),
                List.of("衣柜", "电脑桌"), FurnitureSetPlanner.BedPreference.ANY);
        assertTrue(tightPlan.unmetRequirements().isEmpty());
        List<Long> ids = tightPlan.picked().stream().map(Furniture::getId).toList();
        assertTrue(ids.containsAll(List.of(471L, 5L, 809L)));
        assertTrue(tightPlan.missingCore().stream().anyMatch(m -> "床垫".equals(m.name())));
        assertTrue(tightPlan.missingCore().stream().anyMatch(m -> "床头柜".equals(m.name())));
        assertTrue(tightPlan.total().compareTo(BigDecimal.valueOf(2500)) <= 0);

        FurnitureSetPlanner.Plan impossiblePlan = FurnitureSetPlanner.plan(
                "卧室系列", bedroom, study, 2000, Set.of(),
                List.of("衣柜", "电脑桌"), FurnitureSetPlanner.BedPreference.ANY);
        assertTrue(impossiblePlan.picked().isEmpty());
        assertEquals(BigDecimal.ZERO, impossiblePlan.total());
        assertFalse(impossiblePlan.unmetRequirements().isEmpty());
    }

    @Test
    void enforcesStrict85PercentAccessoryLimitAndMaxItemsDoesNotDropMandatory() {
        List<Furniture> bedroom = List.of(
                f(471, "奶油风双人床", "600.00", 0, 0),
                f(748, "复古床尾凳", "250.01", 1, 30),
                f(760, "实木边框穿衣镜", "250.00", 0, 10)
        );

        // 预算 1000，85% 线 = 850.00；床尾凳加入后 850.01 超线跳过，穿衣镜正好 850.00 可入
        FurnitureSetPlanner.Plan capPlan = FurnitureSetPlanner.plan(
                "卧室系列", bedroom, List.of(), 1000, Set.of(),
                List.of(), FurnitureSetPlanner.BedPreference.ANY);
        assertEquals(List.of(471L, 760L), capPlan.picked().stream().map(Furniture::getId).toList());
        assertEquals(0, capPlan.total().compareTo(new BigDecimal("850.00")));

        // 6 件强制/核心项已达 MAX_ITEMS，绝不删减强制项，也不再补配件
        List<Furniture> fullBedroom = List.of(
                f(471, "奶油风双人床", "1000.00", 0, 0),
                f(3, "席梦思床垫", "100.00", 0, 0),
                f(5, "衣柜", "500.00", 0, 0),
                f(8, "床头柜", "200.00", 0, 0),
                f(760, "实木边框穿衣镜", "150.00", 0, 0)
        );
        List<Furniture> other = List.of(
                f(809, "玻璃电脑桌", "600.00", 0, 0),
                f(902, "书椅", "300.00", 0, 0)
        );
        FurnitureSetPlanner.Plan sixMandatoryPlan = FurnitureSetPlanner.plan(
                "卧室系列", fullBedroom, other, 8000, Set.of(),
                List.of("电脑桌", "书椅"), FurnitureSetPlanner.BedPreference.ANY);
        assertEquals(6, sixMandatoryPlan.picked().size());
        assertTrue(sixMandatoryPlan.picked().stream().noneMatch(i -> i.getId() == 760L));
        assertTrue(sixMandatoryPlan.picked().stream().anyMatch(i -> i.getId() == 809L));
        assertTrue(sixMandatoryPlan.picked().stream().anyMatch(i -> i.getId() == 902L));
    }

    private static BigDecimal sumPrices(List<Furniture> items) {
        return items.stream()
                .map(Furniture::getPrice)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
    }

    private static Furniture f(long id, String name, String price, int recommended, int sales) {
        Furniture furniture = new Furniture();
        furniture.setId(id);
        furniture.setFName(name);
        furniture.setPrice(new BigDecimal(price));
        furniture.setStock(10);
        furniture.setIsRecommended(recommended);
        furniture.setSaleCount(sales);
        return furniture;
    }
}