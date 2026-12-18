package com.hkuer.hkuer.service.impl.userface;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.hkuer.hkuer.common.Result;
import com.hkuer.hkuer.entity.DTO.LoginRequest;
import com.hkuer.hkuer.entity.DTO.LoginResponse;
import com.hkuer.hkuer.entity.DTO.UpdateProfileRequest;
import com.hkuer.hkuer.entity.DTO.UserInsertRequest;
import com.hkuer.hkuer.entity.PO.User;
import com.hkuer.hkuer.entity.VO.UserListResponse;
import com.hkuer.hkuer.entity.VO.UserMetaResponse;
import com.hkuer.hkuer.entity.VO.ProfileResponse;
import com.hkuer.hkuer.entity.VO.UserTypeResponse;
import com.hkuer.hkuer.exception.BusinessException;
import com.hkuer.hkuer.mapper.userface.UserMapper;
import com.hkuer.hkuer.service.userface.AliyunMailService;
import com.hkuer.hkuer.service.userface.AttachmentService;
import com.hkuer.hkuer.service.userface.BanService;
import com.hkuer.hkuer.service.userface.MuteService;
import com.hkuer.hkuer.service.userface.UserService;
import com.hkuer.hkuer.utils.JwtUtil;
import com.hkuer.hkuer.utils.RSAUtils;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import com.hkuer.hkuer.service.userface.AuthSessionService;
import com.hkuer.hkuer.service.userface.AuthSessionService.Session;
import com.hkuer.hkuer.service.userface.OnlineService;
import io.jsonwebtoken.Claims;
import org.springframework.context.annotation.Lazy;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;

import java.security.KeyPair;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;
import java.util.concurrent.TimeUnit;

@Service
@Slf4j
@RequiredArgsConstructor
public class UserServiceImpl implements UserService {

    private final UserMapper userMapper;
    private final com.hkuer.hkuer.mapper.userface.MeshAccountMapper meshAccountMapper;
    private final JwtUtil jwtUtil;
    private final AliyunMailService aliyunMailService;
    private final StringRedisTemplate stringRedisTemplate;
    private final AttachmentService attachmentService;
    @Lazy
    private final MuteService muteService;
    @Lazy
    private final BanService banService;
    private final BCryptPasswordEncoder passwordEncoder = new BCryptPasswordEncoder();

    private final AuthSessionService authSessionService;
    private final OnlineService onlineService;

    // RSA密钥对（启动时生成）
    private static KeyPair keyPair;

    static {
        try {
            keyPair = RSAUtils.generateKeyPair();
            log.info("RSA密钥对已生成");
        } catch (Exception e) {
            log.error("生成RSA密钥对失败", e);
        }
    }

