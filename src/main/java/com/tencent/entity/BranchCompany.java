package com.tencent.entity;

import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 分公司主体：HTTP / JNI 经 Nginx 正向代理时使用 {@link #ip}、{@link #port}；
 * {@code domain} 与 {@link #ip} 均为空时表示直连 {@code qyapi.weixin.qq.com}（默认「示例甲公司」）。
 */
@Data
public class BranchCompany {

    /** 6 位字母数字主键 */
    private String id;

    /** 主体公司名称，如「示例甲公司」「湖南分公司」 */
    private String name;

    /** Nginx 正向代理域名（备选；优先使用 {@link #ip}） */
    private String domain;

    /** Nginx 正向代理 IP（优先使用） */
    private String ip;

    /** 代理端口；经分公司 Nginx 转发时常见 8001 */
    private Integer port;

    /** Nginx 正向代理鉴权用户名（可选） */
    private String proxyUser;

    /** Nginx 正向代理鉴权密码（可选，JSON 存储，接口不回显） */
    private String proxyPassword;

    private Boolean enabled;
    private LocalDateTime createTime;
    private LocalDateTime updateTime;

    @JsonIgnore
    public boolean isDirectTencent() {
        return (domain == null || domain.isBlank()) && (ip == null || ip.isBlank());
    }
}
