CREATE INDEX idx_post_board_feed ON post (board_id, status, is_top DESC, created_at DESC, id DESC);
CREATE INDEX idx_post_global_feed ON post (status, is_top DESC, created_at DESC, id DESC);