    @Override
    @Transactional
    public Result insertUser(UserInsertRequest request) {
        // 验证必填字段
        if (request.getEmail() == null || request.getEmail().trim().isEmpty()) {
            throw new BusinessException("400", "邮箱不能为空");
        }
        if (request.getVerificationCode() == null || request.getVerificationCode().trim().isEmpty()) {
            throw new BusinessException("400", "验证码不能为空");
        }

        // 检查用户名是否已存在
        User existingUser = userMapper.selectOne(new QueryWrapper<User>().eq("username", request.getUsername()));
        if (existingUser != null) {
            throw new BusinessException("400", "用户名已存在");
        }

        // 检查邮箱是否已被注册（已设置密码的记录表示正式注册用户）
        String normalizedEmail = request.getEmail().trim().toLowerCase(Locale.ROOT);
        User existingEmail = userMapper.selectOne(new QueryWrapper<User>()
                .eq("email", request.getEmail())
                .isNotNull("password"));
        if (existingEmail != null) {
            throw new BusinessException("400", "该邮箱已被注册");
        }

        // 限制注册验证码尝试次数，防止 6 位数字被暴力破解
        String attemptsKey = "registration:attempts:" + normalizedEmail;
        Long attempts = stringRedisTemplate.opsForValue().increment(attemptsKey);
        if (attempts != null && attempts == 1L) {
            stringRedisTemplate.expire(attemptsKey, 6, TimeUnit.MINUTES);
        }
        if (attempts != null && attempts > 5L) {
            userMapper.delete(new QueryWrapper<User>()
                    .eq("email", request.getEmail())
                    .isNull("password"));
            return Result.error("429", "验证码尝试次数过多，请重新获取");
        }

        // 验证邮箱验证码（仅匹配未完成注册的临时记录）
        User userWithCode = userMapper.selectOne(new QueryWrapper<User>()
                .eq("email", request.getEmail())
                .eq("verification_code", request.getVerificationCode())
                .isNull("password"));

        if (userWithCode == null) {
            return Result.error("400", "验证码错误或已过期");
        }

        // 检查验证码是否过期（6分钟）
        if (userWithCode.getCreatedAt() != null) {
            LocalDateTime now = LocalDateTime.now();
            LocalDateTime codeCreatedAt = userWithCode.getCreatedAt();
            // 验证码有效期为6分钟
            if (codeCreatedAt.plusMinutes(6).isBefore(now)) {
                // 验证码已过期，删除临时记录（返回 Result 而非抛异常，保证删除提交）
                if (userWithCode.getId() != null && userWithCode.getId().startsWith("temp_")) {
                    userMapper.deleteById(userWithCode.getId());
                }
                stringRedisTemplate.delete(attemptsKey);
                return Result.error("400", "验证码已过期，请重新获取");
            }
        }

        // 解密密码（前端使用RSA公钥加密）
        String decryptedPassword;
        try {
            decryptedPassword = RSAUtils.decrypt(request.getPassword(), keyPair.getPrivate());
        } catch (Exception e) {
            // 🔥 核心修改：抛出异常触发回滚，而不是生吞异常返回Result
            throw new BusinessException("400", "密码必须使用RSA公钥加密");
        }

        if(decryptedPassword.length()<6||decryptedPassword.getBytes(java.nio.charset.StandardCharsets.UTF_8).length>72)throw new BusinessException("400","密码至少 6 位且不超过 72 字节");

        String avatar = null;
        if (request.getAvatar() != null && !request.getAvatar().trim().isEmpty()) {
            avatar = request.getAvatar().trim();
            if (!isValidAvatarUrl(avatar)) {
                throw new BusinessException("400", "头像地址不合法");
            }
        }

        // 显式清空 verification_code 为 NULL（避免 MyBatis-Plus updateById 忽略 null），并以 password IS NULL 做并发 CAS
        LocalDateTime registeredAt = LocalDateTime.now().withNano(0);
        UpdateWrapper<User> upgrade = new UpdateWrapper<User>()
                .eq("id", userWithCode.getId())
                .isNull("password")
                .set("username", request.getUsername())
                .set("password", passwordEncoder.encode(decryptedPassword))
                .set("nickname", request.getNickname())
                .set("email", request.getEmail())
                .set("verification_code", null)
                .set("status", 0)
                .set("usertype", 0)
                .set("created_at", registeredAt);
        if (avatar != null) {
            upgrade.set("avatar", avatar);
        }
        int upgraded = userMapper.update(null, upgrade);
        if (upgraded != 1) {
            throw new BusinessException("409", "该邮箱已被注册");
        }
        stringRedisTemplate.delete(attemptsKey);

        // Allocate a permanent registration position under one row lock. Temporary
        // verification records and deleted accounts must not recycle early badges.
        long registrationRank = meshAccountMapper.lockRegistrationSequence() + 1;
        meshAccountMapper.registerRank(userWithCode.getId(), registrationRank);
        meshAccountMapper.advanceRegistrationSequence(registrationRank);
        if (registrationRank <= 1000) {
            meshAccountMapper.award(userWithCode.getId(), registrationRank <= 200 ? "GENESIS" : "PIONEER");
        }

        // 只有一切顺利，才返回成功
        return Result.success(userWithCode.getId());
    }

