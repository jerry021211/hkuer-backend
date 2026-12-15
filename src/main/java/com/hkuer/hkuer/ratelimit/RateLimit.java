package com.hkuer.hkuer.ratelimit;

import java.lang.annotation.*;

@Target(ElementType.METHOD)
@Retention(RetentionPolicy.RUNTIME)
@Repeatable(RateLimits.class)
public @interface RateLimit {
    enum Dimension { IP, USER, PARAM }

    String key();
    int capacity();
    int refillTokens();
    long refillPeriodSeconds() default 60;
    Dimension dimension() default Dimension.IP;
    String param() default "";
    String condition() default "";
    String message() default "操作过于频繁，请稍后再试";
}
