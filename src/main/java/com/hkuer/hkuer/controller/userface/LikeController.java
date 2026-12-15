package com.hkuer.hkuer.controller.userface;

import com.hkuer.hkuer.common.Result;
import com.hkuer.hkuer.ratelimit.RateLimit;
import com.hkuer.hkuer.service.userface.LikeService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/like")
@RequiredArgsConstructor
public class    LikeController {

    private final LikeService likeService;

    @PostMapping("/do")
    @RateLimit(key = "interaction:like", capacity = 60, refillTokens = 60, dimension = RateLimit.Dimension.USER)
    public Result doLike(@RequestParam Long targetId) {
        return likeService.like(targetId);
    }

    @PostMapping("/undo")
    @RateLimit(key = "interaction:like", capacity = 60, refillTokens = 60, dimension = RateLimit.Dimension.USER)
    public Result undoLike(@RequestParam Long targetId) {
        return likeService.unlike(targetId);
    }

    @GetMapping("/is-liked")
    public Result isLiked(@RequestParam Long targetId) {
        return likeService.isLiked(targetId);
    }
}


