# 互动数据一致性说明

## 数据怎么走

- 点赞、收藏、评分：请求先在同一个 MySQL 事务中写事实表、聚合计数和 `outbox_event`。
- 当前默认启用 RabbitMQ：事务提交后先尝试删除缓存，避免紧接着刷新的请求读到旧值；Outbox 随后经 RabbitMQ 投递，由消费者再次删除缓存。提交后删除失败不影响已经提交的业务，持久化事件负责补偿。重复消息只会重复执行 `DEL`，不会重复修改业务数据。
- 新社区列表、详情、编辑详情和租房匹配复用互动缓存服务，按当前用户批量读取点赞/收藏状态；缺失项最多分两次查询 MySQL，并写入 300～360 秒缓存。游客不生成用户状态缓存。旧版查询继续使用相同的键；Redis 故障时回源 MySQL。
- 浏览量：请求只写 Redis，定时切成不可变批次再累加到 MySQL。`view_count_flush_batch.batch_id` 保证一个批次重试时只入库一次。

MySQL 是点赞、收藏、评分的事实来源。Redis 宕机最多造成缓存失效和浏览量损失，不会改变用户是否点赞、收藏或已评分的事实。

## Outbox 并发与恢复

V013 增加处理令牌和租约。发布器先原子抢占，再执行副作用，只有有效令牌可以完成或重试；过期租约可被接管。默认每实例 4 个工作线程，每轮至多连续处理 10 批。累计失败 10 次后进入 FAILED 冷却，每 15 分钟自动重试并记录错误日志。

升级时停用旧发布器，避免不识别令牌的旧代码与新代码同时运行。当前 mesh 项目使用 Flyway 增量迁移；下面的首次上线步骤适用于历史库迁移，不应替代 mesh 的 Flyway 初始化。

完整原因、测试数据、方案取舍和面试讲述见 [Outbox 并发修复与面试讲述](outbox-interview-guide.md)。

## 本地 RabbitMQ 与验证

在工作区执行 `scripts/start-mesh-rabbitmq.ps1`，复用已有 `hkuer-rabbitmq` 容器。连接信息放在 `.local/mesh/application-local.properties` 的 `spring.rabbitmq.*` 中，凭据不要提交。

默认 `mesh.messaging-enabled=true`、`mesh.local-outbox=false`，自动声明队列并启动监听。消费者最多尝试 3 次，仍失败则进入 `hkuer.interaction.cache.invalidate.dlq`，需要排查后人工重放。`PUBLISHED` 仅代表 broker 确认成功，消费成功与否要检查队列、消费者和死信；已发布记录保留 7 天，每日 03:30 清理。

开发环境使用 Redis DB 2，物理键包含 `hkuer:mesh:dev:` 前缀，例如 `hkuer:mesh:dev:hkuer:cache:like:state:<userId>:<postId>`。写操作会删除缓存，消费后下一次读取才重新生成，不能把“点击后键不存在”当作故障。

真实链路回归使用专用 `hkuer_mesh_test`、Redis DB 3 和 RabbitMQ vhost `hkuer-mesh-test`（需提前创建并授权给测试连接用户）：

```sh
mvn -Dtest=InteractionCacheServiceTest,InteractionOutboxServiceTest,LikeServiceImplTest,MeshInteractionMessagingIntegrationTest -Dmesh.messaging.integration=true test
```

测试使用临时业务记录并清理，覆盖新社区读写、旧状态接口、匿名内容、提交后失效、MQ 消费与死信。普通上下文测试关闭 MQ，避免误消费开发环境消息。临时使用直接失效模式时，同时设置 `mesh.messaging-enabled=false` 和 `mesh.local-outbox=true`。

## 历史库首次上线顺序

1. 暂停点赞、收藏和评分写入。
2. 用旧版本把 Redis 中尚未落库的 dirty set / rating queue 全部同步到 MySQL，并确认队列为空。
3. 检查并执行 [`../sql/interaction_consistency_mysql8.sql`](../sql/interaction_consistency_mysql8.sql)。重复数据检查有结果时，先人工去重，不要继续添加唯一索引。
4. 启动 RabbitMQ。应用会自动声明 exchange、业务队列和死信队列。
5. 确认应用配置中的 RabbitMQ 地址、用户名和密码与服务端一致后部署新版本。
6. 恢复写入，检查 `outbox_event` 是否从 `NEW` 变成 `PUBLISHED`，并检查死信队列是否为空。

确认迁移成功后，旧键 `like:dirty`、`favorite:dirty`、`rate:queue:list`、`rate:dirty_teachers` 及其旧的点赞/收藏/评分缓存不再被新版本读取。删除旧键前应先确认它们已经完全落库，不要直接清空整个 Redis 数据库。

## 明确的取舍

- Outbox 是至少投递一次，不是恰好一次；消息可能重复，所以消费者必须保持幂等。
- 缓存与 MySQL 是最终一致；MQ 短暂故障期间最多读到 TTL 内的旧缓存，事件恢复投递后会删除缓存。
- 浏览量不是核心事实。批次机制解决“数据库成功但 Redis 未确认”造成的重复累加，但 Redis 自身在落盘前宕机仍可能丢少量浏览量。生产环境可开启 Redis AOF（`appendfsync everysec`）缩小丢失窗口。
- `FAILED` Outbox 会低频自动重试，但持续失败仍需查看错误原因；RabbitMQ 死信队列需要单独处理。每天的对账任务会修复事实表与聚合计数之间的偏差。
