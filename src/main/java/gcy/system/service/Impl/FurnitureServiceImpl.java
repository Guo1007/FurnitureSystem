package gcy.system.service.Impl;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import gcy.system.entity.dto.Result;
import gcy.system.entity.pojo.Furniture;
import gcy.system.entity.vo.TopFurnitureVO;
import gcy.system.mapper.FurnitureMapper;
import gcy.system.mapper.OrderItemMapper;
import gcy.system.service.IFurnitureService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static gcy.system.utils.RedisConstants.*;

/**
 * 家具服务实现类，详情缓存采用标准 Cache-Aside 策略（随机抖动 TTL 防雪崩 + 空值缓存防穿透）。
 *
 * @author 郭名城
 * @date 2026-07-30
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class FurnitureServiceImpl extends ServiceImpl<FurnitureMapper, Furniture> implements IFurnitureService {

    private final StringRedisTemplate stringRedisTemplate;

    private final FurnitureMapper furnitureMapper;

    private final OrderItemMapper orderItemMapper;

    /**
     * 查询家具详情：缓存优先；未命中回源查库并写入带随机 TTL 的缓存（防雪崩），
     * 不存在的商品写入短 TTL 空值标记（防穿透）。
     */
    @Override
    public Result queryFurnitureById(Long id) {
        String key = CACHE_FURNITURE_KEY + id;
        String furnitureJson = stringRedisTemplate.opsForValue().get(key);
        if (StrUtil.isNotBlank(furnitureJson)) {
            Furniture cached = JSONUtil.toBean(furnitureJson, Furniture.class);
            // 兼容旧版缓存格式：若反序列化后缺少主键则视为失效，回源重建
            if (cached != null && cached.getId() != null) {
                return Result.ok(cached);
            }
        }
        if (furnitureJson != null && furnitureJson.isEmpty()) {
            return Result.fail(404, "该家具不存在，请刷新页面后重新选择！");
        }

        Furniture furniture = getById(id);
        if (furniture == null) {
            stringRedisTemplate.opsForValue().set(key, "", CACHE_NULL_TTL, TimeUnit.MINUTES);
            return Result.fail(404, "该家具不存在，请刷新页面后重新选择！");
        }
        long ttlMinutes = CACHE_FURNITURE_TTL + ThreadLocalRandom.current().nextLong(CACHE_TTL_JITTER_MINUTES + 1);
        stringRedisTemplate.opsForValue().set(key, JSONUtil.toJsonStr(furniture), ttlMinutes, TimeUnit.MINUTES);
        return Result.ok(furniture);
    }

    /**
     * 分页查询家具列表，支持类型、名称、品牌、库存、推荐筛选及价格/销量/最新排序。
     */
    @Override
    public Result getFurnitureByType(Long typeId, Integer current, Integer size,
                                     String fName, String stockStatus, String brand,
                                     String sortBy, String sortOrder,
                                     Integer isRecommended) {
        Page<Furniture> page = new Page<>(current, size);
        LambdaQueryWrapper<Furniture> wrapper = new LambdaQueryWrapper<>();
        if (typeId != null && typeId > 0) {
            wrapper.eq(Furniture::getTypeId, typeId);
        }
        if (StrUtil.isNotBlank(fName)) {
            wrapper.like(Furniture::getFName, fName);
        }
        if (StrUtil.isNotBlank(brand)) {
            wrapper.eq(Furniture::getBrand, brand);
        }
        if (isRecommended != null && isRecommended == 1) {
            wrapper.eq(Furniture::getIsRecommended, 1);
        }
        applyStockStatusFilter(wrapper, stockStatus);
        applySorting(wrapper, sortBy, sortOrder);
        return Result.ok(furnitureMapper.selectPage(page, wrapper));
    }

    /**
     * 查询销量最高的前 N 件家具（热销榜）。
     */
    @Override
    public Result getTopSelling(Integer limit) {
        List<TopFurnitureVO> list = orderItemMapper.selectTopSelling(limit);
        return Result.ok(list);
    }

    /**
     * 应用排序：sortBy 为空或 "default" 时不排序；newest 限近三天创建时间降序，仅 price 受 sortOrder 影响。
     */
    private void applySorting(LambdaQueryWrapper<Furniture> wrapper, String sortBy, String sortOrder) {
        if (StrUtil.isBlank(sortBy) || "default".equals(sortBy)) {
            return;
        }
        boolean asc = "asc".equals(sortOrder);
        switch (sortBy) {
            case "price":
                if (asc) {
                    wrapper.orderByAsc(Furniture::getPrice);
                } else {
                    wrapper.orderByDesc(Furniture::getPrice);
                }
                break;
            case "sales":
                wrapper.orderByDesc(Furniture::getSaleCount);
                break;
            case "newest":
                wrapper.ge(Furniture::getCreateTime, LocalDateTime.now().minusDays(3));
                wrapper.orderByDesc(Furniture::getCreateTime);
                break;
            default:
                break;
        }
    }

    /**
     * 应用库存筛选：in_stock(stock>0)、low_stock(0<stock<10)、out_stock(stock=0)，其它值不筛选。
     */
    public static void applyStockStatusFilter(LambdaQueryWrapper<Furniture> wrapper, String stockStatus) {
        if ("in_stock".equals(stockStatus)) {
            wrapper.gt(Furniture::getStock, 0);
        } else if ("low_stock".equals(stockStatus)) {
            wrapper.gt(Furniture::getStock, 0);
            wrapper.lt(Furniture::getStock, 10);
        } else if ("out_stock".equals(stockStatus)) {
            wrapper.eq(Furniture::getStock, 0);
        }
    }

    /**
     * 查询指定类型下去重后的品牌列表。
     */
    @Override
    public Result getFurnitureBrandsByTypeId(Long id) {
        List<String> brands = furnitureMapper.getFurnitureBrandsByTypeId(id);
        if (brands == null || brands.isEmpty()) {
            return Result.fail("暂未查询到家具品牌！");
        }
        return Result.ok(brands);
    }
}
