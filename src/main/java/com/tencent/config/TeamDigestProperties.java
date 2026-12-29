package com.tencent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * 团队负责人工作日播报（定时汇总 + 应用消息推送）配置。
 * <p>对应配置前缀 {@code wework.team-digest.*}。名单（负责人 / 管理层）走本地 JSON，
 * 由后台接口维护；本类只放开关、时间、节假日 API 等运行参数。</p>
 */
@Data
@ConfigurationProperties(prefix = "wework.team-digest")
public class TeamDigestProperties {

    /** 总开关，默认关闭；确认名单后再打开 */
    private boolean enabled = false;

    /** 工作日播报小时（24 小时制，0-23）。默认 9/11/13/15/17/19。 */
    private List<Integer> hours = new ArrayList<>(List.of(9, 11, 13, 15, 17, 19));

    /** 周报开关（每周一发送上周一~周日；遇非工作日顺延到下一工作日，受总开关约束）。 */
    private boolean weeklyEnabled = true;

    /** 周报发送小时（24 小时制），默认 9 点。 */
    private int weeklyHour = 9;

    /** 月报开关（每月 1 号发送上月 1 号~月末；遇非工作日顺延到下一工作日，受总开关约束）。 */
    private boolean monthlyEnabled = true;

    /** 月报发送小时（24 小时制），默认 9 点。 */
    private int monthlyHour = 9;

    /** 每日滚动生成周报/月报快照的开关（仅落盘供固定链接查看，不推企微消息）。 */
    private boolean rollingSnapshotEnabled = true;

    /** 每日滚动快照生成小时（24 小时制），默认凌晨 1 点。 */
    private int rollingSnapshotHour = 1;

    /**
     * 名单存储路径（相对进程工作目录），负责人 / 管理层 userid 都在此文件。
     */
    private String recipientsStorePath = "data/team-digest-recipients.json";

    /**
     * 节假日 API：国内 timor.tech 免费接口，带调休判断（type: 0 工作日 / 1 周末 / 2 节日 / 3 调休补班）。
     * 留空则退化为「仅按周一至周五」判断，且不发假期汇总。
     */
    private String holidayApiUrl = "https://timor.tech/api/holiday/info/";

    /** 节假日 API 超时（毫秒） */
    private int holidayApiTimeoutMs = 5000;

    /** 节假日判定缓存天数（按自然日缓存 type，避免每次请求都打 API） */
    private int holidayCacheDays = 400;

    /**
     * 邮件通道预留：当前只留配置位，不实现发信（生产 25/465/587 出站被封）。
     * 后续接 HTTPS 邮件网关时在这里加 send-url / send-key，发送侧已留扩展点。
     */
    private boolean emailEnabled = false;
    private String emailSendUrl = "";

    /** 榜单快照目录（消息里只留数字+链接，榜单明细落盘供 H5 读取）。 */
    private String snapshotDir = "data/team-digest-snapshots";

    /** 快照保留天数。 */
    private int snapshotRetentionDays = 31;

    /**
     * H5 榜单页对外的可信域名映射（corpid → host，仅域名不含协议/路径）。
     * 留空的 corpid 不发链接、正文降级为纯数字；不同企业走各自 Nginx / 代理转发到本机 8866。
     */
    private java.util.Map<String, String> hosts = new java.util.HashMap<>();

    /** H5 页在 nginx 中的路径（以 / 开头），默认 /team-digest.html。 */
    private String pagePath = "/team-digest.html";
}
