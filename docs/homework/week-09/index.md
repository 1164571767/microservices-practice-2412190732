# 第 09 周 API Gateway 与 JWT 认证

项目仓库 [宠医通微服务实践](https://github.com/1164571767/microservices-practice-2412190732)。

## API Gateway

`services/gateway-service/` 是独立 Maven 工程，使用 Java 25、Spring Boot 4.0.8 和 Spring Cloud Gateway WebFlux。Compose 默认发布 8080，前端静态资源和 API 共用入口。根目录 `compose.yaml` 配置 9 个 `Path` 路由，使用容器服务名转发到 7 个业务服务。完整路由表见 [安全说明](../../security.md)。

从仓库根目录执行。新数据卷先按 [第 07 周](../week-07/index.md#首次部署与初始化) 初始化 Nacos，并按 README 配置演示管理员。

~~~bash
docker compose config --quiet
docker compose up -d --build --wait --wait-timeout 900
docker compose ps
curl -fsS http://127.0.0.1:8080/api/health
bash scripts/auth-test.sh
~~~

根 Compose 与第 08 周诊断配置均通过 `config --quiet`。配置检查确认所有业务服务均无宿主机端口映射。使用本机网关、三个 Spring Boot 服务和隔离 MySQL 库联调，健康探针返回 `200 UP`，身份、患者及诊疗三条服务路由均返回 200。

![Compose 路由和实际 HTTP 响应](screenshots/01-api-gateway.png)

Ubuntu 隔离 Compose 项目从公开提交 `cdeb92d` 构建 Java 网关镜像，并运行身份、患者、诊疗服务以及独立的 MySQL 和 Nacos。网关容器以 Java 25 启动并进入 `healthy`。从回环入口 `127.0.0.1:44880` 实测 `/api/health` 返回 `UP`，前端首页和 `/settings/users` 返回同一入口页面，JavaScript 静态资源可访问。三个业务容器均无宿主机端口映射。

![Java 网关镜像构建、容器健康和脚本复测](screenshots/05-compose-runtime.png)

## 认证服务

现有 `identity-service` 的 `POST /api/auth/login` 使用 BCrypt 校验密码并返回 JWT access token，签发时带用户 ID、角色和会话版本。数据库字段是 `users.password_hash`。测试使用脚本新建的 `OWNER` 和从本地 `.env` 初始化的 `ADMIN`。脚本验证正确和错误密码，也会修改一次 JWT 签名并确认返回 401。

~~~bash
mvn -B -f services/identity-service/pom.xml verify
bash scripts/auth-test.sh
~~~

identity-service 的 Maven 校验通过 16 项测试。真实登录成功，错误密码和修改 JWT 签名均返回 401。隔离库中的 3 个测试账号密码存储格式均为 BCrypt。

![注册、登录、验签和数据库密码哈希检查](screenshots/02-identity-jwt.png)

## 网关鉴权

网关对受保护请求调用 `identity-service` 的 `/api/identity/me` 验证 JWT 和会话，无有效凭据时返回 401。网关对员工管理路径和开通账号要求 `ADMIN`，`OWNER` 访问员工列表返回 403。网关删除客户端身份头，再写入来自已核验资料的用户 ID 和角色。下游凭 Bearer JWT 独立验签和授权。默认编排只发布网关业务端口，内部路径也无法从网关访问。

~~~bash
mvn -B -f services/gateway-service/pom.xml verify
bash scripts/auth-test.sh
~~~

无 Token 请求返回 401。OWNER 携带有效 Token 可访问本人资料，访问管理路径返回 403。OWNER 注入 `ADMIN` 身份头仍返回 403，真实管理员访问返回 200，内部路径返回 404。Java 网关的 15 项 HTTP 集成测试检查了鉴权拒绝、身份头替换、请求转发和身份服务故障。测试直接从接收请求的测试上游断言，缺少权限的请求在网关被拦截。

![401、403、200 和身份头转发断言](screenshots/03-gateway-authorization.png)

## 测试脚本

~~~bash
bash -n scripts/auth-test.sh
bash scripts/auth-test.sh
bash scripts/auth-test.sh
~~~

脚本每次注册一个随机的主人演示账号，使用环境中配置的管理员登录。每条 HTTP 断言输出 `PASS`，失败输出 `FAIL` 并退出 1。通过时退出 0，终端输出省略密码、签发密钥和 Token。请在演示环境运行。

本机和隔离 Docker 环境各连续运行两次，每次通过 16 项 HTTP 检查并退出 0。本机关闭网关后再次运行，脚本在健康检查上报告连接失败并退出 1。截图由实际测试输出节选生成。

![连续两次通过和离线失败的退出码](screenshots/04-auth-test.png)

## 作业系统填写文本

1. **API Gateway**。Java 网关默认监听 8080，`/api/health` 返回 UP。Compose 配置 9 条按服务名转发的路由，隔离 Docker 环境实测身份、患者和诊疗服务可通过同一入口访问。上传 `01-api-gateway.png` 和 `05-compose-runtime.png`。
2. **认证服务**。identity-service 使用 BCrypt 校验密码，登录返回 JWT，演示账号覆盖 OWNER 和 ADMIN。脚本验证正确密码登录成功、错误密码和签名被修改的 Token 返回 401。上传 `02-identity-jwt.png`。
3. **网关鉴权**。未登录访问返回 401，OWNER 携带有效 Token 可读取自己的账号，访问员工列表返回 403。伪造管理员身份头同样返回 403，ADMIN 可以正常查询。上传 `03-gateway-authorization.png`。
4. **测试脚本**。运行 `bash scripts/auth-test.sh` 验证登录、验签、授权和越权。连续两次各通过 16 项检查，退出码均为 0。网关离线时退出码为 1。上传 `04-auth-test.png`。
