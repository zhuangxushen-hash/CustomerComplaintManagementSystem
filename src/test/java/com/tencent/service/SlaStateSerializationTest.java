package com.tencent.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tencent.db.ReplyTimeoutSlaRoom;
import com.tencent.db.ReplyTimeoutSlaState;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 超时 SLA 状态文件里「待补闭环告警」（unclosedAlerts）的序列化兼容性。
 *
 * <p>背景（2026-12-07）：客户在被回复前又发消息会把已告警的 pending 顶掉，
 * 导致 reply_closed 永远写不出来、导出侧显示「未回复」。修复后新增该字段，
 * 这里守住两件事：新字段能正常往返；旧状态文件（无该字段）读取后不报错。</p>
 */
class SlaStateSerializationTest {

    private final ObjectMapper om = new ObjectMapper();

    @Test
    void unclosedAlertsSurviveRoundTrip() throws Exception {
        ReplyTimeoutSlaState state = new ReplyTimeoutSlaState();
        ReplyTimeoutSlaRoom room = new ReplyTimeoutSlaRoom();
        room.pendingCustomerMsgTimeMs = 2_000L;
        room.unclosedAlertsOrCreate().add(new ReplyTimeoutSlaRoom.UnclosedAlert(1_000L, 1_900L));
        state.rooms.put("roomA", room);

        String json = om.writeValueAsString(state);
        ReplyTimeoutSlaState back = om.readValue(json, ReplyTimeoutSlaState.class);

        ReplyTimeoutSlaRoom r = back.rooms.get("roomA");
        assertNotNull(r);
        assertNotNull(r.unclosedAlerts);
        assertEquals(1, r.unclosedAlerts.size());
        assertEquals(1_000L, r.unclosedAlerts.get(0).customerMsgTimeMs);
        assertEquals(1_900L, r.unclosedAlerts.get(0).notifiedAtMs);
        assertEquals(2_000L, r.pendingCustomerMsgTimeMs);
    }

    @Test
    void legacyStateWithoutUnclosedAlertsStillLoads() throws Exception {
        String legacy = "{\"rooms\":{\"roomA\":{\"pendingCustomerMsgTimeMs\":5,"
                + "\"pendingCustomerContentPreview\":\"非文本\",\"slaNotified\":true,\"slaNotifiedAtMs\":9}}}";

        ReplyTimeoutSlaState back = om.readValue(legacy, ReplyTimeoutSlaState.class);

        ReplyTimeoutSlaRoom r = back.rooms.get("roomA");
        assertNotNull(r);
        assertNull(r.unclosedAlerts, "旧状态文件无该字段，应为 null");
        assertEquals(5L, r.pendingCustomerMsgTimeMs);
        assertNotNull(r.unclosedAlertsOrCreate(), "读取后首次写入前应能安全初始化");
        assertEquals(0, r.unclosedAlerts.size());
    }

    @Test
    void emptyUnclosedAlertsAreOmittedFromJson() throws Exception {
        ReplyTimeoutSlaState state = new ReplyTimeoutSlaState();
        ReplyTimeoutSlaRoom room = new ReplyTimeoutSlaRoom();
        room.pendingCustomerMsgTimeMs = 1_000L;
        state.rooms.put("roomA", room);

        String json = om.writeValueAsString(state);
        assertEquals(false, json.contains("unclosedAlerts"), "空列表应通过 NON_NULL 省掉，避免状态文件膨胀");
    }
}
