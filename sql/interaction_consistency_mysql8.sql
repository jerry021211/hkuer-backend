-- HKUer 互动数据一致性改造（MySQL 8.x）
-- 执行前：暂停点赞、收藏、评分写入，并先把旧 Redis dirty/queue 数据全部同步到 MySQL。

-- 1. 预检查：以下三条查询必须返回空集；如果有结果，先备份并人工去重。
SELECT user_id, target_id, COUNT(*) AS duplicate_count
FROM post_like
GROUP BY user_id, target_id
HAVING COUNT(*) > 1;

SELECT user_id, target_id, COUNT(*) AS duplicate_count
FROM post_favorite
GROUP BY user_id, target_id
HAVING COUNT(*) > 1;

SELECT user_id, target_id, COUNT(*) AS duplicate_count
FROM ratings
GROUP BY user_id, target_id
HAVING COUNT(*) > 1;

-- 2. 重新以事实表计算聚合字段。
UPDATE post p
LEFT JOIN (
    SELECT target_id, COUNT(*) AS count_value
    FROM post_like
    GROUP BY target_id
) likes ON likes.target_id = p.id
LEFT JOIN (
    SELECT target_id, COUNT(*) AS count_value
    FROM post_favorite
    GROUP BY target_id
) favorites ON favorites.target_id = p.id
SET p.like_num = COALESCE(likes.count_value, 0),
    p.fav_num = COALESCE(favorites.count_value, 0);

UPDATE teacher t
LEFT JOIN (
    SELECT target_id, SUM(score) AS total_score, COUNT(*) AS rating_count
    FROM ratings
    GROUP BY target_id
) summary ON summary.target_id = t.id
SET t.total_score = COALESCE(summary.total_score, 0),
    t.rating_count = COALESCE(summary.rating_count, 0),
    t.average_rating = CASE
        WHEN COALESCE(summary.rating_count, 0) = 0 THEN 0
        ELSE ROUND(summary.total_score / summary.rating_count, 2)
    END;

-- 3. 如果 SHOW INDEX 已存在同等索引，请跳过对应 ALTER，避免重复索引。
ALTER TABLE post_like
    ADD UNIQUE KEY uk_post_like_user_target (user_id, target_id),
    ADD KEY idx_post_like_target_user (target_id, user_id);

ALTER TABLE post_favorite
    ADD UNIQUE KEY uk_post_favorite_user_target (user_id, target_id),
    ADD KEY idx_post_favorite_target_user (target_id, user_id);

ALTER TABLE ratings
    ADD UNIQUE KEY uk_ratings_user_target (user_id, target_id),
    ADD KEY idx_ratings_target_user (target_id, user_id);

-- 4. Transactional Outbox。
CREATE TABLE IF NOT EXISTS outbox_event (
    event_id CHAR(32) NOT NULL,
    aggregate_type VARCHAR(32) NOT NULL,
    aggregate_id VARCHAR(64) NOT NULL,
    event_type VARCHAR(64) NOT NULL,
    routing_key VARCHAR(128) NOT NULL,
    payload JSON NOT NULL,
    status VARCHAR(16) NOT NULL DEFAULT 'NEW',
    retry_count INT NOT NULL DEFAULT 0,
    next_retry_at DATETIME(3) NOT NULL,
    last_error VARCHAR(1000) NULL,
    created_at DATETIME(3) NOT NULL,
    published_at DATETIME(3) NULL,
    PRIMARY KEY (event_id),
    KEY idx_outbox_pending (status, next_retry_at, created_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 5. 浏览量批次幂等记录。
CREATE TABLE IF NOT EXISTS view_count_flush_batch (
    batch_id CHAR(32) NOT NULL,
    item_count INT NOT NULL,
    total_delta BIGINT NOT NULL,
    applied_at DATETIME(3) NOT NULL,
    PRIMARY KEY (batch_id),
    KEY idx_view_batch_applied_at (applied_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

-- 6. 执行后校验。
SELECT COUNT(*) AS pending_outbox FROM outbox_event WHERE status = 'NEW';
SELECT COUNT(*) AS view_batches FROM view_count_flush_batch;
