package com.hkuer.hkuer.controller.userface;
import com.hkuer.hkuer.common.Result;
import com.hkuer.hkuer.service.userface.CommentService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;
@RestController @RequiredArgsConstructor
public class MeshCommentController {
 private final CommentService comments;
 @GetMapping("/mesh/public/content/{id}/comments")
 public Result comments(@PathVariable long id, @RequestParam(defaultValue="20") Integer size,
                        @RequestParam(required=false) String cursor){
  return comments.pageByPostId(id,size,cursor);
 }
 @GetMapping("/mesh/public/content/{id}/comments/{rootId}/replies")
 public Result replies(@PathVariable long id, @PathVariable long rootId,
                       @RequestParam(defaultValue="10") Integer size,
                       @RequestParam(required=false) String cursor){
  return comments.pageReplies(id,rootId,size,cursor);
 }
}
