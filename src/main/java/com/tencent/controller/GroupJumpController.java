package com.tencent.controller;

import com.tencent.config.GroupJumpProperties;
import com.tencent.service.GroupJumpSignService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.HashMap;
import java.util.Map;

/**
 * 告警「点击进群」H5 页的应用身份签名接口。
 *
 * <p>无需登录（企微内置浏览器打开 H5 时没有后台 token），由 {@link com.tencent.config.WebConfig} 放行；
 * 安全性由 {@link GroupJumpSignService} 保证：仅对已登记 corpid 签名。</p>
 *
 * <p>部署时经 nginx {@code /qw/} 反代，对外形如 {@code https://jump.xxx.com/qw/jump-api/signature}。</p>
 */
@Slf4j
@RestController
@RequestMapping("/jump-api")
@RequiredArgsConstructor
public class GroupJumpController {

    private final GroupJumpSignService signService;
    private final GroupJumpProperties properties;

    @GetMapping("/signature")
    public ResponseEntity<Map<String, Object>> signature(
            @RequestParam(required = false) String corp,
            @RequestParam(required = false) String url) {
        Map<String, Object> body = new HashMap<>();
        if (!StringUtils.hasText(corp) || !StringUtils.hasText(url)) {
            body.put("code", -1);
            body.put("message", "corp 与 url 必填");
            return ResponseEntity.badRequest().body(body);
        }
        GroupJumpSignService.SignatureResult result = signService.sign(corp, url);
        if (result == null) {
            body.put("code", -1);
            body.put("message", "签名失败：企业未登记或配置不全");
            return ResponseEntity.status(403).body(body);
        }
        body.put("code", 0);
        body.put("corpId", result.corpid());
        body.put("agentId", result.agentid());
        body.put("timestamp", result.timestamp());
        body.put("nonceStr", result.nonceStr());
        body.put("signature", result.signature());
        return ResponseEntity.ok(body);
    }

    /** 供前端判断跳群功能是否启用（可选）。 */
    @GetMapping("/config")
    public ResponseEntity<Map<String, Object>> config() {
        Map<String, Object> body = new HashMap<>();
        body.put("code", 0);
        body.put("enabled", properties.isEnabled());
        return ResponseEntity.ok(body);
    }
}
