# 第 11 周 · RabbitMQ 领域事件

2026-11-30 在 VMware Ubuntu 上的独立 Compose 项目 `petcare-week11-verify` 中验收，使用独立数据库和 RabbitMQ 数据卷。为控制资源占用，验收通过回环端口直连四个业务服务，使用同一个 MySQL 实例的独立 schema。仓库默认 Compose 的网关、Nacos 和数据库编排按原方式运行。[公开仓库](https://github.com/1164571767/microservices-practice-2412190732)

## 设计领域事件

诊疗服务在预约成功时产生 `AppointmentBooked`。它把预约和待发送事件放在同一数据库事务中提交，由发件箱后台任务向 RabbitMQ 发送。通知服务异步消费消息，为主人生成一条 `APPOINTMENT_BOOKED` 站内通知。预约 API 的成功取决于诊疗服务的事务提交，所以通知服务暂停期间仍可正常创建预约。幂等回放返回同一个预约 ID，消息重复投递时，通知表唯一键保护每位接收人的通知条数。[事件字段、拓扑和 JSON 示例](../../messaging.md)

```bash
bash scripts/message-test.sh --verify-buffering
```

实测暂停消费者后，首次预约和同键回放都返回 HTTP `201`，预约 ID 均为 `01a22b12-d466-7d33-943f-397d86af9626`。主队列只增加 1 条消息。

## 集成 RabbitMQ

根目录 `compose.yaml` 增加 `rabbitmq:4.3.6-management`、持久卷和健康检查。启用消息后，诊疗服务会在 broker 确认且路由成功后清理发件箱记录。通知服务把多次处理失败的消息送入死信队列。主队列为 `petcare.notification.appointment-booked.v1`，死信队列以 `.dlq` 结尾。[配置和启动步骤](../../messaging.md#运行)

```bash
docker compose config --quiet
docker compose up -d --build --wait --wait-timeout 900
docker compose logs --no-color clinic-service notification-service
```

Compose 配置检查通过。Ubuntu 上的诊疗和通知镜像构建成功，诊疗数据库应用了 `V21__appointment_event_outbox.sql`，运行中的 RabbitMQ 报告版本 `4.3.6`。

在独立环境执行 `docker compose stop rabbitmq` 后，新的预约仍返回 HTTP `201`，诊疗服务记录 `appointment.booked.publish_retry`。执行 `docker compose start rabbitmq` 后，预约事件补发成功，通知 API 查到同一预约的通知。再向主 Exchange 发送一条无效 JSON，通知服务记录了 3 次处理失败，死信队列的 Ready 从 0 变为 1。

![RabbitMQ 重启补发成功，格式错误消息经过三次尝试后进入死信队列](screenshots/04-retry-and-dead-letter.png)

## 可观察证据

RabbitMQ 管理界面显示主队列 `Ready=1` 和空的死信队列。诊疗服务的 `appointment.booked.published` 与通知服务的 `appointment.booked.consumed` 使用同一个预约 ID。恢复消费者后，主人通知 API 从 0 条变为 1 条，类型为 `APPOINTMENT_BOOKED`，其中 `sourceId` 等于预约 ID。

```bash
docker compose logs --no-color clinic-service notification-service |
  grep -E 'appointment\.booked\.(published|consumed)'
```

![RabbitMQ 4.3.6 管理界面的主队列和死信队列，主队列有一条待处理消息](screenshots/01-rabbitmq-queues.png)

![诊疗服务发布和通知服务消费同一笔预约的日志](screenshots/02-publish-consume.png)

## 测试

两个验收命令均通过真实 API 创建独立演示数据，然后轮询主人通知。`--verify-buffering` 适用于独立测试环境，会暂时停止并恢复 `notification-service`，并检查 RabbitMQ 的 Ready、Unacked 和消费者数量。

```bash
bash scripts/message-test.sh
bash scripts/message-test.sh --verify-buffering
mvn -B -f services/pom.xml verify
```

Ubuntu 脚本返回 `PASS appointment-to-notification flow`。消息消费后 `Ready=0`、`Unacked=0`，该预约的匹配通知数为 1。在 Git 当前基线加本次变更的干净源码中，八个服务共 161 项 Maven 测试全部通过。原工作区已有的未跟踪代码导致患者服务编译报错，以及诊疗服务测试出现重复 Bean，故完整构建结果取自干净源码。

![端到端脚本输出，包含预约 HTTP 201、队列积压、通知 API 结果与 PASS](screenshots/03-message-test.png)
