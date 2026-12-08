# 帖子异步内容审核

## 已实现的业务流程

新社区问答、求职、生活、二手、租房及旧版发帖入口共用 PostService。提交时完成参数校验、XSS 清洗，再检查标题和正文纯文本中的本地广告词。在同一 MySQL 事务中保存帖子、正文、不可变审核快照及提交回执；只有本地检查通过时才保存 Outbox 事件。新社区元数据和交易信息也加入该事务。

本地命中时帖子状态为 5，复用审核记录表保存 `LOCAL_BLOCKED` 状态和具体原因，不创建可执行的云审核任务、不投递 MQ、不调用阿里云。本地词库仅保留明确推广短语；招聘、联系、免费、分享等通用词及 ad/link/sale 等容易误匹配的英文片段已移除。词库匹配仍可能误判，作者可修改，管理员可复核。

接口返回业务码 `3001`（内容已保存，详细状态从审核接口查询），不再等待阿里云。`data` 保持原来的帖子 ID 类型：Mesh 字符串，旧接口数字。批量发布将 3001 视为已保存，避免把待审核项当失败项重发。

```mermaid
sequenceDiagram
    participant U as 用户
    participant A as 发布接口
    participant D as MySQL
    participant O as Outbox 投递器
    participant Q as RabbitMQ
    participant W as 审核消费者
    participant C as 阿里云
    U->>A: 提交或修改内容
    A->>A: 本地关键词检查
    alt 命中关键词
        A->>D: 保存内容、版本、LOCAL_BLOCKED 记录和原因
        A-->>U: 3001 + 帖子 ID，提示修改
    else 本地检查通过
    A->>D: 一个事务保存内容、版本、QUEUED 快照、Outbox
    A-->>U: 3001 + 帖子 ID
    O->>D: 抢占待投递事件
    O->>Q: 持久消息 + Publisher Confirm
    Q->>W: 投递任务标识
    W->>D: 短事务抢占任务、获得租约
    W->>C: 在事务外分段审核并限速
    W->>D: 短事务保存结果或重试计划
    W-->>Q: 提交成功后 ACK
    end
    U->>A: 查询审核状态
```

## 状态与可见性

| post.status | 含义 |
|---|---|
| 1 | 已发布，公开可见 |
| 2 | 已下架，编辑不能重新发布 |
| 3 | 保留既有广告发布/申诉状态 |
| 4 | 安全审核中，仅作者和管理员可查看 |
| 5 | 本地关键词或安全审核未通过，作者可修改重审 |

任务状态独立保存在 `content_moderation_task`：LOCAL_BLOCKED、QUEUED、PROCESSING、RETRY_WAIT、NEEDS_ATTENTION、APPROVED、REJECTED、SUPERSEDED。网络错误、限流和暂时故障不等于内容违规；自动重试用尽后仍保持帖子状态 4。已知鉴权错误或结果格式异常直接等待人工处理。

修改已发布内容会暂时取消公开展示，更新为新版本并重新审核；本次没有另外保存可供访客继续阅读的旧版本。标题与清洗后的完整纯文本构成审核快照，图片仅沿用原附件激活逻辑，**未实现图片审核**。新提交的关键词拦截不设置旧广告标记，编辑后仅按新文本决定是否进入云审核。历史广告/支付待处理标记保留兼容，支付代码和支付页面未纳入本次改造。

管理员解除 `LOCAL_BLOCKED` 仅将同版记录改为 QUEUED，事务内追加 Outbox，帖子变为 4，不直接公开；不予通过仍保留 LOCAL_BLOCKED 和人工理由。云审核排队/处理中不允许点击“审核通过”直接公开，重复放行返回 409。原有云审核异常或拒绝后的人工处理入口保留。

## 一致性、重试与权限