    @Override
    public Result sendVerificationCode(String email) {
        // 验证邮箱格式
        if (email == null || email.trim().isEmpty()) {
            return Result.error("400", "邮箱不能为空");
        }
        if (!email.matches("^[A-Za-z0-9+_.-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$")) {
            return Result.error("400", "邮箱格式不正确");
        }

        // 检查邮箱是否已被注册（以已设置密码为准，避免 verification_code 残留导致误判）
        User existingUser = userMapper.selectOne(new QueryWrapper<User>().eq("email", email));
        if (existingUser != null && existingUser.getPassword() != null) {
            return Result.error("400", "该邮箱已被注册");
        }

        String normalizedEmail = email.toLowerCase(java.util.Locale.ROOT);
        if(!Boolean.TRUE.equals(stringRedisTemplate.opsForValue().setIfAbsent("registration:cooldown:"+normalizedEmail,"1",60,TimeUnit.SECONDS)))return Result.error("429","请 60 秒后再发送验证码");
        stringRedisTemplate.delete("registration:attempts:" + normalizedEmail);

        // 生成6位随机验证码
        Random random = new java.security.SecureRandom();
        String verificationCode = String.format("%06d", random.nextInt(1000000));

        // 如果邮箱已存在（可能是之前发送过验证码但未注册），更新验证码和创建时间
        // 否则创建临时记录
        LocalDateTime now = LocalDateTime.now().withNano(0);
        if (existingUser != null) {
            // 仅更新未注册的临时记录（password IS NULL），绝不覆写正式用户
            int updated = userMapper.update(null, new UpdateWrapper<User>()
                    .eq("email", email)
                    .isNull("password")
                    .set("verification_code", verificationCode)
                    .set("created_at", now));
            if (updated == 0) {
                return Result.error("400", "该邮箱已被注册");
            }
        } else {
            // 创建临时用户记录存储验证码（使用临时ID）
            String tempId = "temp_" + java.util.UUID.randomUUID().toString();
            User tempUser = new User();
            tempUser.setId(tempId);
            tempUser.setEmail(email);
            tempUser.setVerificationCode(verificationCode);
            tempUser.setCreatedAt(now);
            userMapper.insert(tempUser);
        }

        // 发送邮件
        String subject = "HKUloop 注册验证码";
        String content = String.format(
                "<div style='font-family: Arial, sans-serif; max-width: 600px; margin: 0 auto;'>" +
                        "<h2 style='color: #18181B;'>欢迎注册 HKUloop</h2>" +
                        "<p style='color: #52525B; font-size: 16px;'>您的注册验证码是：</p>" +
                        "<div style='background-color: #F6F7F8; padding: 20px; text-align: center; margin: 20px 0; border-radius: 8px;'>" +
                        "<span style='font-size: 32px; font-weight: bold; color: #0B7A5C; letter-spacing: 5px;'>%s</span>"
                        +
                        "</div>" +
                        "<p style='color: #999; font-size: 14px;'>验证码有效期为6分钟，请勿泄露给他人。</p>" +
                        "<p style='color: #999; font-size: 14px;'>如果这不是您的操作，请忽略此邮件。</p>" +
                        "</div>",
                verificationCode);

        boolean sendSuccess = aliyunMailService.sendEmail(email, subject, content);
        if (!sendSuccess) {
            return Result.error("500", "验证码发送失败，请稍后重试");
        }

        log.info("验证码邮件已由配置的邮件服务处理，收件地址: {}", email);
        return Result.success("验证码已发送，请查收邮件");
    }

