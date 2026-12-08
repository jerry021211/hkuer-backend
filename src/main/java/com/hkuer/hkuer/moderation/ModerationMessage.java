package com.hkuer.hkuer.moderation;

public record ModerationMessage(String eventId, String taskId, long postId, long contentVersion) {
    public static final String EVENT_TYPE = "POST_MODERATION_REQUESTED";
    public static final String ROUTING_KEY = "moderation.post.requested";
}
