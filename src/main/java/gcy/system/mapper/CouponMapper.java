package gcy.system.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import gcy.system.entity.pojo.Coupon;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

/**
 * 优惠券模板数据访问层接口。
 * <p>继承 MyBatis-Plus 的 BaseMapper，自动拥有基础 CRUD 能力；软删经由 @TableLogic 自动过滤。</p>
 *
 * @author 郭名城
 * @date 2026-09-20
 */
@Mapper
public interface CouponMapper extends BaseMapper<Coupon> {

    /**
     * 原子递增公开券已领数量（CAS 防超发）。
     * <p>
     * 当 {@code total_count} 为 NULL 或 <= 0（不限量）或 {@code claimed_count < total_count} 时更新成功；
     * 返回 0 说明已被领完或券已停用/删除。
     * </p>
     */
    @Update("UPDATE coupon SET claimed_count = claimed_count + 1 " +
            "WHERE id = #{id} AND deleted = 0 AND status = 1 " +
            "AND (total_count IS NULL OR total_count <= 0 OR claimed_count < total_count)")
    int incrementClaimedCount(@Param("id") Long id);
}
