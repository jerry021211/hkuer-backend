package com.hkuer.hkuer.controller.userface;

import com.hkuer.hkuer.annotation.CheckMute;
import com.hkuer.hkuer.common.Result;
import com.hkuer.hkuer.entity.DTO.CommentArticleRequest;
import com.hkuer.hkuer.entity.DTO.CommentReplyRequest;
import com.hkuer.hkuer.ratelimit.RateLimit;
import com.hkuer.hkuer.service.userface.CommentService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/comment")
@RequiredArgsConstructor
public class CommentController {

    private final CommentService commentService;

    @RateLimit(key = "comment:write", capacity = 30, refillTokens = 30, dimension = RateLimit.Dimension.USER)
    @PostMapping("/article")
    @CheckMute(message = "您已被禁言，无法发表评论")
    public Result addArticleComment(@RequestBody CommentArticleRequest request) {
        return commentService.addArticleComment(request);
    }

    @RateLimit(key = "comment:write", capacity = 30, refillTokens = 30, dimension = RateLimit.Dimension.USER)
    @PostMapping("/reply")
    @CheckMute(message = "您已被禁言，无法回复评论")
    public Result addReply(@RequestBody CommentReplyRequest request) {
        return commentService.addReply(request);
    }

    @GetMapping("/list")
    public Result list(@RequestParam Long postId) {
        return commentService.listByPostId(postId);
    }

    @GetMapping("/page")
    public Result page(@RequestParam Long postId,
                       @RequestParam(defaultValue = "20") Integer size,
                       @RequestParam(required = false) String cursor) {
        return commentService.pageByPostId(postId, size, cursor);
    }

    @GetMapping("/replies")
    public Result replies(@RequestParam Long postId, @RequestParam Long rootId,
                          @RequestParam(defaultValue = "10") Integer size,
                          @RequestParam(required = false) String cursor) {
        return commentService.pageReplies(postId, rootId, size, cursor);
    }

    @PostMapping("/delete")
    public Result delete(@RequestParam Long targetId) {
        return commentService.deleteComment(targetId);
    }

    @GetMapping("/by-user")
    public Result listByUser(@RequestParam(defaultValue = "1") Integer pageNo,
                             @RequestParam(defaultValue = "10") Integer pageSize,
                             @RequestParam(required = false) String keyword) {
        int safePage = Math.max(1, Math.min(10000, pageNo == null ? 1 : pageNo));
        int safeSize = Math.max(1, Math.min(50, pageSize == null ? 10 : pageSize));
        return commentService.listByUserId(safePage, safeSize, keyword);
    }

}


