-- HKUer 支付订单业务绑定改造（MySQL 8.x）
-- 执行前请备份 pay_order。历史订单保留为空，仅新订单参与自动业务履行。

-- 1. 预检查：以下查询应返回空集；如有结果，请先人工处理重复订单号。
SELECT order_id, COUNT(*) AS duplicate_count
FROM pay_order
GROUP BY order_id
HAVING COUNT(*) > 1;

SELECT trade_no, COUNT(*) AS duplicate_count
FROM pay_order
WHERE trade_no IS NOT NULL AND trade_no <> ''
GROUP BY trade_no
HAVING COUNT(*) > 1;

-- 空字符串不代表有效平台订单号，先统一为 NULL，避免唯一索引冲突。
UPDATE pay_order SET trade_no = NULL WHERE trade_no = '';

-- 2. 增加服务端可信的用户与业务归属字段。
ALTER TABLE pay_order
    ADD COLUMN user_id VARCHAR(64) NULL COMMENT '下单用户ID' AFTER pay_type,
    ADD COLUMN business_type VARCHAR(32) NULL COMMENT '支付业务类型' AFTER user_id,
    ADD COLUMN business_id BIGINT NULL COMMENT '业务对象ID' AFTER business_type;

-- 3. 如果 SHOW INDEX 已存在同等索引，请跳过对应 ALTER，避免重复索引。
ALTER TABLE pay_order
    ADD UNIQUE KEY uk_pay_order_order_id (order_id),
    ADD UNIQUE KEY uk_pay_order_trade_no (trade_no),
    ADD KEY idx_pay_order_user_business (user_id, business_type, business_id, status);

-- 4. 执行后校验。
SHOW COLUMNS FROM pay_order LIKE 'user_id';
SHOW COLUMNS FROM pay_order LIKE 'business_type';
SHOW COLUMNS FROM pay_order LIKE 'business_id';
SHOW INDEX FROM pay_order;
