package com.tencent.service;

import com.tencent.config.AppAuthProperties;
import com.tencent.entity.SysUser;
import com.tencent.exception.AuthException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 登录会话管理（服务端内存）。重启后所有会话失效（内部运维工具可接受）。
 * <p>token 为随机串；校验通过时做滑动续期（更新过期时间），保持活跃用户不掉线。</p>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AuthService {

    private final UserService userService;
    private final AppAuthProperties authProperties;

    private final Map<String, Session> sessions = new ConcurrentHashMap<>();

    private record Session(String username, long expireEpochMs) {
    }

    /** 校验账号密码并签发会话 token。失败抛出 401。 */
    public String login(String username, String password) {
        SysUser user = userService.authenticate(username, password);
        if (user == null) {
            throw new AuthException(401, "用户名或密码错误");
        }
        String token = UUID.randomUUID().toString().replace("-", "")
                + UUID.randomUUID().toString().replace("-", "");
        long ttlMs = authProperties.getSessionTtlMinutes() * 60_000L;
        sessions.put(token, new Session(user.getUsername(), Instant.now().toEpochMilli() + ttlMs));
        return token;
    }

    /** 解析 token 为当前用户（校验有效性 + 滑动续期）。无效返回 null。 */
    public SysUser resolve(String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        Session s = sessions.get(token);
        if (s == null) {
            return null;
        }
        long now = Instant.now().toEpochMilli();
        if (now > s.expireEpochMs()) {
            sessions.remove(token);
            return null;
        }
        // 滑动续期
        long ttlMs = authProperties.getSessionTtlMinutes() * 60_000L;
        sessions.computeIfPresent(token, (k, v) -> new Session(v.username(), now + ttlMs));
        return userService.findByUsername(s.username());
    }

    public void logout(String token) {
        if (token != null) {
            sessions.remove(token);
        }
    }

    /** 登录结果（token + 脱敏后的用户）。 */
    public record LoginResult(String token, SysUser user) {
    }
}
