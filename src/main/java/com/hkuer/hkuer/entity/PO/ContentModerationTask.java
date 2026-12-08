package com.hkuer.hkuer.entity.PO;

import lombok.Data;
import java.time.LocalDateTime;

@Data
public class ContentModerationTask {
    private String taskId;
    private Long postId;
    private Long contentVersion;
    private String textSnapshot;
    private String status;
    private Integer attempts;
    private LocalDateTime nextRetryAt;
    private String claimToken;
    private LocalDateTime leaseUntil;
    private String reason;
    private String lastError;
    private String requestId;
}
