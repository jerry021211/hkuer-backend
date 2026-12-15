package com.hkuer.hkuer.moderation;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.hkuer.hkuer.entity.PO.ContentModerationTask;
import com.hkuer.hkuer.entity.PO.Post;
import com.hkuer.hkuer.exception.BusinessException;
import com.hkuer.hkuer.mapper.userface.ContentModerationMapper;
import com.hkuer.hkuer.mapper.userface.PostMapper;
import com.hkuer.hkuer.mapper.userface.UserMapper;
import com.hkuer.hkuer.messaging.InteractionOutboxService;
import com.hkuer.hkuer.service.impl.userface.MeshFeedCacheService;
import com.hkuer.hkuer.service.impl.userface.MeshNotificationService;
import com.hkuer.hkuer.utils.UserContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import java.util.*;
import java.util.concurrent.ThreadLocalRandom;

@Service
@Slf4j
@RequiredArgsConstructor
public class PostModerationService {
    public static final int PENDING = 4;
    public static final int REJECTED = 5;
    public static final String LOCAL_BLOCKED = "LOCAL_BLOCKED";
    private final ContentModerationMapper tasks;
    private final PostMapper posts;
    private final UserMapper users;
    private final InteractionOutboxService outbox;
    private final TransactionTemplate transactions;
    private final ObjectProvider<MeshNotificationService> notifications;
    @org.springframework.beans.factory.annotation.Autowired(required=false) private MeshFeedCacheService feedCache;
    private final com.hkuer.hkuer.mapper.userface.MeshAdminMapper audit;
    private final com.hkuer.hkuer.utils.SnowflakeIdGenerator ids;
    private final com.hkuer.hkuer.service.userface.AdSensitiveWordService adWords;
    @Value("${mesh.moderation.lease-seconds:120}") private int leaseSeconds = 120;
    @Value("${mesh.moderation.max-attempts:5}") private int maxAttempts = 5;

    @Transactional(propagation = Propagation.MANDATORY)
    public void enqueue(Post post, String text) {
        tasks.supersede(post.getId());
        var task = new ContentModerationTask();
        task.setTaskId(UUID.randomUUID().toString().replace("-", ""));
        task.setPostId(post.getId());
        task.setContentVersion(post.getContentVersion());
        task.setTextSnapshot(text);
        var matched = adWords.getAdSensitiveWords(text).stream().sorted().toList();
        task.setStatus(matched.isEmpty() ? "QUEUED" : LOCAL_BLOCKED);
        if (!matched.isEmpty()) {
            task.setReason(truncate("内容命中本地广告关键词：" + String.join("、", matched) + "。请修改后重新提交。", 500));
            if (posts.update(null, new LambdaUpdateWrapper<Post>().eq(Post::getId, post.getId())
                    .eq(Post::getContentVersion, post.getContentVersion()).set(Post::getStatus, REJECTED)) != 1)
                throw new IllegalStateException("本地检查对应的内容已改变");
            post.setStatus(REJECTED);
        }
        tasks.insert(task);
        ModerationProcessLog.committed(task.getStatus(), post.getId(), post.getContentVersion(), task.getTaskId(), null,
                "本地检查完成 matchedCount=" + matched.size());
        // Keep a local review record for reasons/admin review; blocked content never enters the cloud queue.
        if (matched.isEmpty()) outbox.appendModeration(task);
    }

    public ContentModerationTask claim(ModerationMessage message) {
        if (message.taskId() == null || message.postId() <= 0 || message.contentVersion() < 1)
            throw new IllegalArgumentException("Invalid moderation message");
        return transactions.execute(tx -> {
            // Every mutation locks post before task, including edit/admin/recovery.
            Post post = posts.selectByIdForUpdate(message.postId());
            var task = tasks.lock(message.taskId());
            if (task == null) return null;
            if (task.getPostId() != message.postId() || task.getContentVersion() != message.contentVersion())
                throw new IllegalArgumentException("Moderation message does not match task");
            if (!isCurrent(post, task)) {
                if (Set.of("QUEUED", "PROCESSING", "RETRY_WAIT", "NEEDS_ATTENTION").contains(task.getStatus()))
                    tasks.decide(task.getPostId(), task.getContentVersion(), "SUPERSEDED", "内容版本或状态已改变");
                return null;
            }
            String token = UUID.randomUUID().toString().replace("-", "");
            if (tasks.claim(task.getTaskId(), token, leaseSeconds) != 1) return null;
            task.setClaimToken(token);
            task.setAttempts(task.getAttempts() + 1);
            return task;
        });
    }

