package com.hkuer.hkuer.config;

import com.hkuer.hkuer.entity.PO.User;
import com.hkuer.hkuer.mapper.userface.UserMapper;
import com.hkuer.hkuer.utils.UserContext;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.HandlerInterceptor;

import java.io.IOException;

/** Defense-in-depth admin authorization check for Spring MVC decoded /console/** routes. */
@Component
@RequiredArgsConstructor
public class AdminInterceptor implements HandlerInterceptor {

    private final UserMapper userMapper;

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) throws IOException {
        String userId = UserContext.getCurrentUserId();
        if (userId == null || userId.isBlank()) {
            writeJson(response, HttpServletResponse.SC_UNAUTHORIZED, "401", "未登录或Token无效");
            return false;
        }
        User user = userMapper.selectById(userId);
        if (user == null || !Integer.valueOf(1).equals(user.getUsertype())) {
            writeJson(response, HttpServletResponse.SC_FORBIDDEN, "403", "权限不足，仅管理员可访问");
            return false;
        }
        return true;
    }

    private void writeJson(HttpServletResponse response, int status, String code, String msg) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write("{\"code\":\"" + code + "\",\"msg\":\"" + msg + "\",\"message\":\"" + msg + "\",\"data\":null}");
        response.getWriter().flush();
    }
}
