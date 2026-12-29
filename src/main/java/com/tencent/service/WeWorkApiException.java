package com.tencent.service;

/**
 * 企业微信接口返回非 0 errcode 时抛出，携带 errcode / errmsg，
 * 便于上层按错误类型分类处理（如 60011=群主不在自建应用可见范围的权限盲区）。
 */
public class WeWorkApiException extends RuntimeException {

    private final int errcode;
    private final String errmsg;

    public WeWorkApiException(int errcode, String errmsg) {
        super("WeWork API 调用失败 errcode=" + errcode + " errmsg=" + errmsg);
        this.errcode = errcode;
        this.errmsg = errmsg;
    }

    public int getErrcode() {
        return errcode;
    }

    public String getErrmsg() {
        return errmsg;
    }
}
