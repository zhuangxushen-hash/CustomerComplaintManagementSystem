package com.tencent.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.ArrayList;
import java.util.List;

/**
 * 会话内容存储（MySQL）相关配置。
 * <p>对应配置前缀：{@code wework.finance.archive-db.*}。仅在 {@code enabled=true} 时，
 * {@link com.tencent.db.ArchiveDbConfig} 才会装配 DataSource 与入库/查询服务，否则完全不启用，
 * 不影响现有基于文件（{@code data/}）的敏感词告警与 SLA 逻辑。</p>
 */
@Data
@ConfigurationProperties(prefix = "wework.finance.archive-db")
public class FinanceArchiveDbProperties {

    /** 是否启用「会话内容落库」总开关，默认关闭，开启后才会连接 MySQL */
    private boolean enabled = false;

    /** JDBC 连接地址，例如 jdbc:mysql://127.0.0.1:3306/wecom_archive?useUnicode=true&characterEncoding=utf8 */
    private String url = "";

    /** 数据库账号 */
    private String username = "";

    /** 数据库密码 */
    private String password = "";

    /** 连接池初始大小 */
    private int initialSize = 2;

    /** 连接池最大大小 */
    private int maxPoolSize = 8;

    /** 每次批量写入的最大条数（防止一次 INSERT 过长） */
    private int batchSize = 500;

    /**
     * 是否回查「企微客户群名称」，为空或 false 时群名列可为空（依赖自建应用群信息秘钥，仅在敏感词等已有场景配置）。
     */
    private boolean resolveRoomName = false;
}