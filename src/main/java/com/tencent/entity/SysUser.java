package com.tencent.entity;

import lombok.Data;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 后台登录用户。
 * <p>role：{@code SUPER_ADMIN}（可见全部分公司、可改配置）/ {@code BRANCH_USER}（仅可见自己 branchIds 内的分公司）。
 * 超管的 branchIds 应为空集合（语义上表示「全部」）。</p>
 */
@Data
public class SysUser {

    private String id;
    private String username;
    /** PBKDF2 哈希，格式：iterations:saltBase64:hashBase64；绝不外泄 */
    private String passwordHash;
    private String displayName;
    /** SUPER_ADMIN / BRANCH_USER */
    private String role;
    /** 允许访问的分公司 id 列表；超管为空集合表示全部 */
    private List<String> branchIds = new ArrayList<>();
    private boolean enabled = true;
    private LocalDateTime createTime;
    private LocalDateTime updateTime;
}
