package com.hkuer.hkuer.service.impl.userface;

import com.aliyun.green20220302.Client;
import com.aliyun.green20220302.models.TextModerationRequest;
import com.aliyun.green20220302.models.TextModerationResponse;
import com.aliyun.green20220302.models.TextModerationResponseBody;
import com.aliyun.teautil.models.RuntimeOptions;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.hkuer.hkuer.exception.ContentRiskException;
import com.hkuer.hkuer.exception.BusinessException;
import com.hkuer.hkuer.service.userface.ContentSecurityService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.HashMap;
import java.util.Map;

/**
 * 内容安全服务实现
 * 使用阿里云 Green 2022 进行文本内容安全检测
 */
@Slf4j
@Service
@RequiredArgsConstructor
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(name = "mesh.cloud-mode", havingValue = "aliyun", matchIfMissing = true)
public class ContentSecurityServiceImpl implements ContentSecurityService {

    private final Client greenClient;
    private final ObjectMapper objectMapper = new ObjectMapper();

    @Override
    public boolean checkText(String content) {
        if (content == null || content.isBlank()) return true;
        for (String chunk : com.hkuer.hkuer.moderation.ModerationText.chunks(content)) {
            var result = inspectText(chunk);
            if (result.outcome() == com.hkuer.hkuer.moderation.ModerationResult.Outcome.REJECT)
                throw new ContentRiskException("400", result.reason());
            if (result.outcome() != com.hkuer.hkuer.moderation.ModerationResult.Outcome.PASS)
                throw new BusinessException("503", "内容审核服务暂时不可用，请稍后重试");
        }
        return true;
    }

    @Override
    public com.hkuer.hkuer.moderation.ModerationResult inspectText(String content) {
        var pass = com.hkuer.hkuer.moderation.ModerationResult.Outcome.PASS;
        var retry = com.hkuer.hkuer.moderation.ModerationResult.Outcome.RETRY;
        var error = com.hkuer.hkuer.moderation.ModerationResult.Outcome.ERROR;
        if (content == null || content.isBlank()) return com.hkuer.hkuer.moderation.ModerationResult.pass();
        if (content.codePointCount(0, content.length()) > 600)
            return new com.hkuer.hkuer.moderation.ModerationResult(error, "审核请求文本超过长度限制", null);
        try {
            TextModerationRequest request = new TextModerationRequest();
            request.setService("comment_detection");
            request.setServiceParameters(buildServiceParameters(content));
            RuntimeOptions runtime = new RuntimeOptions();
            runtime.setAutoretry(false); // Durable task retries own the retry budget.
            TextModerationResponse response = greenClient.textModerationWithOptions(request, runtime);
            if (response == null || response.getBody() == null)
                return new com.hkuer.hkuer.moderation.ModerationResult(retry, "审核服务未返回响应", null);
            TextModerationResponseBody body = response.getBody();
            Integer code = body.getCode();
            if (code == null || code != 200) {
                boolean permanent = code != null && (code == 400 || code == 401 || code == 403 || code == 408);
                return new com.hkuer.hkuer.moderation.ModerationResult(permanent ? error : retry,
                        "审核服务错误码：" + code, body.getRequestId());
            }
            if (body.getData() == null)
                return new com.hkuer.hkuer.moderation.ModerationResult(retry, "审核服务未返回结果", body.getRequestId());
            JsonNode dataNode = objectMapper.valueToTree(body.getData());
            if (!dataNode.has("labels") || !dataNode.get("labels").isTextual())
                return new com.hkuer.hkuer.moderation.ModerationResult(error, "审核结果格式不符合约定", body.getRequestId());
            if (!dataNode.get("labels").asText().isBlank())
                return new com.hkuer.hkuer.moderation.ModerationResult(
                        com.hkuer.hkuer.moderation.ModerationResult.Outcome.REJECT,
                        "内容包含违规信息（" + parseReasonTips(dataNode) + "），请修改", body.getRequestId());
            return new com.hkuer.hkuer.moderation.ModerationResult(pass, null, body.getRequestId());
        } catch (com.aliyun.tea.TeaException e) {
            // SDK exceptions can contain credentials or request bodies; retain only the provider error code.
            String code = e.getCode();
            if (code == null || !code.matches("[A-Za-z0-9_.-]{1,120}")) code = "UnknownSdkError";
            boolean permanent = code.startsWith("InvalidAccessKeyId") || code.startsWith("Forbidden")
                    || code.startsWith("SignatureDoesNotMatch") || code.startsWith("InvalidSecurityToken");
            log.warn("内容审核 SDK 错误码：{}", code);
            return new com.hkuer.hkuer.moderation.ModerationResult(permanent ? error : retry,
                    "审核服务 SDK 错误码：" + code, null);
        } catch (Exception e) {
            log.warn("内容审核调用失败：{}", e.getClass().getSimpleName());
            return new com.hkuer.hkuer.moderation.ModerationResult(retry, "审核服务连接失败或超时", null);
        }
    }

    /**
     * 构建参数 JSON
     */
    private String buildServiceParameters(String content) {
        try {
            Map<String, Object> params = new HashMap<>();
            params.put("content", content);
            return objectMapper.writeValueAsString(params);
        } catch (Exception e) {
            // 兜底简单的 JSON 构建
            return "{\"content\":\"" + content.replace("\"", "\\\"") + "\"}";
        }
    }

    /**
     * 辅助方法：解析 reason 字段中的 riskTips (风险提示)
     * reason 示例: "{\"riskLevel\":\"medium\",\"riskTips\":\"辱骂_低俗\",\"riskWords\":\"xx\"}"
     */
    private String parseReasonTips(JsonNode dataNode) {
        String defaultTips = "违规内容";
        try {
            if (dataNode.has("reason")) {
                String reasonJsonStr = dataNode.get("reason").asText();
                if (reasonJsonStr != null && !reasonJsonStr.isEmpty()) {
                    JsonNode reasonNode = objectMapper.readTree(reasonJsonStr);
                    if (reasonNode.has("riskTips")) {
                        return reasonNode.get("riskTips").asText();
                    }
                }
            }
        } catch (Exception e) {
            // 解析失败不影响主流程
        }
        return defaultTips;
    }
}
