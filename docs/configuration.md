# PetCare 的 Nacos Config

Compose 给 Java 网关和七个业务服务启用 Spring 的 `nacos` profile。每个服务通过
`spring.config.import` 读取自己的 properties 文件。Data ID 使用
`<服务名>.properties`，`PETCARE_ENV` 选择 `PETCARE_CONFIG_<环境>`，默认是
`dev`。表中每行的 Data ID 在所列的三个 Group 中各占一条配置。初始值由
`scripts/nacos-config.py seed` 发布。

| 环境 | Namespace ID | Group | 初始日志级别 | 用途 |
| --- | --- | --- | --- | --- |
| `dev` | `public` | `PETCARE_CONFIG_dev` | `INFO` | 本地开发和课程部署 |
| `test` | `public` | `PETCARE_CONFIG_test` | `WARN` | 自动验证和演示 |
| `prod` | `public` | `PETCARE_CONFIG_prod` | `INFO` | 部署到独立 Nacos 和数据库的生产环境 |

| Data ID | Group | 用途 |
| --- | --- | --- |
| `identity-service.properties` | `PETCARE_CONFIG_dev` / `PETCARE_CONFIG_test` / `PETCARE_CONFIG_prod` | 身份服务应用包日志级别 |
| `patient-service.properties` | `PETCARE_CONFIG_dev` / `PETCARE_CONFIG_test` / `PETCARE_CONFIG_prod` | 患者档案服务应用包日志级别 |
| `clinic-service.properties` | `PETCARE_CONFIG_dev` / `PETCARE_CONFIG_test` / `PETCARE_CONFIG_prod` | 诊疗服务应用包日志级别 |
| `pharmacy-service.properties` | `PETCARE_CONFIG_dev` / `PETCARE_CONFIG_test` / `PETCARE_CONFIG_prod` | 药房服务应用包日志级别 |
| `billing-service.properties` | `PETCARE_CONFIG_dev` / `PETCARE_CONFIG_test` / `PETCARE_CONFIG_prod` | 收费服务应用包日志级别 |
| `notification-service.properties` | `PETCARE_CONFIG_dev` / `PETCARE_CONFIG_test` / `PETCARE_CONFIG_prod` | 通知服务应用包日志级别 |
| `reporting-service.properties` | `PETCARE_CONFIG_dev` / `PETCARE_CONFIG_test` / `PETCARE_CONFIG_prod` | 报表服务应用包日志级别 |
| `gateway-service.properties` | `PETCARE_CONFIG_dev` / `PETCARE_CONFIG_test` / `PETCARE_CONFIG_prod` | 网关应用包日志级别和动态验证 |

以 `PETCARE_CONFIG_dev/gateway-service.properties` 为例，初始文件只有下面一行。

```properties
logging.level.com.zjgsu.sfy=INFO
```

## 启动与切换环境

从仓库根目录执行。首次部署先按 [README](../README.md) 创建本机 `.env` 并初始化
Nacos 管理员。

```bash
docker compose up -d --wait nacos
python3 scripts/nacos-config.py seed dev test
PETCARE_ENV=dev docker compose up -d --build --wait --wait-timeout 900
bash scripts/config-test.sh
```

- `seed` 只创建缺失记录。之后可在 Nacos 控制台编辑对应 Data ID。已在同一台主机运行
  Compose 时，打开 `http://127.0.0.1:18080`。异机访问可用
  `ssh -L 18080:127.0.0.1:18080 <用户>@<主机>` 转发。
- `PETCARE_ENV=test` 会选择测试组。运行完整测试栈时使用独立 Compose 项目及数据卷，
  并按需要放在独立主机上。第 10 周脚本在同一 Nacos 上启动一个无宿主机端口的临时测试
  网关，仅读取日志级别，因此可以和 dev 网关并行验证。
- Maven 测试继续使用工程自带的 Spring 测试配置，在本地运行。只有启用 `nacos` profile
  的应用才连接配置中心。
- 生产环境在独立的部署中使用专用 Nacos、凭据和数据卷。初始化后执行
  `python3 scripts/nacos-config.py seed prod`，在该部署的 `.env` 设置
  `PETCARE_ENV=prod` 和 `OPENAPI_PUBLIC=false` 再启动。
- Nacos Discovery 仍使用 `NACOS_GROUP` 和 `NACOS_NAMESPACE`。
  `PETCARE_ENV` 选择配置组，访问授权由 Nacos 凭据控制。独立部署的服务注册与数据库
  隔离由各自的基础设施负责。

## 动态刷新与凭据

修改属性后，Nacos 通知订阅的应用，Spring Cloud 更新其日志系统。
`config-test.sh` 查询网关容器内的
`http://127.0.0.1:8089/actuator/loggers/com.zjgsu.sfy`，比较 dev 和 test 的实际级别，
并核对两个容器的 ID、镜像和启动时间。脚本临时更新 dev，随后恢复并等待服务重新读取。
验证期间请暂停对同一条 dev 网关配置的手工编辑。

管理端口只监听容器内回环地址，且日志端点仅支持读取。Nacos 控制台、API 和 gRPC
端口只映射到部署主机的回环地址。数据库密码、JWT 签名密钥、内部服务令牌、管理员和
Nacos 凭据由本机 `.env` 或部署环境注入。模板使用占位值，`.env` 由 Git 忽略。
