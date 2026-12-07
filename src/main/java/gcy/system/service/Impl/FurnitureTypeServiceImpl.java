package gcy.system.service.Impl;

import cn.hutool.core.util.StrUtil;
import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import gcy.system.entity.dto.Result;
import gcy.system.entity.pojo.FurnitureType;
import gcy.system.mapper.FurnitureTypeMapper;
import gcy.system.service.IFurnitureTypeService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static gcy.system.utils.RedisConstants.*;

/**
 * 家具类型服务实现类（标准 Cache-Aside 缓存）。
 *
 * @author 郭名城
 * @date 2026-07-30
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class FurnitureTypeServiceImpl extends ServiceImpl<FurnitureTypeMapper, FurnitureType> implements IFurnitureTypeService {

    private final StringRedisTemplate stringRedisTemplate;

    /**
     * 查询家具类型列表：缓存优先；未命中查库回写并附加随机 TTL，无数据时写空值标记防穿透。
     */
    @Override
    public Result queryFurnitureTypeList() {
        String key = CACHE_FURNITURE_TYPE_KEY;
        String cacheTypeList = stringRedisTemplate.opsForValue().get(key);
        if (StrUtil.isNotBlank(cacheTypeList)) {
            return Result.ok(JSONUtil.toList(cacheTypeList, FurnitureType.class));
        }
        if (cacheTypeList != null) {
            return Result.ok(Collections.emptyList());
        }

        List<FurnitureType> typeList = list();
        if (typeList == null || typeList.isEmpty()) {
            stringRedisTemplate.opsForValue().set(key, "", CACHE_NULL_TTL, TimeUnit.MINUTES);
            return Result.ok(Collections.emptyList());
        }
        long ttlMinutes = CACHE_FURNITURE_TTL + ThreadLocalRandom.current().nextLong(CACHE_TTL_JITTER_MINUTES + 1);
        stringRedisTemplate.opsForValue().set(key, JSONUtil.toJsonStr(typeList), ttlMinutes, TimeUnit.MINUTES);
        return Result.ok(typeList);
    }
}