    @Override
    public Result login(LoginRequest request) {
        String decryptedPassword;
        try {
            decryptedPassword = RSAUtils.decrypt(request.getPassword(), keyPair.getPrivate());
        } catch (Exception ex) {
            return Result.error("400", "密码必须使用RSA公钥加密");
        }

        // Load account snapshot without holding a DB transaction or row lock during BCrypt verification.
        User user = userMapper.selectOne(new QueryWrapper<User>().isNotNull("password")
                .and(q -> q.eq("username", request.getUsername()).or().eq("email", request.getUsername())));
        if (user == null) {
            return Result.error("401", "用户名或密码错误");
        }

        String versionBefore = jwtUtil.currentPasswordVersion(user.getId());

        // Verify the decrypted password against the stored BCrypt hash outside any DB transaction or lock.
        if (!passwordEncoder.matches(decryptedPassword, user.getPassword())) {
            return Result.error("401", "用户名或密码错误");
        }

        // Re-read committed account state after BCrypt to reject concurrent password resets or bans.
        User currentUser = userMapper.selectById(user.getId());
        if (currentUser == null || !Objects.equals(user.getPassword(), currentUser.getPassword())) {
            return Result.error("401", "用户名或密码错误");
        }

        // Resynchronize the ban cache before opening a session.
        if (banService.syncBanStatusToRedis(currentUser)) {
            LocalDateTime banEndTime = currentUser.getBanEndTime();
            String banEndTimeStr = banEndTime != null
                    ? banEndTime.format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
                    : "未知";
            return Result.error("403", "账号已被封禁，解封时间：" + banEndTimeStr);
        }

        // Restore the mute cache for returning users.
        muteService.syncMuteStatusToRedis(currentUser.getId());

        // Bind both credentials to the same account version and session.
        String version = jwtUtil.currentPasswordVersion(currentUser.getId());
        if (!Objects.equals(versionBefore, version)) {
            return Result.error("401", "用户名或密码错误");
        }
        Session session = authSessionService.newSession(currentUser.getId(), version);
        String refreshToken = authSessionService.issueRefreshToken(session, null);
        if (refreshToken == null) return Result.error("401", "请重新登录");

        // Close the narrow window where a ban or password reset raced with session issuance.
        if (banService.isBanned(currentUser.getId())
                || !Objects.equals(version, jwtUtil.currentPasswordVersion(currentUser.getId()))) {
            authSessionService.revokeSession(session.sid());
            return Result.error("401", "请重新登录");
        }
        return loginResponse(currentUser, session, refreshToken);
    }

    private Result loginResponse(User user, Session session, String refreshToken) {
        LoginResponse response = new LoginResponse();
        var issued = jwtUtil.issueAccessToken(session);
        response.setAccessToken(issued.token());
        response.setAccessExpiresAt(issued.expiresAt());
        response.setRefreshToken(refreshToken);
        response.setRefreshExpiresAt(session.expiresAt());
        response.setUserId(user.getId());
        response.setUsername(user.getUsername());
        response.setNickname(user.getNickname());
        return Result.success(response);
    }

    @Override
    public Result getPublicKey() {
        try {
            String publicKey = RSAUtils.getPublicKey(keyPair);
            return Result.success(publicKey);
        } catch (Exception e) {
            log.error("获取公钥失败", e);
            return Result.error("500", "获取公钥失败");
        }
    }

    @Override
    public Result refreshToken(String refreshToken) {
        try {
            Session session = authSessionService.consumeRefreshToken(refreshToken);
            if (session == null) return Result.error("401", "请重新登录");

            String userId = session.userId();
            // Reject stale sessions in Redis before loading the account.
            if (!session.passwordVersion().equals(jwtUtil.currentPasswordVersion(userId))) {
                authSessionService.revokeSession(session.sid());
                return Result.error("401", "请重新登录");
            }
            User user = userMapper.selectById(userId);
            if (user == null || banService.syncBanStatusToRedis(user)) {
                authSessionService.revokeSession(session.sid());
                return Result.error("401", "请重新登录");
            }
            // The conditional Redis update cannot recreate a concurrently revoked session.
            String nextToken = authSessionService.issueRefreshToken(session, refreshToken);
            if (nextToken != null) return loginResponse(user, session, nextToken);
            authSessionService.revokeSession(session.sid());
        } catch (RuntimeException ex) {
            log.error("Failed to refresh authentication session", ex);
        }
        return Result.error("401", "请重新登录");
    }

