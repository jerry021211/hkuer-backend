-- Audit Wave B: add missing hot-path indexes and align report.reason column width

CREATE INDEX idx_attachment_owner_url ON attachment (owner_id, url(255));
CREATE INDEX idx_attachment_url ON attachment (url(255));
CREATE INDEX idx_comment_relation_post ON comment_relation (post_id);
CREATE INDEX idx_comment_relation_parent_re ON comment_relation (parent_re_id);
CREATE INDEX idx_comment_relation_re_user ON comment_relation (re_user_id);
CREATE INDEX idx_post_appeal_post_status ON post_appeal (post_id, status);
CREATE INDEX idx_course_group_course_status ON course_group (course_id, status);
CREATE INDEX idx_course_group_member_user ON course_group_member (user_id);
CREATE INDEX idx_course_bookmark_user_created ON course_bookmark (user_id, created_at);
CREATE INDEX idx_course_review_user_status_created ON course_review (user_id, status, created_at);

ALTER TABLE report MODIFY COLUMN reason VARCHAR(500) NOT NULL;
