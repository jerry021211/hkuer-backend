ALTER TABLE post
    ADD COLUMN content_version bigint NOT NULL DEFAULT 0,
    ADD COLUMN ad_review_required boolean NOT NULL DEFAULT false;
UPDATE post SET ad_review_required = true WHERE status = 3;
ALTER TABLE post_appeal ADD COLUMN content_version bigint NOT NULL DEFAULT 0;
ALTER TABLE outbox_event ADD INDEX idx_outbox_moderation(aggregate_id, event_type, status);

CREATE TABLE content_moderation_task (
    task_id char(32) PRIMARY KEY,
    post_id bigint NOT NULL,
    content_version bigint NOT NULL,
    text_snapshot mediumtext NOT NULL,
    status varchar(24) NOT NULL,
    attempts int NOT NULL DEFAULT 0,
    next_retry_at datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    claim_token char(32),
    lease_until datetime(3),
    reason varchar(500),
    last_error varchar(1000),
    request_id varchar(128),
    created_at datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    updated_at datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    UNIQUE KEY uk_moderation_version(post_id, content_version),
    KEY idx_moderation_retry(status, next_retry_at),
    KEY idx_moderation_lease(status, lease_until)
) ENGINE=InnoDB;

CREATE TABLE post_submission (
    user_id varchar(64) NOT NULL,
    scope varchar(16) NOT NULL,
    request_key varchar(64) NOT NULL,
    payload_hash char(64) NOT NULL,
    post_id bigint,
    result_code varchar(16),
    created_at datetime NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY(user_id, scope, request_key)
) ENGINE=InnoDB;
