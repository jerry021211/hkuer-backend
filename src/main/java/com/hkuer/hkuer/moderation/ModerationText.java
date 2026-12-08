package com.hkuer.hkuer.moderation;

import java.util.ArrayList;
import java.util.List;

/** TextModeration accepts at most 600 characters; overlap preserves boundary context. */
public final class ModerationText {
    private ModerationText() {}
    public static List<String> chunks(String text) {
        int[] points = text.codePoints().toArray();
        List<String> chunks = new ArrayList<>();
        for (int start = 0; start < points.length; start += 540) {
            int length = Math.min(600, points.length - start);
            chunks.add(new String(points, start, length));
            if (start + length == points.length) break;
        }
        return chunks;
    }
}