    @Override
    public void logout(String refreshToken) {
        logout(null, refreshToken);
    }

    @Override
    public void logout(String accessToken, String refreshToken) {
        Claims claims = jwtUtil.verifyAccessToken(accessToken);
        String refreshSid = authSessionService.sessionForRefreshToken(refreshToken);
        String accessSid = claims == null ? null : claims.get("sid", String.class);
        if (accessSid != null) revokeAndMarkOffline(accessSid);
        if (refreshSid != null && !refreshSid.equals(accessSid)) revokeAndMarkOffline(refreshSid);
    }

    private void revokeAndMarkOffline(String sid) {
        String userId = authSessionService.revokeSession(sid);
        if (userId != null) onlineService.offline(userId);
    }

    @Override
    public User findByUsername(String username) {
        return userMapper.selectOne(new QueryWrapper<User>().eq("username", username));
    }

    /**
     * 获取私钥（用于解密）
     */
    public KeyPair getKeyPair() {
        return keyPair;
    }

    @Override
    public UserMetaResponse getUserMetaData(String userId) {
        User user = userMapper.selectById(userId);
        if (user == null) {
            return null;
        }
        UserMetaResponse response = new UserMetaResponse();
        response.setUserId(user.getId());
        response.setNickName(user.getNickname());
        return response;
    }

    @Override
    public ProfileResponse getProfile(String userId) {
        User user = userMapper.selectById(userId);
        if (user == null) {
            return null;
        }
        ProfileResponse response = new ProfileResponse();
        response.setUserId(user.getId());
        response.setNickname(user.getNickname());
        response.setAvatar(user.getAvatar());
        return response;
    }

    @Override
    @Transactional
    public Result updateProfile(String userId, UpdateProfileRequest request) {
        // 1. 校验用户是否存在
        User user = userMapper.selectById(userId);
        if (user == null) {
            return Result.error("404", "用户不存在");
        }

        if (muteService != null && muteService.isMuted(userId)) {
            return Result.error("403", "禁言期间暂不能修改资料");
        }

        // 2. 参数校验
        if (request.getNickname() != null) {
            String trimmedNickname = request.getNickname().trim();
            if (trimmedNickname.isEmpty() || trimmedNickname.length() > 20) {
                return Result.error("400", "昵称需为 1-20 字");
            }
        }

        String avatarUrl = null;
        if (request.getAvatar() != null) {
            avatarUrl = request.getAvatar().trim();
            if (!avatarUrl.isEmpty() && !isValidAvatarUrl(avatarUrl)) {
                return Result.error("400", "头像地址不合法");
            }
        }

        // 3. 构建更新对象
        User updateUser = new User();
        updateUser.setId(userId);

        if (request.getNickname() != null) {
            updateUser.setNickname(request.getNickname().trim());
        }

        if (avatarUrl != null) {
            updateUser.setAvatar(avatarUrl);
        }

        // 4. 执行更新（只更新非空字段）
        int result = userMapper.updateById(updateUser);

        if (result > 0) {
            // 5. 如果更新了头像，将图片状态从 PENDING(0) 转为 ACTIVE(1)
            if (avatarUrl != null && !avatarUrl.isEmpty()) {
                attachmentService.activateByUrls(java.util.Collections.singletonList(avatarUrl));
                log.info("用户 {} 更新头像，图片已转为正式状态: {}", userId, avatarUrl);
            }
            return Result.success("更新成功");
        } else {
            return Result.error("500", "更新失败");
        }
    }

    @Override
    public UserTypeResponse getUserType(String userId) {
        User user = userMapper.selectById(userId);
        if (user == null) {
            return null;
        }
        UserTypeResponse response = new UserTypeResponse();
        response.setUserType(user.getUsertype());
        return response;
    }

