package com.tencent.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

import com.tencent.entity.WeWorkConfig;
import com.tencent.service.BranchCompanyService;
import com.tencent.service.WeWorkConfigService;
import com.tencent.wework.FinanceNativeLibrary;
import com.tencent.config.FinanceArchiveProperties;

import java.util.stream.Collectors;

// 在应用启动时初始化企业微信配置
@Slf4j
@Component
public class ApplicationStartupConfig implements ApplicationRunner {

    private static String formatConfigLogSafe(WeWorkConfig c) {
        boolean hasArchive = c.getSessionArchiveSecret() != null && !c.getSessionArchiveSecret().isBlank();
        boolean hasGroup = c.getGroupInfoSecret() != null && !c.getGroupInfoSecret().isBlank();
        boolean pk = c.getPrivateKeyPem() != null && !c.getPrivateKeyPem().isBlank();
        String aid = c.getAgentId() == null || c.getAgentId().isBlank() ? "—" : c.getAgentId();
        return String.format(
                "%s[id=%s,corpid=%s,agentId=%s,sessionArchiveSecretConfigured=%s,groupInfoSecretConfigured=%s,privateKeyConfigured=%s,enabled=%s]",
                c.getName(), c.getId(), c.getCorpid(), aid, hasArchive, hasGroup, pk, c.getEnabled());
    }

    @Autowired
    private BranchCompanyService branchCompanyService;

    @Autowired
    private WeWorkConfigService configService;

    @Autowired
    private FinanceArchiveProperties financeArchiveProperties;

    @Override
    public void run(ApplicationArguments args) throws Exception {
        log.info("应用启动完成，开始初始化分公司与企业微信配置");

        try {
            branchCompanyService.init();
            configService.initAfterBranches();

            int configCount = configService.getConfigCount();
            int enabledCount = configService.getEnabledConfigCount();

            log.info("企业微信配置初始化完成, 总配置数: {}, 启用配置数: {}", configCount, enabledCount);

            if (configCount == 0) {
                log.warn("当前没有配置任何企业微信，请在浏览器打开管理页添加配置（默认 http://localhost:8866/ ）");
            } else {
                String summary =
                        configService.getAllConfigs().stream()
                                .map(ApplicationStartupConfig::formatConfigLogSafe)
                                .collect(Collectors.joining("; "));
                log.info("企业微信配置摘要（不落 Secret / RSA PEM 明文）：{}", summary);
            }

            if (financeArchiveProperties.isEnabled()) {
                try {
                    FinanceNativeLibrary.ensureLoaded(financeArchiveProperties.getNativeLibDir());
                    log.info(
                            "[会话存档] Finance JNI 原生库已加载 nativeLibDir={}",
                            financeArchiveProperties.getNativeLibDir() == null
                                            || financeArchiveProperties.getNativeLibDir().isBlank()
                                    ? "(java.library.path / 系统默认)"
                                    : financeArchiveProperties.getNativeLibDir());
                } catch (UnsatisfiedLinkError e) {
                    log.error(
                            "[会话存档] Finance JNI 原生库加载失败，定时拉取将不可用。Linux 请配置 wework.finance.native-lib-dir 指向 SDK 目录",
                            e);
                }
            }
        } catch (Exception e) {
            log.error("初始化企业微信配置失败", e);
            throw new RuntimeException("初始化企业微信配置失败", e);
        }
    }
}