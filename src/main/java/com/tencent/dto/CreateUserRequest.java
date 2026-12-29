package com.tencent.dto;

import lombok.Data;

import java.util.List;

@Data
public class CreateUserRequest {
    private String username;
    private String password;
    private String displayName;
    private String role; // SUPER_ADMIN / BRANCH_USER
    private List<String> branchIds;
}
