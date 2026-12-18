package com.hkuer.hkuer.controller.userface;

import com.hkuer.hkuer.common.Result;
import com.hkuer.hkuer.entity.DTO.CreateOrderRequest;
import com.hkuer.hkuer.ratelimit.RateLimit;
import com.hkuer.hkuer.service.userface.PayService;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.web.bind.annotation.*;

import java.util.HashMap;
import java.util.Map;

/**
 * 支付控制器
 */
@Slf4j
@RestController
@RequestMapping("/api/pay")
@RequiredArgsConstructor
public class PayController {

    private final PayService payService;

    @RateLimit(key = "pay:create", capacity = 10, refillTokens = 10, dimension = RateLimit.Dimension.USER)
    @PostMapping("/createOrder")
    public Result createOrder(@RequestBody CreateOrderRequest request,
            HttpServletRequest httpRequest) {
        String clientIp = httpRequest.getRemoteAddr();
        log.info("创建支付订单，业务类型: {}, 业务ID: {}, 支付方式: {}, 客户端IP: {}",
                request.getBusinessType(), request.getBusinessId(), request.getPayType(), clientIp);
        return payService.createOrder(request, clientIp);
    }

    @RateLimit(key = "pay:notify", capacity = 120, refillTokens = 120, dimension = RateLimit.Dimension.IP)
    @RequestMapping(value = "/notify", method = {RequestMethod.POST, RequestMethod.GET})
    public String notify(HttpServletRequest request) {
        Map<String, String> params = new HashMap<>();
        request.getParameterMap().forEach((key, values) -> {
            if (values != null && values.length > 0) {
                params.put(key, values[0]);
            }
        });

        log.info("[支付回调] Method={}, IP={}, out_trade_no={}, trade_status={}",
                request.getMethod(), request.getRemoteAddr(), params.get("out_trade_no"), params.get("trade_status"));

        if (params.isEmpty()) {
            log.warn("[支付回调] 参数为空");
        }

        try {
            String result = payService.handleNotify(params);
            log.info("[支付回调] 处理结果: {}", result);
            return result;
        } catch (Exception e) {
            log.error("[支付回调] 处理异常", e);
            return "fail";
        }
    }

    @GetMapping("/queryOrder")
    public Result queryOrder(@RequestParam String orderId) {
        return payService.queryOrder(orderId);
    }
}
