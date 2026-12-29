# CustomerComplaintManagementSystem

企业微信会话存档与客户群监控后端（Spring Boot / Java 21）。本仓库为**脱敏后的代码快照**，不含生产配置、真实凭据、企业标识、运营数据与备份文件。

## 功能概览

- 多租户会话内容拉取与解密（企业微信会话存档 SDK）
- 客户群监控、敏感词与回复超时告警、告警闭环统计
- 问答库（团队档案灰度、影子问答、模型网关主备 failover）
- 文书助手（模板渲染 / PDF 导出）、团队播报、后台管理页面

## 本地构建

```bash
mvn clean package
```

需要 JDK 21 与 Maven。单元测试：

```bash
mvn test
```

## 部署前准备

1. 将 `src/main/resources/application.yml` 复制为外部覆盖配置，按需填写数据库、模型网关、机器人等参数；**密钥统一走环境变量或 600 权限的 `.env.qa`，不要写进仓库**。
2. 按企业微信官方文档获取 `libWeWorkFinanceSdk_Java.so`（Linux）或 Windows 对应 DLL，放到 `java.library.path` 所指目录；二进制 SDK 不随本仓库分发。
3. PDF 导出所需中文字体需自行准备，字体文件不随本仓库分发。
4. `data/` 下的企业配置、用户表、词库、断点、告警流水均由运行时生成，不入库。
5. 可参考 `start-app.sh`，通过 `APP_HOME` 指定部署目录后启动。

## 安全约定

- 所有配置模板中的密钥、数据库密码均为空或环境变量占位符。
- 示例中的企业 ID、IP、公司名、人名均为演示占位，与真实环境无关。
- 如需提交配置，请仅提交不含任何真实凭据的模板文件。