    public boolean renew(ContentModerationTask task) {
        return tasks.renew(task.getTaskId(), task.getClaimToken(), leaseSeconds) == 1;
    }

    public void finish(ContentModerationTask task, ModerationResult result) {
        transactions.executeWithoutResult(tx -> {
            Post post = posts.selectByIdForUpdate(task.getPostId());
            if (!isCurrent(post, task)) {
                tasks.finish(task.getTaskId(), task.getClaimToken(), "SUPERSEDED", null, null, result.requestId(), 0);
                ModerationProcessLog.committed("RESULT_IGNORED", task.getPostId(), task.getContentVersion(), task.getTaskId(), null, "内容版本或状态已改变");
                return;
            }
            String state;
            String userReason = null;
            Integer target = null;
            switch (result.outcome()) {
                case PASS -> { state = "APPROVED"; target = Boolean.TRUE.equals(post.getAdReviewRequired()) ? 3 : 1; }
                case REJECT -> { state = "REJECTED"; target = REJECTED; userReason = truncate(result.reason(), 500); }
                case ERROR -> { state = "NEEDS_ATTENTION"; userReason = "审核暂未完成，已转交人工处理"; }
                default -> {
                    state = task.getAttempts() >= maxAttempts ? "NEEDS_ATTENTION" : "RETRY_WAIT";
                    userReason = state.equals("NEEDS_ATTENTION") ? "审核暂未完成，已转交人工处理" : "审核服务繁忙，系统将自动重试";
                }
            }
            int delay = Math.min(300, 10 * (1 << Math.min(task.getAttempts() - 1, 5))) + ThreadLocalRandom.current().nextInt(6);
            String technicalError = result.outcome() == ModerationResult.Outcome.ERROR || result.outcome() == ModerationResult.Outcome.RETRY
                    ? truncate(result.reason(), 1000) : null;
            if (tasks.finish(task.getTaskId(), task.getClaimToken(), state, userReason, technicalError,
                    truncate(result.requestId(), 128), delay) != 1) {
                ModerationProcessLog.write("RESULT_IGNORED", task.getPostId(), task.getContentVersion(), task.getTaskId(), null, "租约已失效或结果已处理");
                return; // Expired owner cannot publish.
            }
            if (target != null) {
                int changed = posts.update(null, new LambdaUpdateWrapper<Post>().eq(Post::getId, post.getId())
                        .eq(Post::getContentVersion, task.getContentVersion()).eq(Post::getStatus, PENDING)
                        .set(Post::getStatus, target));
                if (changed != 1) throw new IllegalStateException("审核结果对应的内容已改变");
                if (feedCache != null) feedCache.evictPost(post.getId(),tasks.kind(post.getId()));
                var notice = notifications.getIfAvailable();
                if (notice != null) notice.moderation(post.getId(), null,
                        target == 1 ? "你的内容已发布" : target == 3 ? "内容已完成安全审核，仍需处理广告发布事项" : "你的内容未通过审核",
                        userReason);
            }
            if (state.equals("NEEDS_ATTENTION")) log.error("Moderation needs attention: taskId={}, postId={}", task.getTaskId(), task.getPostId());
            ModerationProcessLog.committed(state, task.getPostId(), task.getContentVersion(), task.getTaskId(), null,
                    "结果已提交 postStatus=" + (target == null ? PENDING : target) + " attempt=" + task.getAttempts()
                    + (state.equals("RETRY_WAIT") ? " retryAfterSeconds=" + delay : "") + " requestId=" + result.requestId());
        });
    }

    static boolean isCurrent(Post post, ContentModerationTask task) {
        return post != null && Objects.equals(post.getContentVersion(), task.getContentVersion())
                && Integer.valueOf(PENDING).equals(post.getStatus());
    }

