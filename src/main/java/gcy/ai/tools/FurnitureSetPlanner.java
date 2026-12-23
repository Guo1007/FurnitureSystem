package gcy.ai.tools;

import gcy.system.entity.pojo.Furniture;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * 套装选品器。
 * <p>
 * 原实现按「推荐位 > 销量 > 价格」取前 30 条后贪心累加，排在前面的往往是床尾凳、
 * 穿衣镜、梳妆台这类高销量配件；真正的基础家具要么排在 30 条之外，要么单价过高
 * 被预算检查跳过，最终会配出一套没有床/没有沙发的「配件组合」。
 * </p>
 * <p>
 * 这里改成两段式：先按场景的核心品类各选一件（床、床垫、衣柜、床头柜；
 * 沙发、茶几、电视柜、鞋柜……），再用剩余预算补配件；同一配件品类最多一件，
 * 单套最多 {@link #MAX_ITEMS} 件。核心件本身放不进预算时，返回缺少的品类和
 * 最低价格，由调用方明确告知用户，而不是继续用配件凑数。
 * </p>
 *
 * @author 郭名城
 */
public final class FurnitureSetPlanner {

    /**
     * 单套最多包含的商品件数，避免把剩余预算全塞成配件。
     */
    private static final int MAX_ITEMS = 6;

    /**
     * 预算使用上限比例：达到 85% 就收手，避免为凑满预算硬塞用户不一定需要的小件。
     */
    private static final BigDecimal STOP_RATIO = new BigDecimal("0.85");

    /**
     * 各场景的核心品类，key 为 furniture_type.name。
     * <p>
     * 床的匹配要排除床垫、床头柜、床尾凳——它们名字里都带「床」。
     * 椅子要排除餐椅和沙发，避免把餐厅/客厅的椅子混进书房。
     * </p>
     */
    private static final Map<String, List<CoreGroup>> CORE_GROUPS = Map.of(
            "卧室系列", List.of(
                    new CoreGroup("床", name -> name.contains("床")
                            && !name.contains("床垫")
                            && !name.contains("床头柜")
                            && !name.contains("床尾凳")),
                    new CoreGroup("床垫", name -> name.contains("床垫")),
                    new CoreGroup("衣柜", name -> name.contains("衣柜")),
                    new CoreGroup("床头柜", name -> name.contains("床头柜"))
            ),
            "门厅系列", List.of(
                    new CoreGroup("沙发", name -> name.contains("沙发")),
                    new CoreGroup("茶几", name -> name.contains("茶几")),
                    new CoreGroup("电视柜", name -> name.contains("电视柜")),
                    new CoreGroup("鞋柜", name -> name.contains("鞋柜"))
            ),
            "书房系列", List.of(
                    new CoreGroup("书桌", name -> name.contains("书桌") || name.contains("电脑桌")),
                    new CoreGroup("书柜", name -> name.contains("书柜") || name.contains("书架")),
                    new CoreGroup("椅子", name -> name.contains("椅")
                            && !name.contains("餐椅")
                            && !name.contains("沙发"))
            ),
            "餐厅系列", List.of(
                    new CoreGroup("餐桌", name -> name.contains("餐桌")),
                    new CoreGroup("餐椅", name -> name.contains("餐椅")),
                    new CoreGroup("餐边柜", name -> name.contains("餐边柜"))
            )
    );

    /**
     * 把商品名归到配件品类，用于同类去重（两个梳妆台、两面镜子、两个斗柜只保留一件）。
     */
    private static String categoryKey(String name) {
        if (name.contains("梳妆台")) return "梳妆台";
        if (name.contains("床尾凳")) return "床尾凳";
        if (name.contains("床头柜")) return "床头柜";
        if (name.contains("餐边柜")) return "餐边柜";
        if (name.contains("电视柜")) return "电视柜";
        if (name.contains("鞋柜")) return "鞋柜";
        if (name.contains("衣柜")) return "衣柜";
        if (name.contains("书柜") || name.contains("书架")) return "书柜";
        if (name.contains("书桌") || name.contains("电脑桌")) return "书桌";
        if (name.contains("餐椅")) return "餐椅";
        if (name.contains("椅")) return "椅子";
        if (name.contains("斗柜") || name.contains("储物柜")) return "储物柜";
        if (name.contains("床垫")) return "床垫";
        if (name.contains("镜")) return "镜子";
        if (name.contains("沙发")) return "沙发";
        if (name.contains("茶几")) return "茶几";
        if (name.contains("餐桌")) return "餐桌";
        if (name.contains("床")) return "床";
        return name;
    }

    /**
     * 配件优先级：推荐位 > 销量 > 价格。
     */
    private static final Comparator<Furniture> PREFERENCE =
            Comparator.comparingInt((Furniture f) -> f.getIsRecommended() == null ? 0 : f.getIsRecommended())
                    .reversed()
                    .thenComparing(Comparator.comparingInt(
                            (Furniture f) -> f.getSaleCount() == null ? 0 : f.getSaleCount()).reversed())
                    .thenComparing(FurnitureSetPlanner::priceOf);

    private FurnitureSetPlanner() {
    }

    /**
     * 规划一套家具（无额外约束重载）。
     *
     * @param typeName   场景对应的 furniture_type.name
     * @param candidates 该场景下所有在售商品
     * @param budget     预算上限（元）
     * @param avoidIds   用户明确不要的商品ID
     * @return 选品结果；核心件一件都放不进预算时 picked 为空
     */
    public static Plan plan(String typeName, List<Furniture> candidates, int budget, Set<Long> avoidIds) {
        return plan(typeName, candidates, List.of(), budget, avoidIds, List.of(), BedPreference.ANY);
    }

    /**
     * 规划一套家具（支持床型约束、跨系列必备项与两阶段预算预留）。
     *
     * @param typeName              场景对应的 furniture_type.name
     * @param sceneCandidates       当前场景下的在售商品
     * @param crossSeriesCandidates 其他系列的在售商品，仅用于满足显式必备项
     * @param budget                预算上限（元）
     * @param avoidIds              用户明确不要的商品ID
     * @param requiredItems         用户明确提出必须配齐的商品关键词
     * @param bedPreference         床型偏好（仅含床品类的场景生效）
     * @return 选品结果；存在硬性未满足项时 picked 为空且 unmetRequirements 非空
     */
    public static Plan plan(String typeName,
                            List<Furniture> sceneCandidates,
                            List<Furniture> crossSeriesCandidates,
                            int budget,
                            Set<Long> avoidIds,
                            List<String> requiredItems,
                            BedPreference bedPreference) {
        List<Furniture> safeScene = sceneCandidates == null ? List.of() : sceneCandidates;
        List<Furniture> safeCross = crossSeriesCandidates == null ? List.of() : crossSeriesCandidates;
        Set<Long> safeAvoid = avoidIds == null ? Set.of() : avoidIds;
        BedPreference safeBedPref = bedPreference == null ? BedPreference.ANY : bedPreference;
        List<String> normalizedRequired = normalizeRequiredItems(requiredItems);

        List<CoreGroup> coreGroups = CORE_GROUPS.getOrDefault(typeName, List.of());
        BigDecimal cap = BigDecimal.valueOf(budget);

        // 把用户明确必备项按「归并核心组」与「额外必备组」分流，避免同品类重复选品
        Map<String, List<String>> coreRequiredTokens = new LinkedHashMap<>();
        Map<String, ExtraSpec> extraSpecs = new LinkedHashMap<>();
        for (String token : normalizedRequired) {
            CoreGroup matchedCore = findMatchingCoreGroup(coreGroups, token);
            if (matchedCore != null) {
                coreRequiredTokens.computeIfAbsent(matchedCore.name(), k -> new ArrayList<>()).add(token);
            } else {
                String bucket = categoryKey(token);
                ExtraSpec spec = extraSpecs.computeIfAbsent(bucket, k -> new ExtraSpec(token, new ArrayList<>()));
                spec.tokens().add(token);
            }
        }

        // 先筛选所有核心组并计算全核心最低价，保证任何早退前 coreMinimum 口径一致
        List<GroupCandidates> allCoreCandidates = new ArrayList<>();
        BigDecimal coreMinimum = BigDecimal.ZERO;
        List<UnmetRequirement> unmet = new ArrayList<>();
        for (int idx = 0; idx < coreGroups.size(); idx++) {
            CoreGroup group = coreGroups.get(idx);
            boolean isPrimary = (idx == 0);
            List<String> extraTokens = coreRequiredTokens.getOrDefault(group.name(), List.of());
            boolean explicitRequired = !extraTokens.isEmpty();
            boolean isBedGroup = "床".equals(group.name());

            List<Furniture> items = safeScene.stream()
                    .filter(f -> f.getId() != null && !safeAvoid.contains(f.getId()))
                    .filter(f -> f.getFName() != null && group.matcher().test(f.getFName()))
                    .filter(f -> !isBedGroup || matchesBedPreference(f.getFName(), safeBedPref))
                    .filter(f -> matchesAllTokenKeywords(f.getFName(), extraTokens))
                    .filter(f -> priceOf(f).signum() > 0)
                    .sorted(PREFERENCE)
                    .toList();

            if (items.isEmpty()) {
                if (isPrimary || explicitRequired) {
                    unmet.add(buildCoreUnmet(group.name(), isBedGroup ? safeBedPref : BedPreference.ANY,
                            extraTokens, safeAvoid));
                }
                continue;
            }
            BigDecimal minPrice = items.stream()
                    .map(FurnitureSetPlanner::priceOf)
                    .min(BigDecimal::compareTo)
                    .orElse(BigDecimal.ZERO);
            coreMinimum = coreMinimum.add(minPrice);
            allCoreCandidates.add(new GroupCandidates(group.name(), items, minPrice, isPrimary, explicitRequired, false));
        }

        if (coreGroups.isEmpty() && extraSpecs.isEmpty()) {
            return new Plan(List.of(), BigDecimal.ZERO, List.of(), BigDecimal.ZERO, List.of());
        }

        // 额外必备组先在场景内匹配，找不到再到跨系列在售商品中匹配
        List<GroupCandidates> extraGroups = new ArrayList<>();
        for (ExtraSpec spec : extraSpecs.values()) {
            List<Furniture> items = matchExtraCandidates(safeScene, safeAvoid, spec.tokens());
            if (items.isEmpty() && !safeCross.isEmpty()) {
                items = matchExtraCandidates(safeCross, safeAvoid, spec.tokens());
            }
            if (items.isEmpty()) {
                String suffix = safeAvoid.isEmpty() ? "" : "（已排除指定商品）";
                unmet.add(new UnmetRequirement(spec.displayName(), "在售商品中没有找到匹配商品" + suffix));
                continue;
            }
            BigDecimal minPrice = items.stream()
                    .map(FurnitureSetPlanner::priceOf)
                    .min(BigDecimal::compareTo)
                    .orElse(BigDecimal.ZERO);
            extraGroups.add(new GroupCandidates(spec.displayName(), items, minPrice, false, true, true));
        }

        if (!unmet.isEmpty()) {
            return new Plan(List.of(), BigDecimal.ZERO, List.of(), coreMinimum, List.copyOf(unmet));
        }

        // 划分为强制组（主件 + 显式核心 + 额外必备）与普通核心组（未点名核心件）
        List<GroupCandidates> mandatoryGroups = new ArrayList<>();
        List<GroupCandidates> optionalCoreGroups = new ArrayList<>();
        for (GroupCandidates gc : allCoreCandidates) {
            if (gc.primary() || gc.explicitRequired()) {
                mandatoryGroups.add(gc);
            } else {
                optionalCoreGroups.add(gc);
            }
        }
        mandatoryGroups.addAll(extraGroups);

        if (mandatoryGroups.isEmpty()) {
            return new Plan(List.of(), BigDecimal.ZERO, List.of(), coreMinimum, List.of());
        }

        boolean constrained = !normalizedRequired.isEmpty() || safeBedPref != BedPreference.ANY;
        BigDecimal mandatoryMinimum = BigDecimal.ZERO;
        for (GroupCandidates gc : mandatoryGroups) {
            mandatoryMinimum = mandatoryMinimum.add(gc.minPrice());
        }
        if (constrained && mandatoryMinimum.compareTo(cap) > 0) {
            String mandatoryNames = mandatoryGroups.stream()
                    .map(GroupCandidates::name)
                    .collect(java.util.stream.Collectors.joining("、"));
            unmet.add(new UnmetRequirement("预算不足",
                    String.format("主件与明确必备项（%s）最低合计 ¥%s，超出当前预算 ¥%d，建议提高预算或减少必备项",
                            mandatoryNames, mandatoryMinimum, budget)));
            return new Plan(List.of(), BigDecimal.ZERO, List.of(), coreMinimum, List.copyOf(unmet));
        }

        List<GroupCandidates> allGroups = new ArrayList<>(mandatoryGroups.size() + optionalCoreGroups.size());
        allGroups.addAll(mandatoryGroups);
        allGroups.addAll(optionalCoreGroups);

        // 阶段一：全量带预留选品，保证正常预算下优先配齐全部核心件
        Selection selection = select(allGroups, cap, true);
        boolean allMandatoryPicked = !selection.primaryFailed()
                && selection.pickedMandatoryCount() == mandatoryGroups.size();

        if (!allMandatoryPicked) {
            if (constrained) {
                // 阶段二（有显式约束）：只保强制组预留，普通核心组用剩余预算贪心补齐
                Selection mandatorySel = select(mandatoryGroups, cap, true);
                if (mandatorySel.primaryFailed() || mandatorySel.pickedMandatoryCount() < mandatoryGroups.size()) {
                    unmet.add(new UnmetRequirement("预算不足",
                            String.format("主件与明确必备项最低合计 ¥%s，在预算 ¥%d 内无法同时配齐",
                                    mandatoryMinimum, budget)));
                    return new Plan(List.of(), BigDecimal.ZERO, List.of(), coreMinimum, List.copyOf(unmet));
                }
                selection = fillOptionalGreedily(mandatorySel, optionalCoreGroups, cap);
            } else {
                // 阶段二（无显式约束）：沿用原贪心回退语义，放不下的核心品记入 missingCore
                selection = select(allGroups, cap, false);
                if (selection.primaryFailed()) {
                    return new Plan(List.of(), BigDecimal.ZERO, selection.missing(), coreMinimum, List.of());
                }
            }
        }

        List<Furniture> picked = new ArrayList<>(selection.picked());
        Set<Long> pickedIds = new HashSet<>();
        Set<String> selectedCategories = new HashSet<>();
        for (Furniture f : picked) {
            pickedIds.add(f.getId());
            if (f.getFName() != null && !f.getFName().isBlank()) {
                selectedCategories.add(categoryKey(f.getFName()));
            }
        }
        BigDecimal total = selection.total();

        // 配件补位：严格不超过 min(预算, 85% 预算线)，同类只选一件，MAX_ITEMS 只限制自动配件
        BigDecimal stopLine = cap.min(cap.multiply(STOP_RATIO));
        for (Furniture f : safeScene.stream().sorted(PREFERENCE).toList()) {
            if (picked.size() >= MAX_ITEMS || total.compareTo(stopLine) >= 0) {
                break;
            }
            if (f.getId() == null || pickedIds.contains(f.getId()) || safeAvoid.contains(f.getId())) {
                continue;
            }
            String name = f.getFName();
            if (name == null || name.isBlank() || matchesAnyCoreGroup(coreGroups, name)) {
                continue;
            }
            BigDecimal price = priceOf(f);
            if (price.signum() <= 0 || total.add(price).compareTo(stopLine) > 0) {
                continue;
            }
            if (!selectedCategories.add(categoryKey(name))) {
                continue;
            }
            picked.add(f);
            pickedIds.add(f.getId());
            total = total.add(price);
        }

        return new Plan(List.copyOf(picked), total, selection.missing(), coreMinimum, List.of());
    }

    /**
     * 在给定分组列表里每组选一件。
     */
    private static Selection select(List<GroupCandidates> groups, BigDecimal cap, boolean reserve) {
        List<Furniture> picked = new ArrayList<>();
        BigDecimal total = BigDecimal.ZERO;
        List<MissingCore> missing = new ArrayList<>();
        boolean primaryFailed = false;
        int pickedMandatoryCount = 0;
        for (int idx = 0; idx < groups.size(); idx++) {
            GroupCandidates gc = groups.get(idx);
            BigDecimal reserved = BigDecimal.ZERO;
            if (reserve) {
                for (int j = idx + 1; j < groups.size(); j++) {
                    reserved = reserved.add(groups.get(j).minPrice());
                }
            }
            BigDecimal available = cap.subtract(total).subtract(reserved);
            Furniture chosen = null;
            for (Furniture f : gc.items()) {
                if (priceOf(f).compareTo(available) <= 0) {
                    chosen = f;
                    break;
                }
            }
            if (chosen == null) {
                if (!gc.extra()) {
                    missing.add(new MissingCore(gc.name(), gc.minPrice()));
                }
                if (gc.primary()) {
                    primaryFailed = true;
                }
                continue;
            }
            picked.add(chosen);
            total = total.add(priceOf(chosen));
            if (gc.mandatory()) {
                pickedMandatoryCount++;
            }
        }
        return new Selection(picked, total, List.copyOf(missing), primaryFailed, pickedMandatoryCount);
    }

    /**
     * 强制组选定后，用剩余预算对未点名核心组做贪心补齐。
     */
    private static Selection fillOptionalGreedily(Selection mandatorySel,
                                                  List<GroupCandidates> optionalGroups,
                                                  BigDecimal cap) {
        List<Furniture> picked = new ArrayList<>(mandatorySel.picked());
        BigDecimal total = mandatorySel.total();
        List<MissingCore> missing = new ArrayList<>(mandatorySel.missing());
        for (GroupCandidates gc : optionalGroups) {
            BigDecimal available = cap.subtract(total);
            Furniture chosen = null;
            for (Furniture f : gc.items()) {
                if (priceOf(f).compareTo(available) <= 0) {
                    chosen = f;
                    break;
                }
            }
            if (chosen == null) {
                missing.add(new MissingCore(gc.name(), gc.minPrice()));
                continue;
            }
            picked.add(chosen);
            total = total.add(priceOf(chosen));
        }
        return new Selection(picked, total, List.copyOf(missing), false, mandatorySel.pickedMandatoryCount());
    }

    private static List<String> normalizeRequiredItems(List<String> requiredItems) {
        if (requiredItems == null || requiredItems.isEmpty()) {
            return List.of();
        }
        Set<String> deduped = new LinkedHashSet<>();
        for (String item : requiredItems) {
            if (item == null) {
                continue;
            }
            String trimmed = item.trim();
            if (!trimmed.isEmpty()) {
                deduped.add(trimmed);
            }
        }
        return List.copyOf(deduped);
    }

    private static CoreGroup findMatchingCoreGroup(List<CoreGroup> coreGroups, String token) {
        String tokenCategory = categoryKey(token);
        for (CoreGroup group : coreGroups) {
            if (group.matcher().test(token) || tokenCategory.equals(group.name())) {
                return group;
            }
        }
        return null;
    }

    /**
     * 展开匹配词：仅对通用「电脑桌/书桌」及含该词的同义词互换，不放宽定语。
     */
    static List<String> matchKeywords(String token) {
        Set<String> keywords = new LinkedHashSet<>();
        keywords.add(token);
        if ("电脑桌".equals(token)) {
            keywords.add("书桌");
        } else if ("书桌".equals(token)) {
            keywords.add("电脑桌");
        } else if (token.contains("电脑桌")) {
            keywords.add(token.replace("电脑桌", "书桌"));
        } else if (token.contains("书桌")) {
            keywords.add(token.replace("书桌", "电脑桌"));
        }
        return List.copyOf(keywords);
    }

    private static boolean matchesAllTokenKeywords(String name, List<String> tokens) {
        if (tokens == null || tokens.isEmpty()) {
            return true;
        }
        for (String token : tokens) {
            boolean hit = false;
            for (String kw : matchKeywords(token)) {
                if (name.contains(kw)) {
                    hit = true;
                    break;
                }
            }
            if (!hit) {
                return false;
            }
        }
        return true;
    }

    private static List<Furniture> matchExtraCandidates(List<Furniture> pool,
                                                        Set<Long> avoidIds,
                                                        List<String> tokens) {
        return pool.stream()
                .filter(f -> f.getId() != null && !avoidIds.contains(f.getId()))
                .filter(f -> f.getFName() != null && matchesAllTokenKeywords(f.getFName(), tokens))
                .filter(f -> priceOf(f).signum() > 0)
                .sorted(PREFERENCE)
                .toList();
    }

    private static boolean matchesBedPreference(String name, BedPreference pref) {
        if (pref == null || pref == BedPreference.ANY) {
            return true;
        }
        if (pref == BedPreference.SINGLE) {
            return name.contains("单人")
                    && !name.contains("双人")
                    && !name.contains("大床")
                    && !name.contains("上下床")
                    && !name.contains("高低床")
                    && !name.contains("子母床");
        }
        return (name.contains("双人") || name.contains("大床")) && !name.contains("单人");
    }

    private static UnmetRequirement buildCoreUnmet(String groupName,
                                                   BedPreference bedPref,
                                                   List<String> extraTokens,
                                                   Set<Long> avoidIds) {
        if ("床".equals(groupName) && bedPref == BedPreference.SINGLE) {
            return new UnmetRequirement("床（单人）", "没有找到明确标注单人的床");
        }
        if ("床".equals(groupName) && bedPref == BedPreference.DOUBLE) {
            return new UnmetRequirement("床（双人）", "没有找到明确标注双人的床");
        }
        String label = extraTokens.isEmpty() ? groupName : String.join(" / ", extraTokens);
        String suffix = avoidIds.isEmpty() ? "" : "（已排除指定商品）";
        return new UnmetRequirement(label, "在售商品中没有找到匹配商品" + suffix);
    }

    private static boolean matchesAnyCoreGroup(List<CoreGroup> groups, String name) {
        return groups.stream().anyMatch(group -> group.matcher().test(name));
    }

    private static BigDecimal priceOf(Furniture f) {
        return f.getPrice() == null ? BigDecimal.ZERO : f.getPrice();
    }

    /**
     * 床型偏好约束。
     */
    public enum BedPreference {
        ANY,
        SINGLE,
        DOUBLE
    }

    /**
     * 核心品类。
     */
    private record CoreGroup(String name, Predicate<String> matcher) {
    }

    /**
     * 按类别桶合并后的额外必备项规格。
     */
    private record ExtraSpec(String displayName, List<String> tokens) {
    }

    /**
     * 分组候选。
     */
    private record GroupCandidates(String name, List<Furniture> items, BigDecimal minPrice,
                                   boolean primary, boolean explicitRequired, boolean extra) {
        boolean mandatory() {
            return primary || explicitRequired;
        }
    }

    /**
     * 核心品类选品中间结果。
     */
    private record Selection(List<Furniture> picked, BigDecimal total,
                             List<MissingCore> missing, boolean primaryFailed,
                             int pickedMandatoryCount) {
    }

    /**
     * 预算内没配齐的普通核心品类。
     *
     * @param name         品类名
     * @param minimumPrice 该品类的最低价格
     */
    public record MissingCore(String name, BigDecimal minimumPrice) {
    }

    /**
     * 无法满足的硬性要求。
     *
     * @param name   要求名称
     * @param reason 未满足原因
     */
    public record UnmetRequirement(String name, String reason) {
    }

    /**
     * 选品结果。
     *
     * @param picked            选中的商品，强制项在前、普通核心居中、配件在后
     * @param total             总价
     * @param missingCore       预算内没配齐的普通核心品类
     * @param coreMinimum       配齐全部场景核心品类的最低总价
     * @param unmetRequirements 未满足的硬性要求
     */
    public record Plan(List<Furniture> picked, BigDecimal total,
                       List<MissingCore> missingCore, BigDecimal coreMinimum,
                       List<UnmetRequirement> unmetRequirements) {
        public Plan(List<Furniture> picked, BigDecimal total,
                    List<MissingCore> missingCore, BigDecimal coreMinimum) {
            this(picked, total, missingCore, coreMinimum, List.of());
        }
    }
}