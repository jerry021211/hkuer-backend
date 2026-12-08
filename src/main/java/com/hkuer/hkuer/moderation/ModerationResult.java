package com.hkuer.hkuer.moderation;

public record ModerationResult(Outcome outcome, String reason, String requestId) {
    public enum Outcome { PASS, REJECT, RETRY, ERROR }
    public static ModerationResult pass() { return new ModerationResult(Outcome.PASS, null, null); }
}
