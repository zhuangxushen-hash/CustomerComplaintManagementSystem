package com.tencent.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tencent.db.LocalDbService;
import com.tencent.dto.NotifyRecordView;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 超时告警「已回复闭环」统计：闭环事件关联、告警后响应时长、告警时超时时长、筛选与历史无数据口径。
 */
class NotifyRecordClosureTest {

    /** 客户末条 32 分钟前 → 现在告警 → 5 分钟后员工回复 */
    private static final long NOW_MS = System.currentTimeMillis();
    private static final long CUSTOMER_MSG_MS = NOW_MS - 32L * 60_000L;
    private static final long ALERT_MS = NOW_MS;
    private static final long REPLY_MS = NOW_MS + 5L * 60_000L;

    private SensitiveHitNotifyRecordService service(Path dir, String closureSince) {
        ObjectMapper om = new ObjectMapper();
        return new SensitiveHitNotifyRecordService(om, new LocalDbService(om), dir.toString(), 31, closureSince);
    }

    @Test
    void closureEventShouldMarkTimeoutRecordReplied(@TempDir Path dir) {
        SensitiveHitNotifyRecordService svc = service(dir, "2026-01-01");
        svc.appendReplyTimeoutNotify("测试租户", "wwtest", "roomA", "群A", 30,
                CUSTOMER_MSG_MS, "midA", 1L, "客户问进度", List.of("u1"), true);
        svc.appendReplyTimeoutNotify("测试租户", "wwtest", "roomB", "群B", 30,
                CUSTOMER_MSG_MS + 8L * 60_000L, "midB", 2L, "客户问价格", List.of("u1"), true);
        svc.appendReplyClosed("测试租户", "wwtest", "roomA", CUSTOMER_MSG_MS, ALERT_MS, REPLY_MS);

        List<NotifyRecordView> list = svc.readRecords(null, null, "reply_timeout", null, null, null, null);

        // 闭环事件行不进列表
        assertEquals(2, list.size());
        NotifyRecordView replied = list.stream().filter(v -> "roomA".equals(v.getRoomId())).findFirst().orElseThrow();
        NotifyRecordView unreplied = list.stream().filter(v -> "roomB".equals(v.getRoomId())).findFirst().orElseThrow();

        assertEquals(Boolean.TRUE, replied.getReplied());
        // 响应时长从告警算起：告警 → 回复 = 5 分钟
        assertEquals(5L, replied.getReplyLatencyMinutes());
        // 告警时已超时：客户末条 → 告警 = 32 分钟
        assertEquals(32L, replied.getOvertimeMinutes());
        assertNotNull(replied.getRepliedAt());
        assertNotNull(replied.getAlertTime());

        // 未回复记录同样标注告警时超时时长（客户末条 → 告警行时间）
        assertEquals(Boolean.FALSE, unreplied.getReplied());
        assertNull(unreplied.getReplyLatencyMinutes());
        assertNotNull(unreplied.getOvertimeMinutes());
    }

    @Test
    void repliedFilterShouldNarrowResult(@TempDir Path dir) {
        SensitiveHitNotifyRecordService svc = service(dir, "2026-01-01");
        svc.appendReplyTimeoutNotify("测试租户", "wwtest", "roomA", "群A", 30,
                CUSTOMER_MSG_MS, "midA", 1L, "客户问进度", List.of("u1"), true);
        svc.appendReplyTimeoutNotify("测试租户", "wwtest", "roomB", "群B", 30,
                CUSTOMER_MSG_MS + 8L * 60_000L, "midB", 2L, "客户问价格", List.of("u1"), true);
        svc.appendReplyClosed("测试租户", "wwtest", "roomA", CUSTOMER_MSG_MS, ALERT_MS, REPLY_MS);

        List<NotifyRecordView> onlyReplied = svc.readRecords(null, null, "reply_timeout", null, null, null, "yes");
        List<NotifyRecordView> onlyUnreplied = svc.readRecords(null, null, "reply_timeout", null, null, null, "no");

        assertEquals(1, onlyReplied.size());
        assertEquals("roomA", onlyReplied.get(0).getRoomId());
        assertEquals(1, onlyUnreplied.size());
        assertEquals("roomB", onlyUnreplied.get(0).getRoomId());
    }

    /** 闭环统计上线前的历史告警：replied 应为 null（页面显示「—」），不算未回复。 */
    @Test
    void recordBeforeClosureSinceShouldHaveNullReplied(@TempDir Path dir) {
        SensitiveHitNotifyRecordService svc = service(dir, "2099-01-01");
        svc.appendReplyTimeoutNotify("测试租户", "wwtest", "roomA", "群A", 30,
                CUSTOMER_MSG_MS, "midA", 1L, "客户问进度", List.of("u1"), true);

        List<NotifyRecordView> list = svc.readRecords(null, null, "reply_timeout", null, null, null, null);

        assertEquals(1, list.size());
        assertNull(list.get(0).getReplied());
        assertTrue(svc.readRecords(null, null, "reply_timeout", null, null, null, "no").isEmpty());
    }

    /** 敏感词告警不参与闭环统计，始终 replied=null。 */
    @Test
    void sensitiveHitShouldNotCarryReplied(@TempDir Path dir) {
        SensitiveHitNotifyRecordService svc = service(dir, "2026-01-01");
        svc.appendAfterNotifyAttempt("测试租户", "wwtest", "roomC", "群C", List.of("投诉"), "客户说要投诉",
                3L, "midC", List.of("u1"), true);

        List<NotifyRecordView> list = svc.readRecords(null, null, "sensitive_hit", null, null, null, null);

        assertEquals(1, list.size());
        assertNull(list.get(0).getReplied());
    }

    /** 旧状态无告警时间（alertEpochMs<=0）时，响应时长回退为「客户末条 → 回复」。 */
    @Test
    void missingAlertTimeShouldFallbackToCustomerMessage(@TempDir Path dir) {
        SensitiveHitNotifyRecordService svc = service(dir, "2026-01-01");
        svc.appendReplyTimeoutNotify("测试租户", "wwtest", "roomA", "群A", 30,
                CUSTOMER_MSG_MS, "midA", 1L, "客户问进度", List.of("u1"), true);
        svc.appendReplyClosed("测试租户", "wwtest", "roomA", CUSTOMER_MSG_MS, 0L, REPLY_MS);

        List<NotifyRecordView> list = svc.readRecords(null, null, "reply_timeout", null, null, null, "yes");

        assertEquals(1, list.size());
        assertEquals(37L, list.get(0).getReplyLatencyMinutes());
    }
}
