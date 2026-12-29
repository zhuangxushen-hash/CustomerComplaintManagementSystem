package com.tencent.security;

import com.tencent.entity.SysUser;

/**
 * 请求级当前登录用户持有器（ThreadLocal）。由 {@code AuthInterceptor} 在请求开始时设置、结束时清理。
 */
public final class SecurityContext {

    private static final ThreadLocal<SysUser> CURRENT = new ThreadLocal<>();

    private SecurityContext() {
    }

    public static void set(SysUser user) {
        CURRENT.set(user);
    }

    public static SysUser get() {
        return CURRENT.get();
    }

    public static void clear() {
        CURRENT.remove();
    }
}
