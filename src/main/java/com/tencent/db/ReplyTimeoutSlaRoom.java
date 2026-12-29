package com.tencent.db;

import com.fasterxml.jackson.annotation.JsonInclude;

import java.util.ArrayList;
import java.util.List;

/**
 * 客户群「超时未跟」SLA 在状态文件中的单群条目（与 {@link ReplyTimeoutSlaState} 同文件序列化）。
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class ReplyTimeoutSlaRoom {

    public long pendingCustomerMsgTimeMs;
    public String pendingCustomerMsgid;
    public long pendingCustomerSeq;

    /**
     * 客户末条用于「超时未回复」告警展示：文本类为正文节选（会话存档解密 JSON 抽取）；图片 / 表情等非文本固定为「非文本」。
     */
    public String pendingCustomerContentPreview;

    public boolean slaNotified;

    /**
     * 最后一次超时告警的发送时刻（epoch ms），0 表示尚未记录（旧状态文件）。
     * <p>用于闭环统计「告警后响应时长」，与客户末条时间的差额即「告警时已超时时长」。</p>
     */
    public long slaNotifiedAtMs;

    /**
     * 「已告警但还没闭环」的历史客户末条（2026-12-07 新增）。
     *
     * <p>单群只有一个 pending 槽：客户在自己被回复前又发了一条消息，会把已告警的 pending 顶掉，
     * 之后员工回复时状态机只认新 pending（slaNotified=false），于是那条已发出的告警永远不会写
     * {@code reply_closed}，导出侧一直显示「未回复」。这里保留被顶掉的告警，等员工首次发言时补闭环。</p>
     *
     * <p>旧状态文件没有该字段（null），读取后按空列表处理。</p>
     */
    public List<UnclosedAlert> unclosedAlerts;

    /** 一条「已发告警、待补闭环」的客户末条。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class UnclosedAlert {
        /** 客户末条时间（epoch ms），即告警关联键的一部分。 */
        public long customerMsgTimeMs;
        /** 该条告警的实际发送时刻（epoch ms）。 */
        public long notifiedAtMs;

        public UnclosedAlert() {
        }

        public UnclosedAlert(long customerMsgTimeMs, long notifiedAtMs) {
            this.customerMsgTimeMs = customerMsgTimeMs;
            this.notifiedAtMs = notifiedAtMs;
        }
    }

    /** 取（必要时初始化）待补闭环列表。 */
    public List<UnclosedAlert> unclosedAlertsOrCreate() {
        if (unclosedAlerts == null) {
            unclosedAlerts = new ArrayList<>();
        }
        return unclosedAlerts;
    }
}