- `content_version` 每次修改递增。消费者必须同时匹配当前版本、帖子状态 4、任务 PROCESSING、有效 claim_token 与租约，才能保存结果并发布。重复消息不会重复抢占，旧结果不能放行新版本。
- 数据库锁顺序统一为帖子后任务。云调用期间不持有数据库事务；每段调用前续租。消费者异常退出靠租约恢复，管理员下架、人工决定或新版本会阻止晚到结果生效。
- 初始及重试投递都写 Outbox。Publisher Confirm 和 mandatory return 确认投递；消费者返回后 Spring AUTO ACK。技术失败先将重试时间写入数据库，再正常返回；解析失败、结果提交失败进入独立死信队列，数据库恢复任务兜底。
- 5 秒扫描一次，自动尝试默认最多 5 次，按 10/20/40/80 秒加抖动退避。处理租约默认 120 秒。已确认投递但超过 120 秒仍 QUEUED 的任务可重新投递；仍有未完成 Outbox 时不增加重复投递记录。
- 前端同一表单、同一内容重试复用 `requestKey`；MySQL 回执以用户、操作类型、key 唯一。内容变化但 key 相同返回 409。兼容不传 key 的旧客户端，但它们没有提交去重保证。刷新或重新打开表单后 key 会重新生成。
- 管理员重试、人工审核均校验版本和权限；人工决定需要理由并写审核日志。普通“恢复上架”和申诉通过不能绕过当前版本安全审核。进行中的申诉会阻止作者修改。
- 待审核帖子不能新增点赞、收藏。既有公共查询继续只展示状态 1；查询审核快照限定作者及管理员，技术错误和快照只返回管理员。

## 页面与接口

- `/moderation/:id`：审核进度、失败原因、内容预览、编辑重审；处理中每 4 秒刷新，页面隐藏后暂停。
- 管理员在同页查看审核文本、异常代码和尝试次数，重试机器审核或填写理由作出人工决定。
- 发布成功跳转该页；我的发布、旧版发布历史、内容管理和后台帖子列表都提供审核入口。
- `GET /post/{id}/moderation`
- `POST /console/moderation/{id}/retry`：`{ "version": 2 }`
- `POST /console/moderation/{id}/decision`：`{ "version": 2, "approve": true, "reason": "人工核对通过" }`

## 启动与配置

1. 使用 JDK 21，启动 MySQL、Redis、RabbitMQ。
2. 后端启动时 Flyway 执行 `V014__async_post_moderation.sql`，增加帖子版本字段、任务表、幂等回执表和索引。此迁移是增加结构；历史内容版本为 0，不批量重新审核。升级时一起部署前后端，停止旧后端实例后再启用新版，避免旧实例同步发布逻辑与新版混用。
3. RabbitMQ 自动声明 `hkuer.content.moderation` 和 `hkuer.content.moderation.dlq`，复用现有交换机，路由为 `moderation.post.requested`，与 `interaction.#` 缓存失效路由隔离。
4. 正常配置为 `mesh.messaging-enabled=true`、`mesh.local-outbox=false`、`mesh.cloud-mode=aliyun`。本地无 MQ 调试可设 messaging=false、local-outbox=true；它依然后台执行，但会占用现有 Outbox 工作线程，仅作为开发模式。不要同时关闭 MQ 和本地 Outbox。
5. `mesh.moderation.concurrency=2`、`requests-per-second=2`、`lease-seconds=120`、`max-attempts=5`。QPS 是每个应用实例的总调用速率，包含长文本分段；多实例部署须按供应商总配额分配。一个文本段最多 600 个 Unicode 码点，相邻段重叠 60 个码点；分段减少边界遗漏，但不保证跨长距离语义检测。
6. `mesh.cloud-mode=local` 是明确放行的测试替身，不能用于真实内容安全审核。真实云模式凭据须由本地私有配置提供，SDK 原始异常和请求正文不写入错误日志。

可在工作区运行 `scripts/start-mesh-backend.ps1` 和 `scripts/start-mesh-frontend.ps1`。本次只构建代码并运行隔离测试，没有启动或迁移业务数据库上的常驻后端。

## 验证与限制

2026-11-11 本地优先流程复用现有表结构，无新增迁移；需同步更新前后端并重启后端。已有旧版排队任务按原流程完成，不批量修改历史记录。

后端回归：`mvn -o clean test -Dmoderation.integration=true`。普通测试包含完整 Spring 上下文；专门的集成测试在 `hkuer_mesh_test` 创建随机前缀表，验证提交原子性、回执去重、并发抢占、旧版本、租约恢复、人工覆盖、广告状态保持及 broker 故障期间的 Outbox 去重，结束后清理这些表。

