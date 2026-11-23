# 第 10 周 · Nacos 配置中心

公开仓库 [microservices-practice-2412190732](https://github.com/1164571767/microservices-practice-2412190732)。
本周提交位于 [codex/week10-nacos-config](https://github.com/1164571767/microservices-practice-2412190732/tree/codex/week10-nacos-config)。

## 配置中心

Java 网关和身份、患者档案、诊疗、药房、收费、通知、报表七个服务引入
`spring-cloud-starter-alibaba-nacos-config`。Compose 启用 `nacos` profile，每个服务
通过 `spring.config.import` 读取自己的 `<服务名>.properties`。Nacos 中集中保存
应用包 `com.zjgsu.sfy` 的日志级别。

```bash
docker compose config --quiet
docker compose up -d --wait nacos
python3 scripts/nacos-check.py --initialize   # 全新 Nacos 数据卷首次执行
python3 scripts/nacos-config.py seed dev test
docker compose up -d --build --wait --wait-timeout 900
docker compose logs --no-color | grep 'PETCARE_CONFIG_dev.*success'
```

初始化和凭据设置见 [README](../../../README.md)。本次环境的 Nacos 已初始化，
发布前按 Group 检查既有配置，首次创建 dev/test 各 8 条记录。切换后，八个
应用分别记录了对应 Data ID 在 `PETCARE_CONFIG_dev` 的加载成功。

![八个应用加载各自的 Nacos 配置](screenshots/01-config-center.png)

## 多环境配置

同一 Data ID 在不同环境使用不同 Group。dev 默认 `INFO`，test 默认 `WARN`。
prod 使用独立部署，启动前用 `python3 scripts/nacos-config.py seed prod` 发布对应
Group，再设置 `PETCARE_ENV=prod`。全部 Data ID、Group 和用途见 [配置清单](../../configuration.md)。

```bash
python3 scripts/nacos-config.py seed dev test
bash scripts/config-test.sh
```

Ubuntu 上并行运行的 dev/test 网关分别读到 `INFO` 和 `WARN`。发布 dev 后，
test 网关保持 `WARN`。prod 的配置发布和启动流程已定义，本次实测范围是 dev/test。

## 动态配置验证

```bash
bash scripts/config-test.sh
```

脚本启动临时 test 网关，从两个网关容器内的只读 Actuator `loggers` 端点读取实际
日志级别。它把 `PETCARE_CONFIG_dev/gateway-service.properties` 改为 `DEBUG`，
等待 dev 生效，再恢复 `INFO` 并复核。脚本比较容器 ID、镜像 ID 和启动时间，
以证明两次更新都通过运行中的 Spring 日志系统完成。

实测 dev 从 `INFO` 到 `DEBUG` 再恢复 `INFO`，test 始终为 `WARN`，
两个容器的 ID、镜像 ID 和启动时间均保持一致。

![实测日志级别、环境隔离与进程状态](screenshots/02-dynamic-refresh.png)

## 安全配置

Nacos 中只发布非敏感日志配置。数据库口令、JWT 签名密钥、内部服务令牌、管理员
和 Nacos 凭据留在本机 `.env` 或部署环境。仓库提供 `.env.example` 和 README 配置步骤。
Nacos 端口映射到宿主机回环地址，网关管理端口监听在容器回环地址。

```bash
git check-ignore .env
git ls-files -- .env
mvn -B -f services/pom.xml verify
```

第一条命令输出 `.env`，第二条命令无输出。Maven 在八个服务模块中共执行
161 项测试，全部通过。通过网关的对外端口请求日志管理 URI 返回 HTTP 404。

## Ubuntu 部署与清理

2026-11-23 在 Ubuntu 原位升级 PetCare，沿用现有 Compose 项目以及 Nacos 和
七个 MySQL 实例。镜像构建和临时网关验证结束后，使用服务名定向替换八个应用容器。

```bash
docker compose up -d --no-deps --no-build --wait --wait-timeout 600 \
  identity-service patient-service clinic-service pharmacy-service \
  billing-service notification-service reporting-service gateway-service
curl -fsS http://127.0.0.1:18090/api/health
bash scripts/config-test.sh
docker compose ps
```

网关返回 `{"status":"UP"}`，八个应用容器及八个基础设施容器均为健康状态。切换前后的
Nacos 和 MySQL 容器、启动时间及挂载卷一致。上线复测通过后，用旧项目的 Compose 文件
执行 `down --remove-orphans`，清理第 09 周隔离验证的 6 个容器和 1 个网络，保留数据卷。

## 作业系统填写材料

1. **配置中心**。公开仓库地址见本页开头。Java 网关和七个业务服务已通过 Spring Config
   Import 接入 Nacos，应用包日志级别按服务集中管理，验证证据来自 Ubuntu 服务启动日志。
   上传 `01-config-center.png`。
2. **多环境配置**。dev、test、prod 分别使用独立的 Nacos Config Group，按相同 Data ID
   查找各自配置。Ubuntu 上并行验证了 dev 的 INFO 和 test 的 WARN，更新 dev 后 test
   保持 WARN。prod 已定义独立部署方式和发布命令。
3. **动态配置验证**。运行 `bash scripts/config-test.sh`，只发布 dev 网关的日志配置。
   运行中的网关从 INFO 变为 DEBUG，再恢复 INFO，容器 ID、镜像和启动时间一致。
   上传 `02-dynamic-refresh.png`。
4. **安全配置**。数据库、JWT、服务间调用和 Nacos 凭据通过本机环境注入。Git 只跟踪
   占位模板，README 记录了生成凭据与启动方式。Nacos 和只读日志管理端口均限制在回环地址。