    @Override
    public Long getUserCount() {
        return userMapper.selectCount(null);
    }

    @Override
    @Transactional
    public Result updateUserType(String userId, Integer usertype) {
        if (userId == null || userId.trim().isEmpty()) {
            return Result.error("400", "用户ID不能为空");
        }

        if (usertype == null) {
            return Result.error("400", "用户类型参数不能为空");
        }

        // 验证用户类型值：只能是 0 或 1
        if (usertype != 0 && usertype != 1) {
            return Result.error("400", "用户类型参数错误，只能传入 0（取消管理员）或 1（设置管理员）");
        }

        // 检查用户是否存在
        User user = userMapper.selectById(userId);
        if (user == null) {
            return Result.error("404", "用户不存在");
        }

        // 仅更新 usertype 列，避免覆盖并发封禁/禁言/资料更新
        int updateCount = userMapper.update(null, new UpdateWrapper<User>()
                .eq("id", userId)
                .set("usertype", usertype));

        if (updateCount > 0) {
            String message = usertype == 1 ? "已设置为管理员" : "已取消管理员权限";
            return Result.success(message);
        } else {
            return Result.error("500", "用户权限更新失败");
        }
    }

    private boolean isValidAvatarUrl(String url) {
        if (url == null || url.length() > 1024) {
            return false;
        }
        return url.startsWith("https://") || url.startsWith("/java/media/");
    }

    @Override
    public Map<String, Object> getAllUsers(Integer page, Integer size, String email, String nickname) {
        // 参数校验
        if (page == null || page < 1)
            page = 1;
        if (size == null || size < 1)
            size = 10;

        // 查询条件：所有非管理员用户（usertype != 1 或 usertype 为 null）
        QueryWrapper<User> queryWrapper = new QueryWrapper<>();
        queryWrapper.and(wrapper -> wrapper.ne("usertype", 1).or().isNull("usertype"));

        // 如果提供了邮箱关键词，添加模糊匹配条件
        if (email != null && !email.trim().isEmpty()) {
            queryWrapper.like("email", email.trim());
        }

        // 如果提供了昵称关键词，添加模糊匹配条件
        if (nickname != null && !nickname.trim().isEmpty()) {
            queryWrapper.like("nickname", nickname.trim());
        }

        // 按创建时间倒序排列
        queryWrapper.orderByDesc("created_at");

        // MyBatis-Plus 分页查询
        Page<User> pageParam = new Page<>(page, size);
        Page<User> pageResult = userMapper.selectPage(pageParam, queryWrapper);

        // 转换为 VO
        List<UserListResponse> records = new ArrayList<>();
        LocalDateTime now = LocalDateTime.now();

        for (User user : pageResult.getRecords()) {
            UserListResponse response = new UserListResponse();
            response.setUserId(user.getId());
            response.setUsername(user.getUsername());
            response.setNickname(user.getNickname());
            response.setEmail(user.getEmail());
            response.setUsertype(user.getUsertype());
            response.setStatus(user.getStatus());
            response.setMuteEndTime(user.getMuteEndTime());
            response.setBanEndTime(user.getBanEndTime());
            response.setCreatedAt(user.getCreatedAt());

            // 设置状态描述
            String statusDesc = getStatusDescription(user, now);
            response.setStatusDesc(statusDesc);

            records.add(response);
        }

        // 构建分页返回结果
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("records", records);
        result.put("total", pageResult.getTotal());
        result.put("page", pageResult.getCurrent());
        result.put("size", pageResult.getSize());
        result.put("pages", pageResult.getPages());

        return result;
    }

