# 预约成功事件

宠物主人提交预约后，诊疗服务确认预约已保存，并返回 HTTP `201`。给主人写入站内通知可以稍后完成。Compose 环境通过 RabbitMQ 传递 `AppointmentBooked`，消费者暂时离线时，诊疗服务仍能受理预约。

| 项目 | 值 |
| --- | --- |
| 事件 | `AppointmentBooked` v1 |
| 生产者 | `clinic-service` |
| 消费者 | `notification-service` |
| Exchange | `petcare.appointment.events`，持久化 Direct Exchange |
| Routing Key | `appointment.booked.v1` |
| Queue | `petcare.notification.appointment-booked.v1`，持久化队列 |
| 死信 Exchange | `petcare.appointment.events.dlx`，持久化 Direct Exchange |
| 死信 Queue | `petcare.notification.appointment-booked.v1.dlq`，使用相同 Routing Key |

## 消息示例

AMQP `content_type` 为 `application/json`，编码为 UTF-8，`message_id` 使用预约 ID。Routing Key 后缀标识契约版本。ID 使用 UUID，时间为 UTC ISO 8601 字符串。接收者、宠物名和医生名由通知服务从现有业务接口查询。

```json
{
  "appointmentId": "02aa04f2-131e-46d4-b9a8-6224aa1832ac",
  "petId": "d3665e87-8557-4006-9942-b9abcf42dc54",
  "doctorId": "a834ee1a-8747-4997-b721-c1ed9b0c891e",
  "startAt": "2026-12-01T01:30:00Z",
  "endAt": "2026-12-01T01:45:00Z",
  "bookedAt": "2026-11-30T06:00:00Z"
}
```

## 失败处理

1. 预约与发件箱记录在诊疗服务的同一数据库事务中提交。预约回滚时发件箱一同回滚。预约请求的幂等回放返回原预约。
2. 诊疗服务每秒扫描可投递记录，发送持久化消息。收到 broker 正向确认且没有收到不可路由退回后，删除发件箱记录。断线、超时或不可路由时记录 `appointment.booked.publish_retry`，该记录约 10 秒后可重试。首次启动由通知服务声明拓扑，此前尚未路由成功的记录会留在发件箱。
3. 通知服务写完独立事务后才确认消费。重复消息按 `通知类型 + 预约ID + 接收人ID` 的数据库唯一键去重。主人档案不存在时按现有规则跳过并记录 `notification.target_missing`。解析失败、依赖暂时不可用或写库失败会记录 `appointment.booked.consume_failed`，最多再尝试两次，仍失败时把消息送到死信队列供排查。
4. broker 收到消息后、发件箱记录删除前如果进程中断，恢复后可能再次投递。因此依靠消费者去重保障通知条数。单节点 broker 使用独立持久卷，节点或磁盘永久丢失时，已从发件箱移除的消息可能丢失。

预约消息的生产、消费和拓扑随 `APPOINTMENT_MESSAGING_ENABLED=true` 启用。根目录 Compose 为诊疗和通知服务开启此配置。单独运行服务时默认沿用现有 HTTP 转发，便于使用此前的本地开发方式。

## 运行

在根目录 `.env` 设置 `RABBITMQ_USERNAME` 和强随机 `RABBITMQ_PASSWORD`，已有 RabbitMQ 数据卷的登录凭据由首次初始化决定。管理端口默认只映射到宿主机 `127.0.0.1:15672`。完成项目现有的 Nacos 初始化和配置发布后执行以下命令。[项目启动说明](../README.md)

```bash
docker compose config --quiet
docker compose up -d --build --wait --wait-timeout 900
bash scripts/message-test.sh
docker compose logs --no-color clinic-service notification-service
```

脚本默认通过网关调用真实业务接口，每次创建独立的演示用户、宠物、医生、排班和预约，并按预约 ID 轮询站内通知。隔离环境可加 `--verify-buffering`，暂停并恢复通知服务，检查消息确实经过 RabbitMQ。[第 11 周验收记录](homework/week-11/index.md)
