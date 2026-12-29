package com.tencent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

@Data
@ConfigurationProperties(prefix = "wework.finance")
public class FinanceArchiveProperties {

    private boolean enabled = true;

    /**
     * 企微 Finance SDK 原生库目录（Linux 部署必填）。
     * Windows 可留空（依赖 PATH / java.library.path 中的 WeWorkFinanceSdk.dll）。
     * Linux 目录内需含 {@code libWeWorkFinanceSdk_Java.so}，通常还有 {@code libWeWorkFinanceSdk.so}。
     */
    private String nativeLibDir = "";

    /** 企业 ID */
    private String corpid = "";

    /** 管理后台「聊天内容存档」Secret（yml 兜底拉取 JNI 使用） */
    private String sessionArchiveSecret = "";

    /**
     * yml 兜底租户下，用于「获取客户群详情」等接口的自建应用 Secret（可选）。
     */
    private String groupInfoSecret = "";

    /**
     * yml 兜底租户对应、与 {@link #groupInfoSecret} 同属自建应用的 AgentId（可选，便于管理/排障）。
     */
    private String agentId = "";

    /**
     * yml 兜底租户：业务「超时未回复」阈值（分钟），默认 120（等同原 2 小时）。
     */
    private int replyTimeoutMinutes = 120;

    /**
     * yml 兜底租户：通知人员 userid 列表。
     */
    private List<String> notifyUserIds = new ArrayList<>();

    /**
     * 全局 RSA 解密私钥 PEM 文件路径（{@code classpath:…} 或磁盘）。
     * 当 {@code wework-configs.json} 中某租户未配置 {@code privateKeyPem} 时，回退使用本路径加载 PEM 文件。
     */
    private String privateKeyPath = "";

    private int timeoutSeconds = 30;

    /**
     * 定时拉取会话存档并做敏感词扫描的相关参数。
     * 对应配置前缀：{@code wework.finance.schedule.*}
     */
    private Schedule schedule = new Schedule();

    @Data
    public static class Schedule {

        /**
         * 是否启用「会话存档定时拉取 + 敏感词扫描」总开关。
         * 若为 false：不注册基于 {@link org.springframework.scheduling.TaskScheduler} 的周期性任务，
         * 仍可通过 REST 手动拉取。
         */
        private boolean enabled = true;

        /**
         * 单次 JNI {@code GetChatData} 请求的条数上限（官方限制 ≤1000）。
         * 定时任务每一批至多拉取本配置指定的条数；无新消息或本批不足此条数时结束本轮连续拉取。
         */
        private int pullLimit = 100;

        /**
         * 单次 Cron 触发内至多连续拉取多少批；余量在下个调度周期继续。
         * <p>{@code <= 0} 表示<strong>不限制</strong>批次数：在同一次触发内一直拉到「无新消息」「本批条数 &lt; pullLimit」或失败为止
         *（积压极大时单次任务可能占用较长时间，请确保 {@code spring.task.scheduling.pool.size} 足够）。</p>
         */
        private int maxPullBatchesPerTick = 500;

        /**
         * 多租户 seq 文件目录：每个企业在该目录下独占一个文件 {@code {corpid}_seq.txt}（corpid 经安全化），
         * 记录该企业「已消费的最大 seq」。yml 兜底租户使用当前配置的 {@code corpid}。
         */
        private String seqStoreDir = "data/wework-finance-seq";

        /**
         * 当 {@code wework-configs.json} 中没有任何「启用」企业时，是否仍按 yml 中的
         * {@code wework.finance.corpid}/{@code session-archive-secret} 注册<strong>单路</strong>兜底定时任务。
         * <p>便于仅维护 application.yml、不使用配置中心的部署方式。</p>
         */
        private boolean fallbackYamlTenant = true;
    }
}
