package com.hkuer.hkuer.controller.userface;

import com.hkuer.hkuer.common.Result;
import com.hkuer.hkuer.moderation.PostModerationService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

@RestController
@RequiredArgsConstructor
public class PostModerationController {
    private final PostModerationService service;

    @GetMapping("/post/{id}/moderation")
    public Result status(@PathVariable long id) { return Result.success(service.status(id)); }

    public record RetryRequest(long version) {}
    public record DecisionRequest(long version, boolean approve, String reason) {}
    @PostMapping("/console/moderation/{id}/decision")
    public Result decide(@PathVariable long id, @RequestBody DecisionRequest request) {
        service.decide(id, request.version(), request.approve(), request.reason());
        return Result.success();
    }
    @PostMapping("/console/moderation/{id}/retry")
    public Result retry(@PathVariable long id, @RequestBody RetryRequest request) {
        service.retry(id, request.version());
        return Result.success();
    }
}
