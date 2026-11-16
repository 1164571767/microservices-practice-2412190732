# API Gateway 安全边界

浏览器和外部 API 客户端使用 `http://localhost:8080`，端口可用 `APP_PORT` 调整。浏览器从同一入口加载 Vue 静态资源和调用 API。

## 登录与会话

1. 客户端向 `POST /api/auth/login` 提交用户名和密码。identity-service 比对 BCrypt 哈希，成功后返回 HS256 JWT access token 和不透明的 refresh token。数据库保存 `users.password_hash`，refresh token 只保存 SHA-256 摘要。
2. 客户端以 `Authorization: Bearer <access-token>` 发起受保护请求。网关将此凭据发送到容器网络上的 `GET /api/identity/me`。identity-service 检查签名、发行方、有效期、`typ=access`、账号启用状态和会话版本。网关根据验证成功后返回的用户 ID 和角色决定是否转发，身份服务不可用时返回 `503 DEPENDENCY_UNAVAILABLE`。
3. 网关清除客户端提供的 `X-User-*`、`X-Auth-*`、`X-Authenticated-*`、`X-Identity-*`、`X-Service-Token` 等身份头，再写入已验证的 `X-User-Id` 和 `X-User-Roles`，并转发原始 Bearer token。下游按 JWT 独立验签并检查会话和业务权限，身份头不参与下游授权。开放登录、注册和刷新请求会丢弃客户端的 Authorization 及身份头。
4. 缺失、失效或签名被修改的 token 返回 `401 AUTH_UNAUTHENTICATED`。有效 token 缺少所需角色时返回 `403 AUTH_FORBIDDEN`。access token 默认 15 分钟，refresh token 默认 7 天且每次使用后轮换。密码、角色或账号启用状态变更会撤销旧会话。

共享验签密钥来自本地环境的 `JWT_SECRET`，网关无需读取签发密钥。线上由 HTTPS 入口转发到网关。

## 角色权限

| 角色 | 典型权限 |
| --- | --- |
| OWNER | 查看自己的账号和宠物资料，按业务规则管理自己的预约 |
| DOCTOR | 执行医生诊疗工作及获授权的临床操作 |
| STAFF | 使用接待、档案和收费工作台 |
| PHARMACY | 管理库存、发药 |
| ADMIN | 查询和管理员工账号及其操作记录，执行其他管理员操作 |

网关对 `/api/identity/employees` 及其子路径、`POST /api/identity/users` 强制要求 `ADMIN`。identity-service 的方法级权限保留以保护同一批接口，其他资源归属和细粒度权限由各业务服务判定。

## 网关路由

`compose.yaml` 通过 `SPRING_APPLICATION_JSON` 配置 Spring Cloud Gateway 的 `Path` 路由。网关以 Compose 服务名寻址，保留原请求方法、路径和查询参数。`GatewayAuthorization` 全局过滤器在向下游转发前执行鉴权。

| 路径 | 目标 | 网关规则 |
| --- | --- | --- |
| `GET /api/health` | 网关 | 公开存活探针，保留 `/gateway-health` 兼容原检查 |
| `/api/auth/**` | identity-service | POST 登录、注册、刷新公开，其余要求登录 |
| `/api/identity/**` | identity-service | 要求登录，员工管理和开通账号要求 ADMIN |
| `/api/owner/**` | patient-service | 要求登录 |
| `/api/appointment/**`、`/api/medical/**` | clinic-service | 要求登录 |
| `/api/pharmacy/**` | pharmacy-service | 要求登录 |
| `/api/billing/**` | billing-service | 要求登录 |
| `/api/notification/**` | notification-service | 要求登录 |
| `/api/reporting/**` | reporting-service | 要求登录 |
| `/internal/**` | 网关直接处理 | 返回 404 |

默认 Compose 在宿主机只发布网关业务端口，七个应用的 8080 仅在 Compose 网络可访问。内部 HTTP 接口另外要求独立的 `X-Service-Token`。Nacos 管理端口绑定回环地址。旧周次的诊断脚本可在隔离环境显式叠加 `compose.debug.yaml`，它临时把应用端口映射到宿主机回环地址，服务端 JWT、角色和资源检查仍然生效。
