package com.hkuer.hkuer.moderation;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.hkuer.hkuer.common.Result;
import com.hkuer.hkuer.exception.BusinessException;
import com.hkuer.hkuer.mapper.userface.ContentModerationMapper;
import com.hkuer.hkuer.utils.UserContext;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import java.security.MessageDigest;
import java.util.HexFormat;

@Service
@RequiredArgsConstructor
public class PostSubmissionService {
    private final ContentModerationMapper mapper;
    private final ObjectMapper json;

    @Transactional(propagation = Propagation.MANDATORY)
    public Result replay(String scope, String key, Object payload) {
        if (key == null || key.isBlank()) return null; // Older clients remain compatible.
        if (!key.matches("[a-zA-Z0-9-]{8,64}")) throw new BusinessException("400", "提交标识不正确");
        String hash;
        try { hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(
                json.writer().with(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS).writeValueAsBytes(payload))); }
        catch (Exception e) { throw new IllegalStateException(e); }
        String user = UserContext.getCurrentUserId();
        mapper.beginSubmission(user, scope, key, hash);
        var previous = mapper.lockSubmission(user, scope, key);
        if (!hash.equals(previous.get("payload_hash"))) throw new BusinessException("409", "内容已改变，请重新提交；原提交结果可在我的发布查看");
        if (previous.get("post_id") == null) return null;
        return Result.error(previous.get("result_code").toString(), "内容已保存，请查看审核状态", ((Number)previous.get("post_id")).longValue());
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public void complete(String scope, String key, Result result) {
        if (key != null && !key.isBlank()) mapper.finishSubmission(UserContext.getCurrentUserId(), scope, key,
                Long.parseLong(result.getData().toString()), result.getCode());
    }
}
