package com.tencent.dto;

import lombok.Data;

@Data
public class ResetPasswordRequest {
    /** 新密码，至少 6 位 */
    private String password;
}
