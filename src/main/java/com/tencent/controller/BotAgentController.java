package com.tencent.controller;

import com.tencent.config.BotAgentProperties;
import com.tencent.entity.BotOutboxTask;
import com.tencent.service.BotOutboxService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 客户端机器人（Mac RPA）发件箱接口。
 *
 * <p>该组接口不走后台登录态（已从 {@code /api/**} 鉴权中排除），改用固定请求头
 * {@code X-Bot-Token} 校验，仅供 Mac 端轮询脚本调用。</p>
 */
@Slf4j
@RestController
@RequestMapping("/api/bot")
@RequiredArgsConstructor
@EnableConfigurationProperties(BotAgentProperties.class)
public class BotAgentController {

    private static final String TOKEN_HEADER = "X-Bot-Token";

    private final BotOutboxService outboxService;

    /** 客户端取待发任务；取到即视为领取，需在租约内回执。corpid 可按租户过滤。 */
    @GetMapping("/outbox")
    public ResponseEntity<Map<String, Object>> poll(
            @RequestHeader(value = TOKEN_HEADER, required = false) String token,
            @RequestParam(defaultValue = "5") int limit,
            @RequestParam(required = false) String corpid,
            @RequestParam(required = false) String excludedUserIds) {
        if (!outboxService.verifyToken(token)) {
            return unauthorized();
        }
        // 客户端上报本 corpid 要排除的员工 userid，供 ReplyTimeoutSlaService 判定 INTERNAL 消息时跳过
        if (corpid != null && !corpid.isBlank() && excludedUserIds != null && !excludedUserIds.isBlank()) {
            outboxService.registerExcludedUserIds(corpid, excludedUserIds);
        }
        try {
            List<BotOutboxTask> tasks = outboxService.poll(limit, corpid);
            return ok(tasks);
        } catch (Exception e) {
            log.error("[机器人发件箱] 取任务失败", e);
            return error("取任务失败: " + messageOf(e));
        }
    }

    /**
     * 查询单条任务详情（客户端发送后延迟确认时调用）。
     * 返回状态：CLAIMED/SENT/FAILED/PENDING + 尝试次数 + 租约剩余秒数。
     */
    @GetMapping("/outbox/{id}")
    public ResponseEntity<Map<String, Object>> query(
            @RequestHeader(value = TOKEN_HEADER, required = false) String token,
            @PathVariable String id) {
        if (!outboxService.verifyToken(token)) {
            return unauthorized();
        }
        try {
            BotOutboxTask task = outboxService.findById(id);
            if (task == null) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .body(envelope(-1, "任务不存在: " + id, null));
            }
            return ok(task);
        } catch (Exception e) {
            log.error("[机器人发件箱] 查询任务失败 id={}", id, e);
            return error("查询失败: " + messageOf(e));
        }
    }

    /**
     * 云端验证：客户端发完消息延迟 VERIFY_DELAY_SECONDS 后调用。
     * 后端有独立判定依据（会话存档匹配 / 企微 API 查询 / 手动标记）时返回 verified=true/false；
     * 还没有验证能力时返回 verified=null（客户端沿用本地判定）。
     * 以后后端加强验证逻辑（会话存档 seq 匹配、企微消息接口查询等），客户端无需改动。
     */
    @GetMapping("/outbox/{id}/verify")
    public ResponseEntity<Map<String, Object>> verify(
            @RequestHeader(value = TOKEN_HEADER, required = false) String token,
            @PathVariable String id,
            @RequestParam(required = false) String content) {
        if (!outboxService.verifyToken(token)) {
            return unauthorized();
        }
        try {
            BotOutboxTask task = outboxService.findById(id);
            if (task == null) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .body(envelope(-1, "任务不存在: " + id, null));
            }
            /*
             * 第一版后端还没接会话存档/企微 API 独立验证，
             * 先返回 verified=null 让客户端沿用本地判定。
             * TODO 后续接入 FinanceArchiveService 查询 roomId 近 60~120 秒内是否有匹配 content 的新消息
             */
            Map<String, Object> payload = new HashMap<>();
            payload.put("task", task);
            payload.put("verified", null);
            payload.put("reason", "后端独立验证未接入，沿用客户端本地判定");
            return ok(payload);
        } catch (Exception e) {
            log.error("[机器人发件箱] 云端验证失败 id={}", id, e);
            return error("验证失败: " + messageOf(e));
        }
    }

    /** Mac 端回执发送结果。 */
    @PostMapping("/outbox/{id}/ack")
    public ResponseEntity<Map<String, Object>> ack(
            @RequestHeader(value = TOKEN_HEADER, required = false) String token,
            @PathVariable String id,
            @RequestBody(required = false) AckRequest request) {
        if (!outboxService.verifyToken(token)) {
            return unauthorized();
        }
        boolean ok = request != null && Boolean.TRUE.equals(request.ok());
        String failure = request != null ? request.error() : null;
        try {
            boolean found = outboxService.ack(id, ok, failure);
            if (!found) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .body(envelope(-1, "任务不存在: " + id, null));
            }
            return ok(Map.of("id", id, "ok", ok));
        } catch (Exception e) {
            log.error("[机器人发件箱] 回执失败 id={}", id, e);
            return error("回执失败: " + messageOf(e));
        }
    }

    /** 测试入口：手动塞一条任务，用于验证「后端 -> Mac -> 客户群」链路。 */
    @PostMapping("/outbox/test")
    public ResponseEntity<Map<String, Object>> test(
            @RequestHeader(value = TOKEN_HEADER, required = false) String token,
            @RequestBody(required = false) TestRequest request) {
        if (!outboxService.verifyToken(token)) {
            return unauthorized();
        }
        if (request == null
                || !StringUtils.hasText(request.groupName())
                || !StringUtils.hasText(request.content())
                || !StringUtils.hasText(request.roomId())) {
            return ResponseEntity.badRequest()
                    .body(envelope(-1, "roomId / groupName / content 均不能为空", null));
        }
        String kind = StringUtils.hasText(request.kind()) ? request.kind().trim() : BotOutboxTask.KIND_AUTO_REPLY;
        if (!BotOutboxTask.KIND_AUTO_REPLY.equals(kind) && !BotOutboxTask.KIND_TIMEOUT_NOTICE.equals(kind)) {
            return ResponseEntity.badRequest()
                    .body(envelope(-1, "kind 只能是 AUTO_REPLY 或 TIMEOUT_NOTICE", null));
        }
        try {
            BotOutboxTask task = outboxService.enqueue(
                    request.corpid(),
                    request.roomId().trim(),
                    request.groupName().trim(),
                    request.content(),
                    kind,
                    null);
            return ok(task);
        } catch (Exception e) {
            log.error("[机器人发件箱] 测试任务登记失败", e);
            return error("登记失败: " + messageOf(e));
        }
    }

    private ResponseEntity<Map<String, Object>> unauthorized() {
        return ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                .body(envelope(-1, "机器人 token 校验失败", null));
    }

    private ResponseEntity<Map<String, Object>> ok(Object data) {
        return ResponseEntity.ok(envelope(0, "ok", data));
    }

    private ResponseEntity<Map<String, Object>> error(String message) {
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(envelope(-1, message, null));
    }

    private static Map<String, Object> envelope(int code, String message, Object data) {
        Map<String, Object> body = new HashMap<>();
        body.put("code", code);
        body.put("message", message);
        body.put("data", data);
        return body;
    }

    private static String messageOf(Exception e) {
        return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
    }

    /** 回执请求体。 */
    public record AckRequest(Boolean ok, String error) {}

    /** 测试任务请求体。 */
    public record TestRequest(String corpid, String roomId, String groupName, String content, String kind) {}
}
