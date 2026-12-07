-- 增量迁移脚本：coupon 表新增 claimed_count 字段并按历史公开领取记录回填
-- 适用对象：已初始化旧版表结构的现有数据库（全新建库直接使用 sql/furniture-system.sql 即可）

ALTER TABLE `coupon`
    ADD COLUMN `claimed_count` INT NOT NULL DEFAULT 0 COMMENT '已领取数量（公开领取通过条件更新原子递增）' AFTER `total_count`;

-- 按 user_coupon 历史公开领取记录（source = 0）回填已领数量
UPDATE `coupon` c
LEFT JOIN (
    SELECT `coupon_id`, COUNT(*) AS cnt
    FROM `user_coupon`
    WHERE `source` = 0
    GROUP BY `coupon_id`
) uc ON uc.`coupon_id` = c.`id`
SET c.`claimed_count` = COALESCE(uc.cnt, 0)
WHERE c.`issue_type` = 1;