    @Scheduled(fixedDelayString = "${mesh.moderation.recovery-delay-ms:5000}", initialDelay = 10000)
    public void recover() {
        for (var candidate : tasks.recoverable()) {
            try {
                transactions.executeWithoutResult(tx -> {
                    Post post = posts.selectByIdForUpdate(candidate.getPostId());
                    var task = tasks.lock(candidate.getTaskId());
                    if (task == null) return;
                    if (!isCurrent(post, task)) {
                        if (Set.of("QUEUED", "PROCESSING", "RETRY_WAIT").contains(task.getStatus()))
                            tasks.decide(task.getPostId(), task.getContentVersion(), "SUPERSEDED", "内容版本或状态已改变");
                        return;
                    }
                    if (tasks.requeue(task.getTaskId()) != 1) return;
                    if (task.getAttempts() >= maxAttempts) {
                        tasks.exhausted(task.getTaskId());
                        ModerationProcessLog.committed("NEEDS_ATTENTION", task.getPostId(), task.getContentVersion(), task.getTaskId(), null, "恢复重试次数已用尽");
                        log.error("Moderation recovery exhausted: taskId={}", task.getTaskId());
                    } else {
                        outbox.appendModeration(task);
                        ModerationProcessLog.committed("REQUEUED", task.getPostId(), task.getContentVersion(), task.getTaskId(), null, "恢复任务已安排重新投递");
                    }
                });
            } catch (Exception e) { log.error("Moderation recovery failed: taskId={}", candidate.getTaskId(), e); }
        }
    }

    public Map<String,Object> status(long id) {
        Post post = posts.selectById(id);
        if (post == null) throw new BusinessException("404", "内容不存在");
        String viewer = UserContext.getCurrentUserId();
        if (viewer == null) throw new BusinessException("401", "请先登录");
        boolean own = viewer.equals(post.getAuthorId());
        var user = users.selectById(viewer);
        boolean admin = user != null && Integer.valueOf(1).equals(user.getUsertype());
        if (!own && !admin) throw new BusinessException("403", "只能查看自己的审核状态");
        var task = tasks.current(id, post.getContentVersion());
        String state = switch(post.getStatus()) {
            case 1 -> "PUBLISHED";
            case 2 -> "HIDDEN";
            case 3 -> "AD_REVIEW";
            case 5 -> task != null && LOCAL_BLOCKED.equals(task.getStatus()) ? LOCAL_BLOCKED : "REJECTED";
            default -> task == null ? "NEEDS_ATTENTION" : task.getStatus();
        };
        var result = new LinkedHashMap<String,Object>();
        result.put("postId", Long.toString(id));
        result.put("title", post.getTitle());
        result.put("kind", tasks.kind(id));
        result.put("version", post.getContentVersion());
        result.put("postStatus", post.getStatus());
        result.put("reviewStatus", state);
        String displayReason = task == null ? null : task.getReason();
        if (LOCAL_BLOCKED.equals(state)) {
            result.put("matchedAdWords", adWords.getAdSensitiveWords(task.getTextSnapshot()).stream().sorted().toList());
        } else if ("AD_REVIEW".equals(state)) {
            // The old ad flag has no historical match list. Show matches under current rules,
            // using the saved revision (or legacy body), without claiming these were the original trigger.
            String text = task == null ? Objects.toString(post.getTitle(), "") + " "
                    + org.jsoup.Jsoup.parse(Objects.toString(tasks.content(id), "")).text()
                    : Objects.toString(task.getTextSnapshot(), "");
            var matched = adWords.getAdSensitiveWords(text).stream().sorted().toList();
            result.put("matchedAdWords", matched);
            displayReason = matched.isEmpty()
                    ? "当前文本未检测到广告关键词，但此前的广告待处理状态仍未解除，请联系管理员复核。"
                    : "内容被标记为广告待处理，尚未公开。当前文本匹配到以下广告关键词，请结合上下文检查。";
        } else if ("REJECTED".equals(state) && (displayReason == null || displayReason.isBlank())) {
            displayReason = "内容未通过审核，但暂未提供具体原因，请联系管理员复核。";
        }
        result.put("reason", displayReason);
        result.put("canEdit", own && Set.of(1,3,4,5).contains(post.getStatus()) && tasks.pendingAppeals(id) == 0);
        result.put("canRetry", admin && "NEEDS_ATTENTION".equals(state));
        result.put("canDecide", admin && Set.of(4,5).contains(post.getStatus()));
        if (admin && task != null) {
            result.put("lastError", task.getLastError()); result.put("attempts", task.getAttempts());
            result.put("requestId", task.getRequestId()); result.put("textSnapshot", task.getTextSnapshot());
        }
        return result;
    }

    @Transactional
    public void retry(long id, long version) {
        requireAdmin();
        Post post = posts.selectByIdForUpdate(id);
        if (post == null || !Objects.equals(post.getContentVersion(), version) || post.getStatus() != PENDING)
            throw new BusinessException("409", "内容版本或状态已改变，请刷新");
        var task = tasks.current(id, version);
        if (task == null || tasks.retryManually(task.getTaskId()) != 1)
            throw new BusinessException("409", "当前任务无需重试");
        outbox.appendModeration(task);
        ModerationProcessLog.committed("MANUAL_RETRY", id, version, task.getTaskId(), null, "管理员安排重试");
    }

