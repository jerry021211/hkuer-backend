package com.hkuer.hkuer.entity.DTO;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.Data;

/**
 * 登录响应DTO
 */
@Data
public class LoginResponse {
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String accessToken;
    /** Signed access-token expiration in epoch milliseconds, also available to cookie clients. */
    private Long accessExpiresAt;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String refreshToken;
    @JsonIgnore
    private long refreshExpiresAt;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String tokenType = "bearer";
    private String userId;
    private String username;
    private String nickname;
}
