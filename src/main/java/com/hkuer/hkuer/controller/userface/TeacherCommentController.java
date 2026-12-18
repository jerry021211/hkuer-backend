package com.hkuer.hkuer.controller.userface;

import com.hkuer.hkuer.annotation.CheckMute;
import com.hkuer.hkuer.common.Result;
import com.hkuer.hkuer.entity.DTO.TeacherCommentInsertRequest;
import com.hkuer.hkuer.service.userface.TeacherCommentService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;

/**
 * 用户评论老师
 */
@Slf4j
@RestController
@RequestMapping("/course-comment")
public class TeacherCommentController {

    @Autowired
    private TeacherCommentService teacherCommentService;

    /**
     * 发表评论（需登录，userId 由后端从上下文获取）
     */
    @CheckMute
    @PostMapping("/add")
    public Result add(@RequestBody TeacherCommentInsertRequest request) {
        try {
            return teacherCommentService.insert(request);
        } catch (Exception e) {
            log.error("发表教师评论失败", e);
            return Result.error("500", "发表评论失败，请稍后重试");
        }
    }

    /**
     * 按教师 ID 分页查询评论，按创建时间倒序
     */
    @GetMapping("/page")
    public Result page(@RequestParam String teacherId,
                       @RequestParam(defaultValue = "1") Integer page,
                       @RequestParam(defaultValue = "10") Integer size) {
        int safePage = Math.max(1, page == null ? 1 : page);
        int safeSize = Math.max(1, Math.min(50, size == null ? 10 : size));
        return teacherCommentService.pageByTeacherId(teacherId, safePage, safeSize);
    }
}
