package com.hkuer.hkuer.controller.userface;

import com.hkuer.hkuer.common.Result;
import com.hkuer.hkuer.entity.VO.CommentPage;
import com.hkuer.hkuer.service.userface.CommentService;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class CommentPaginationControllerTest {
    @Test void publicRoutesBindPostRootCursorAndDefaults() throws Exception {
        CommentService service = mock(CommentService.class);
        when(service.pageByPostId(10L, 20, null)).thenReturn(Result.success(new CommentPage<>(List.of(), 0, null, false)));
        when(service.pageReplies(10L, 100L, 10, "opaque")).thenReturn(Result.success(new CommentPage<>(List.of(), 0, null, false)));
        var mvc = MockMvcBuilders.standaloneSetup(new MeshCommentController(service)).build();
        mvc.perform(get("/mesh/public/content/10/comments"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.records").isArray())
                .andExpect(jsonPath("$.data.total").value(0)).andExpect(jsonPath("$.data.hasMore").value(false));
        mvc.perform(get("/mesh/public/content/10/comments/100/replies").param("cursor", "opaque"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.records").isArray());
        verify(service).pageByPostId(10L, 20, null);
        verify(service).pageReplies(10L, 100L, 10, "opaque");
    }

    @Test void legacyPageRoutesUseTheSameBoundedServiceAndPassCustomSize() throws Exception {
        CommentService service = mock(CommentService.class);
        when(service.pageByPostId(10L, 5, "cursor")).thenReturn(Result.success(new CommentPage<>(List.of(), 0, null, false)));
        when(service.pageReplies(10L, 100L, 10, null)).thenReturn(Result.success(new CommentPage<>(List.of(), 0, null, false)));
        var mvc = MockMvcBuilders.standaloneSetup(new CommentController(service)).build();
        mvc.perform(get("/comment/page").param("postId", "10").param("size", "5").param("cursor", "cursor"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.records").isArray());
        mvc.perform(get("/comment/replies").param("postId", "10").param("rootId", "100"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.records").isArray());
        verify(service).pageByPostId(10L, 5, "cursor");
        verify(service).pageReplies(10L, 100L, 10, null);
    }
}
