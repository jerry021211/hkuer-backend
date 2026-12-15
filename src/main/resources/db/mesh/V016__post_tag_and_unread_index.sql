CREATE TABLE IF NOT EXISTS post_tag (
    tag VARCHAR(30) NOT NULL,
    post_id BIGINT NOT NULL,
    PRIMARY KEY (tag, post_id),
    KEY idx_post_tag_post (post_id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

INSERT IGNORE INTO post_tag (tag, post_id)
SELECT TRIM(jt.tag), m.post_id
FROM post_meta m,
     JSON_TABLE(m.tags, '$[*]' COLUMNS (tag VARCHAR(30) PATH '$')) jt
WHERE m.tags IS NOT NULL
  AND JSON_VALID(m.tags)
  AND TRIM(jt.tag) <> '';

CREATE INDEX idx_notification_user_unread ON notification (user_id, is_read, kind);
