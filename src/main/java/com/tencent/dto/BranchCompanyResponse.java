package com.tencent.dto;

import com.tencent.config.WeWorkHttpProperties;
import com.tencent.entity.BranchCompany;
import com.tencent.service.BranchApiRouting;
import lombok.Builder;
import lombok.Data;

import java.time.LocalDateTime;

@Data
@Builder
public class BranchCompanyResponse {

    private String id;
    private String name;
    private String domain;
    private String ip;
    private Integer port;
    private boolean directTencent;
    /** Nginx 正向代理地址，如 {@code http://192.0.2.10:8001}；直连时为 null */
    private String forwardProxy;
    private Boolean enabled;
    private int weworkCount;
    private LocalDateTime createTime;
    private LocalDateTime updateTime;

    public static BranchCompanyResponse fromEntity(
            BranchCompany b, int weworkCount, WeWorkHttpProperties httpProperties) {
        if (b == null) {
            return null;
        }
        String forwardProxy = null;
        if (!b.isDirectTencent() && httpProperties != null) {
            String described = BranchApiRouting.describeForwardProxy(b, httpProperties);
            if (described != null && !described.equals("(直连)")) {
                forwardProxy = described;
            }
        }
        return BranchCompanyResponse.builder()
                .id(b.getId())
                .name(b.getName())
                .domain(b.getDomain())
                .ip(b.getIp())
                .port(b.getPort())
                .directTencent(b.isDirectTencent())
                .forwardProxy(forwardProxy)
                .enabled(b.getEnabled())
                .weworkCount(weworkCount)
                .createTime(b.getCreateTime())
                .updateTime(b.getUpdateTime())
                .build();
    }
}