真实 MQ 验证：`mvn -o test -Dtest=PostModerationIntegrationTest -Dmoderation.integration=true -Dmoderation.rabbit.integration=true`。仅创建随机前缀测试交换机、队列，验证确认投递、重复消费和无效消息进入死信，不使用应用业务队列。

前端：`npm run build:mesh`（含类型检查）。审核页使用独立模拟 API 验证待审、拒绝、人工处理和状态更新，另检查了手机宽度布局；没有把模拟结果当作云审核成功证据。

2026-11-10 实测阿里云接口返回 `InvalidAccessKeyId.NotFound`，当前配置无法完成真实云审核。需要更新私有配置中的有效凭据后重启，再由管理员重试 NEEDS_ATTENTION 任务。此错误会使内容保持未公开，不自动放行。尚未完成高负载压测；任务快照及提交回执目前保留，生产运营需结合审计和隐私要求制定保留周期，不能直接删除当前版本的 APPROVED 任务（恢复上架检查依赖它）。


## 本地审核过程日志

重新构建并启动后端后，专用 logger `moderation.process` 追加写入 `${mesh.moderation.log-dir}/moderation-process.log`。本地默认目录为 `.local/mesh/logs`；项目测试运行目录为 `.local/mesh-test/logs`。配置可通过 `mesh.moderation.log-dir` 覆盖。历史请求不会补写，日志也不能代替数据库中的任务状态。

UTF-8 编码；按天或单文件 20MB 滚动压缩，归档保留最多 14 天、归档总量上限 200MB（以先触及的限制为准，清理随滚动/启动执行）。当前活动文件不计入归档上限，磁盘仍需有可用空间。原控制台日志继续保留。

每行记录 stage、postId、version、taskId、eventId 和必要元数据。包括：

- `LOCAL_BLOCKED` / `QUEUED`：本地检查和内容事务已提交。
- `OUTBOX_SAVED`、`DELIVERY_START`、`BROKER_CONFIRMED`、`OUTBOX_PUBLISHED`：事件保存、投递、Broker 确认和投递状态更新；后两者不代表业务审核通过。LOCAL 模式不会输出 Broker 确认。
- `RECEIVED`、`CLAIMED`、`SKIPPED`：收到、领取或跳过重复/过期任务。
- `CLOUD_REQUEST` / `CLOUD_RESULT`：分段编号、文本长度、PASS/REJECT/RETRY/ERROR 结果、耗时、请求编号；测试替身也使用这些阶段名称，不代表真实调用阿里云。
- `APPROVED`、`REJECTED`、`RETRY_WAIT`、`NEEDS_ATTENTION`：已提交的业务结果；重试包含次数、延迟。
- `DELIVERY_RETRY`、`DELIVERY_ERROR`、`CONSUMER_ERROR`、`LEASE_LOST`、`RESULT_IGNORED`：投递/消费异常和旧结果忽略。异常记录类型，不写原始异常消息。
- `REQUEUED`、`MANUAL_RETRY`、`LOCAL_RELEASED`、`MANUAL_DECISION`：恢复和人工处理。
- `HANDLER_DONE`：处理器正常返回，之后由 Spring 监听容器确认；不是收到 Broker ACK 的证明，也不意味着审核通过。

同一任务可能有多个投递事件。先按 postId 定位，再按 version/taskId 区分版本，eventId 区分投递；多线程日志可能交错。事务结果在 afterCommit 写入，回滚不会产生成功提交日志。正文、命中原文、人工填写理由、完整云响应及凭据不写入本文件，具体拒绝理由查看审核页面或任务记录。

实时查看：

```powershell
Get-Content .local\mesh\logs\moderation-process.log -Encoding UTF8 -Tail 100 -Wait
```

查某篇帖子（替换示例 ID）：

```powershell
Select-String -Path .local\mesh\logs\moderation-process.log -SimpleMatch 'postId=123456 '
```

2026-11-11 验证了 UTF-8 文件实际落盘、回滚不记录成功、标识符控制字符清理，以及审核/Outbox 回归；测试日志不代表真实云审核结果。