    public void requireAdmin() {
        String viewer = UserContext.getCurrentUserId();
        var user = viewer == null ? null : users.selectById(viewer);
        if (user == null || !Integer.valueOf(1).equals(user.getUsertype())) throw new BusinessException("403", "需要管理员权限");
    }

    /** Ordinary restore/appeal actions cannot approve an unreviewed revision. */
    public void ensureApproved(long id) {
        Post post = posts.selectById(id);
        if (post == null) throw new BusinessException("404", "内容不存在");
        if (post.getContentVersion() == null || post.getContentVersion() == 0) return; // Pre-migration content.
        var task = tasks.current(id, post.getContentVersion());
        if (task == null || !"APPROVED".equals(task.getStatus()))
            throw new BusinessException("409", "当前版本尚未通过安全审核，请在审核详情中处理");
    }

    @Transactional
    public void decide(long id, long version, boolean approve, String reason) {
        requireAdmin();
        if (reason == null || reason.isBlank() || reason.length() > 500)
            throw new BusinessException("400", "请填写 1–500 字处理理由");
        Post post = posts.selectByIdForUpdate(id);
        if (post == null || !Objects.equals(post.getContentVersion(), version) || !Set.of(4,5).contains(post.getStatus()))
            throw new BusinessException("409", "内容版本或状态已改变，请刷新后重新核对");
        var task = tasks.current(id, version);
        if (task == null) throw new BusinessException("409", "缺少审核快照，不能直接公开");
        if (approve && Set.of("QUEUED", "PROCESSING", "RETRY_WAIT").contains(task.getStatus()))
            throw new BusinessException("409", "安全审核尚未完成，请等待审核结果");
        if (LOCAL_BLOCKED.equals(task.getStatus())) {
            // Clearing a keyword false positive only permits cloud review, never direct publication.
            int target = approve ? PENDING : REJECTED;
            tasks.decide(id, version, approve ? "QUEUED" : LOCAL_BLOCKED, reason.trim());
            posts.update(null, new LambdaUpdateWrapper<Post>().eq(Post::getId,id).set(Post::getStatus,target));
            if (feedCache != null && post.getStatus() != target) feedCache.evictPost(id,tasks.kind(id));
            if (approve) outbox.appendModeration(task);
            ModerationProcessLog.committed(approve ? "LOCAL_RELEASED" : LOCAL_BLOCKED, id, version, task.getTaskId(), null,
                    approve ? "人工解除拦截，等待云审核" : "人工复核未通过");
            audit.audit(ids.nextId(), UserContext.getCurrentUserId(), "post", id, post.getStatus(), target,
                    "v" + version + " 本地关键词复核：" + reason.substring(0, Math.min(440, reason.length())));
            var notice = notifications.getIfAvailable();
            if (notice != null) notice.moderation(id, UserContext.getCurrentUserId(),
                    approve ? "本地关键词复核通过，正在进行安全审核" : "你的内容未通过本地关键词复核", reason.trim());
            return;
        }
        if (!approve && "REJECTED".equals(task.getStatus())) return;
        int target = approve ? (Boolean.TRUE.equals(post.getAdReviewRequired()) ? 3 : 1) : 5;
        tasks.decide(id, version, approve ? "APPROVED" : "REJECTED", reason.trim());
        posts.update(null, new LambdaUpdateWrapper<Post>().eq(Post::getId,id).set(Post::getStatus,target));
        if (feedCache != null && post.getStatus() != target) feedCache.evictPost(id,tasks.kind(id));
        ModerationProcessLog.committed("MANUAL_DECISION", id, version, task.getTaskId(), null, "人工处理 postStatus=" + target);
        audit.audit(ids.nextId(), UserContext.getCurrentUserId(), "post", id, post.getStatus(), target,
                "v" + version + " 人工审核：" + reason.substring(0, Math.min(450, reason.length())));
        var notice = notifications.getIfAvailable();
        if (notice != null) notice.moderation(id, UserContext.getCurrentUserId(),
                approve ? "你的内容已通过人工审核" : "你的内容未通过人工审核", reason.trim());
    }

    private static String truncate(String value, int max) {
        return value == null ? null : value.substring(0, Math.min(value.length(), max));
    }
}
