package com.hkuer.hkuer.config;

import lombok.RequiredArgsConstructor;
import org.springframework.boot.web.servlet.FilterRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.Ordered;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.cors.CorsConfiguration;
import org.springframework.web.cors.DefaultCorsProcessor;
import org.springframework.web.cors.UrlBasedCorsConfigurationSource;
import org.springframework.web.filter.CorsFilter;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.io.IOException;

/** Runs CORS and CSRF checks before JWT authentication and the account ban interceptor. */
@Configuration
@RequiredArgsConstructor
public class WebConfig implements WebMvcConfigurer {

    private final BanInterceptor banInterceptor;
    private final AdminInterceptor adminInterceptor;
    private final JwtAuthenticationFilter jwtAuthenticationFilter;
    private final CsrfProtectionFilter csrfProtectionFilter;
    private final AllowedOriginSupport allowedOriginSupport;

    /**
     * 白名单路径（无需登录即可访问的接口）
     */
    private static final String[] WHITELIST_PATHS = {
            "/user/csrf",
            "/user/insert", // 注册
            "/user/login", // 登录
            "/user/public-key", // 获取公钥
            "/user/sendverificationcode", // 发送验证码
            "/user/refresh", // 刷新Token
            "/online/count", // 在线人数（可选）
            "/error", // 错误页面
            "/user/logout",
            "/file/upload" // 上传图片接口（允许未登录访问）
    };

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        // 注册封号拦截器；用户身份只能来自 JwtAuthenticationFilter 解析出的 JWT。
        // 检查 Redis 黑名单，如果用户被封号，立即返回 401
        registry.addInterceptor(banInterceptor)
                .addPathPatterns("/**")
                .excludePathPatterns(WHITELIST_PATHS)
                .order(1); // 优先级高
        registry.addInterceptor(adminInterceptor)
                .addPathPatterns("/console/**")
                .order(2);
    }

    @Bean
    public FilterRegistrationBean<JwtAuthenticationFilter> jwtFilter() {
        FilterRegistrationBean<JwtAuthenticationFilter> registration = new FilterRegistrationBean<>();
        registration.setFilter(jwtAuthenticationFilter);
        registration.addUrlPatterns("/*");
        registration.setOrder(1);
        return registration;
    }

    @Bean
    public FilterRegistrationBean<CsrfProtectionFilter> csrfFilter() {
        FilterRegistrationBean<CsrfProtectionFilter> registration = new FilterRegistrationBean<>(csrfProtectionFilter);
        registration.addUrlPatterns("/*");
        registration.setOrder(0);
        return registration;
    }

    @Bean
    public FilterRegistrationBean<CorsFilter> corsFilter() {
        UrlBasedCorsConfigurationSource source = new UrlBasedCorsConfigurationSource();
        CorsConfiguration config = new CorsConfiguration();

        allowedOriginSupport.getAllowedOrigins().forEach(config::addAllowedOrigin);
        config.setAllowCredentials(true);
        config.addAllowedMethod("*");
        config.addAllowedHeader("*");
        config.addExposedHeader("*");

        source.registerCorsConfiguration("/**", config);

        CorsFilter filter = new CorsFilter(source);
        filter.setCorsProcessor(new DefaultCorsProcessor() {
            @Override
            protected String checkOrigin(CorsConfiguration configuration, String origin) {
                // Compare canonical origins, then echo the browser's original spelling.
                return allowedOriginSupport.isOriginAllowed(origin) ? origin : null;
            }

            @Override
            protected void rejectRequest(ServerHttpResponse response) throws IOException {
                CsrfProtectionFilter.reject(response, CsrfProtectionFilter.INVALID_ORIGIN);
            }
        });
        FilterRegistrationBean<CorsFilter> bean = new FilterRegistrationBean<>(filter);
        bean.setOrder(Ordered.HIGHEST_PRECEDENCE);
        return bean;
    }
}
