package com.hkuer.hkuer.entity.VO;

import java.util.List;

/** A bounded page; the opaque cursor remains valid if the last item is deleted. */
public record CommentPage<T>(List<T> records, long total, String nextCursor, boolean hasMore) {}
