package com.tencent.dto;

/**
 * 一条路由日志。字段与 {@code qa_route_log} 列一一对应。
 *
 * @param executorUserid @ 触发时命中的机器人账号 userid；超时触发为 {@code null}。
 *                       将来一个分公司跑多个机器人时，靠这一列才能回溯"到底是谁该回"。
 */
public record QaRouteLogRecord(
        String branchId,
        String corpid,
        String roomId,
        String sourceMsgId,
        String question,
        String triggerType,
        String layer,
        Long entryId,
        String entryScope,
        String matchedKeyword,
        String answer,
        String degradedReason,
        int latencyMs,
        String outboxTaskId,
        String executorUserid) {
}