    @Override
    public Map<String, Object> getAllUsersIncludingAdmin(Integer page, Integer size, String email, String nickname) {
        // 参数校验
        if (page == null || page < 1)
            page = 1;
        if (size == null || size < 1)
            size = 10;

        // 查询条件：所有用户（包括管理员）
        QueryWrapper<User> queryWrapper = new QueryWrapper<>();

        // 如果提供了邮箱关键词，添加模糊匹配条件
        if (email != null && !email.trim().isEmpty()) {
            queryWrapper.like("email", email.trim());
        }

        // 如果提供了昵称关键词，添加模糊匹配条件
        if (nickname != null && !nickname.trim().isEmpty()) {
            queryWrapper.like("nickname", nickname.trim());
        }

        // 按创建时间倒序排列
        queryWrapper.orderByDesc("created_at");

        // MyBatis-Plus 分页查询
        Page<User> pageParam = new Page<>(page, size);
        Page<User> pageResult = userMapper.selectPage(pageParam, queryWrapper);

        // 转换为 VO
        List<UserListResponse> records = new ArrayList<>();
        LocalDateTime now = LocalDateTime.now();

        for (User user : pageResult.getRecords()) {
            UserListResponse response = new UserListResponse();
            response.setUserId(user.getId());
            response.setUsername(user.getUsername());
            response.setNickname(user.getNickname());
            response.setEmail(user.getEmail());
            response.setUsertype(user.getUsertype());
            response.setStatus(user.getStatus());
            response.setMuteEndTime(user.getMuteEndTime());
            response.setBanEndTime(user.getBanEndTime());
            response.setCreatedAt(user.getCreatedAt());

            // 设置状态描述
            String statusDesc = getStatusDescription(user, now);
            response.setStatusDesc(statusDesc);

            records.add(response);
        }

        // 构建分页返回结果
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("records", records);
        result.put("total", pageResult.getTotal());
        result.put("page", pageResult.getCurrent());
        result.put("size", pageResult.getSize());
        result.put("pages", pageResult.getPages());

        return result;
    }

    /**
     * 获取用户状态描述
     */
    private String getStatusDescription(User user, LocalDateTime now) {
        Integer status = user.getStatus();
        if (status == null) {
            return "未知";
        }

        switch (status) {
            case 0:
                return "正常";
            case 1:
                // 禁言状态
                LocalDateTime muteEndTime = user.getMuteEndTime();
                if (muteEndTime != null && muteEndTime.isAfter(now)) {
                    long remainingMinutes = ChronoUnit.MINUTES.between(now, muteEndTime);
                    if (remainingMinutes >= 1440) {
                        long days = remainingMinutes / 1440;
                        long hours = (remainingMinutes % 1440) / 60;
                        return String.format("禁言中（剩余 %d 天 %d 小时）", days, hours);
                    } else if (remainingMinutes >= 60) {
                        long hours = remainingMinutes / 60;
                        long minutes = remainingMinutes % 60;
                        return String.format("禁言中（剩余 %d 小时 %d 分钟）", hours, minutes);
                    } else {
                        return String.format("禁言中（剩余 %d 分钟）", remainingMinutes);
                    }
                } else {
                    return "禁言已过期";
                }
            case 2:
                // 封号状态
                LocalDateTime banEndTime = user.getBanEndTime();
                if (banEndTime != null && banEndTime.isAfter(now)) {
                    long remainingMinutes = ChronoUnit.MINUTES.between(now, banEndTime);
                    if (remainingMinutes >= 1440) {
                        long days = remainingMinutes / 1440;
                        long hours = (remainingMinutes % 1440) / 60;
                        return String.format("封号中（剩余 %d 天 %d 小时）", days, hours);
                    } else if (remainingMinutes >= 60) {
                        long hours = remainingMinutes / 60;
                        long minutes = remainingMinutes % 60;
                        return String.format("封号中（剩余 %d 小时 %d 分钟）", hours, minutes);
                    } else {
                        return String.format("封号中（剩余 %d 分钟）", remainingMinutes);
                    }
                } else {
                    return "封号已过期";
                }
            default:
                return "未知状态";
        }
    }
}
