package com.tencent.dto;

import lombok.Data;

import java.util.List;

@Data
public class UpdateUserRequest {
    /** 显示名；留空或不传则不修改 */
    private String displayName;
    /** SUPER_ADMIN / BRANCH_USER；不传则不修改 */
    private String role;
    /** 允许访问的分公司 id 列表；不传则不修改 */
    private List<String> branchIds;
}
