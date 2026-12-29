package com.tencent;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;

/**
 * 冒烟测试：关闭 JNI 相关 Bean，避免 CI / 无动态库环境启动失败。
 */
@SpringBootTest(properties = "wework.finance.enabled=false")
class ApplicationSmokeTest {
    @Test
    void contextLoads() {
        // 校验 Spring 上下文可刷新；依赖 native 的集成测试应单独建模块并准备 WeWorkFinanceSdk。
    }
}
