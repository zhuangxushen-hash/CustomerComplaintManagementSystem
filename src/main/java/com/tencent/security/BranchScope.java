package com.tencent.security;

import com.tencent.entity.SysUser;
import com.tencent.exception.AuthException;
import com.tencent.service.UserService;

import java.util.List;

/**
 * 分公司可见范围判定。统一的「登录用户 → 可看分公司」语义：
 * <ul>
 *   <li>超管（SUPER_ADMIN）：可见全部，{@link #allowedBranchIds} 返回 {@code null} 表示「全部」。</li>
 *   <li>分公司用户（BRANCH_USER）：仅可见自己的 {@code branchIds}。</li>
 * </ul>
 */
public final class BranchScope {

    private BranchScope() {
    }

    /**
     * @return 该用户可访问的分公司 id 集合；{@code null} 表示「全部」。
     */
    public static List<String> allowedBranchIds(SysUser user) {
        if (user == null) {
            return null;
        }
        if (UserService.ROLE_SUPER_ADMIN.equals(user.getRole())) {
            return null;
        }
        return user.getBranchIds();
    }

    /**
     * 在用户可见范围内解析请求中的 branchId。
     *
     * @param requested 前端传入的 branchId（可为空）
     * @return 解析后的 branchId；返回 {@code null} 表示「用户可见范围内的全部分公司」
     * @throws AuthException 403 当分公司用户请求了不在其可见范围内的分公司
     */
    public static String resolveRequested(SysUser user, String requested) {
        List<String> allowed = allowedBranchIds(user);
        if (allowed == null) {
            // 超管：自由选择
            return requested == null ? null : requested.trim();
        }
        if (requested == null || requested.isBlank()) {
            return null; // 用户可见范围内的全部
        }
        String r = requested.trim();
        if (!allowed.contains(r)) {
            throw new AuthException(403, "无权访问该分公司：" + r);
        }
        return r;
    }

    /** 当前用户是否可访问指定分公司。 */
    public static boolean canAccessBranch(SysUser user, String branchId) {
        if (branchId == null) {
            return false;
        }
        List<String> allowed = allowedBranchIds(user);
        if (allowed == null) {
            return true;
        }
        return allowed.contains(branchId.trim());
    }
}
