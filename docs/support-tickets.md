# 客服工单

从「客服工单」查看和筛选处理状态，或在租户玩家详情、充值订单旁建立关联工单。填写标题和问题描述，可选择订单号与命令任务 ID。玩家 ID 使用租户玩家目录的标识，订单必须属于该玩家账号。

处理记录按时间追加保存。可以将工单设为「处理中」「已解决」，或填写原因后重新打开。工单关联用于追踪；关联命令仍在命令中心按现有审批和执行流程处理。列表和详情均可刷新，版本冲突时会保留输入并重新读取当前版本。

## 权限和关联

| 操作 | 当前权限 |
| --- | --- |
| 查看工单与处理记录 | 租户级 `support:read` |
| 建立、追加记录、变更状态 | 租户级 `support:read` 与 `support:write` |
| 建立玩家关联 | 另需租户级 `players:read` |
| 建立订单关联 | 另需租户级 `payments:read` 及订单号字段的检索许可 |
| 建立命令关联 | 另需该任务实际范围的 `command:read` |
| 发起工单人工流程 | 租户级 `support:read/write` 与 `workflow:read/execute` |
| 查看关联流程的 ID、版本与当前结果 | 另需当前租户级 `workflow:read` |
| 查看、下载独立文件证据 | 当前租户级 `support:read` |
| 上传独立文件证据 | 当前租户级 `support:read` 与 `support:write` |

新权限默认授予既有 ADMIN 角色，其他角色可在现有权限管理中配置。工单读取与源记录读取分别判定：源权限被撤回或记录不可用时，关联区显示「关联记录当前不可查看」。可见玩家和订单字段继续使用原有字段策略。工单标题、描述及处理记录由有权客服填写，系统不复制命令参数、载荷或附件到工单中。

显式配置过的租户主题菜单保持原选择；新默认菜单包含工单及导出审批入口。修改菜单仍使用现有主题发布流程。

## 人工流程

在工单详情点击「发起人工流程」，选择已发布的明确版本并填写原因。可选流程使用 GRAPH 条件、顺序和人工节点，整份定义不能包含命令节点，当前工单所选路径必须经过人工审批。实例冻结工单 ID、当前处理状态、是否有订单/命令关联四项输入；工单标题、描述、账号、订单原文与命令内容不自动复制。

工单属于租户玩家目录，流程目标固定为租户范围。游戏/环境选择不会赋予租户审批资格。审批人、会签人数、升级及硬到期由所选版本决定，自审和现有 MFA 继续生效；实际裁决在工作流管理完成。「在租户范围查看流程」会清空原游戏/环境选择后进入工作流。审批人员不会因此自动获得工单全文权限。

同一工单只能有一个未结束人工流程；成功、拒绝或到期后，可以明确填写新原因再次申请，所有历史保留。流程结果不自动解决或重新打开工单，客服仍通过原处理记录操作。工单已解决时，需先按原流程留下原因重新打开。请求需要当前工单版本，发生冲突刷新后保留输入；响应不明时，对相同内容沿用原请求键重放。

人工流程历史分页读取。失去流程读取权限后，仍可读取自己有权查看的客服申请原因/时间，流程元数据显示「关联流程当前不可查看」。只有工作流权限而没有客服读取权的人不能读取工单。

## 长期文件证据

在工单详情明确选择原文件并填写证据说明，保存后随工单长期保留。支持图片、日志及其他原文件，列表显示文件名、原始字节数、SHA-256、说明、上传者与时间。下载需要当前客服读取权；文件以附件返回，经长度和摘要校验后保存，不在页面执行或内联文件内容。只有工作流审批权不提供工单证据读取权，游戏级授权也不代替租户级客服权限。

上传会递增工单版本，不改变处理状态；已解决工单也可明确补充文件。响应不明时保留所选文件、说明与原请求键重试；版本冲突后保留草稿、刷新，再以新键和当前版本提交。配置下调后原已受理请求仍可重放，新上传按当前上限检查。没有替换、删除、公共链接或自动到期入口。页面附件及命令待审附件不自动转入此处，其原政策保持。

默认单文件2MiB、每工单32份/16MiB、每租户128MiB。部署可通过 `SUPPORT_EVIDENCE_MAX_BYTES`、`SUPPORT_EVIDENCE_MAX_FILES_PER_TICKET`、`SUPPORT_EVIDENCE_MAX_TICKET_BYTES`、`SUPPORT_EVIDENCE_MAX_TENANT_BYTES` 调整；单文件硬上界8MiB、每工单最多1000份，文件≤工单≤租户容量且租户≤1TiB。配置变更留在部署记录，旧文件不因此删除。Helm沿用现有Secret注入配置，前置代理需允许既有10MB multipart请求边界；真实集群代理另验。

## API

工单、玩家、命令任务 ID 和版本均使用十进制字符串。正 ID 最大为有符号 BIGINT 上界，不能由前端转换成浮点数。创建与变更携带 `Idempotency-Key`，允许 16–100 位 ASCII 字母、数字及 `_.:-`，首位须为字母或数字，区分大小写。

| 接口 | 参数 |
| --- | --- |
| `GET /api/support-tickets` | `status` 可选；`after=0` 起始，按返回的 `nextAfter` 继续；`size` 默认 20、上限 100 |
| `POST /api/support-tickets` | `playerId`、`title`、`description`；可选 `orderTransactionId`、`commandTaskId` |
| `GET /api/support-tickets/{id}` | 工单详情与当前可见关联 |
| `GET /api/support-tickets/{id}/entries` | `after`、`size`，较新记录优先 |
| `POST /api/support-tickets/{id}/entries` | `expectedVersion`、`body` |
| `POST /api/support-tickets/{id}/status` | `expectedVersion`、`body`、`status`，状态为 `OPEN / IN_PROGRESS / RESOLVED` |
| `GET /api/support-tickets/{id}/workflows` | 人工流程关联历史；`after`、`size` 与处理记录一致 |
| `GET /api/support-tickets/{id}/workflow-options` | 当前工单可选的已发布人工流程版本；要求发起所需权限 |
| `POST /api/support-tickets/{id}/workflows` | 字符串 `expectedVersion`、`definitionKey`、字符串 `definitionVersion`、`reason`；携带请求键 |
| `GET /api/support-tickets/{id}/evidence` | `after`、`size`；元数据分页和当前容量配置，不读取原字节 |
| `POST /api/support-tickets/{id}/evidence` | multipart恰好一个 `file`、一个字符串 `expectedVersion`、一个 `caption`（1–500字），携带请求键；成功/同内容重放201 |
| `GET /api/support-tickets/{id}/evidence/{evidenceId}/content` | 当前授权后返回原字节，attachment/octet-stream、no-store、nosniff |

标题最多 120 字，描述最多 4000 字，处理记录或变更原因最多 2000 字；业务订单号保留原值，最多 255 字。请求体限 32 KiB，未知字段、重复 JSON 键、非字符串 ID 和非法整数均拒绝。响应设置 `Cache-Control: no-store`。

创建请求的幂等域为租户、创建者本地 user ID 和请求键；处理记录为租户、工单、操作者 user ID 和请求键。相同内容重放返回既有结果，异内容返回 409。网络应答不明时，对同一内容保留原键；明确版本冲突后先读取当前工单，再提交新的处理意图。

## 迁移和审计

V93 新增 `support_tickets`、`support_ticket_entries` 及两个权限，保留旧表数据。处理记录、状态和对应审计在同一事务中提交或回滚。审计动作是 `SUPPORT_TICKET_CREATED`、`SUPPORT_TICKET_NOTED`、`SUPPORT_TICKET_STATUS_CHANGED`，内容仅含工单 ID、版本及状态等元数据。

V95 新增 `support_ticket_workflows`，保留原工单、处理记录与流程。人工流程申请的幂等域为租户、工单、发起者本地 ID 和请求键；同内容重放、异内容冲突。关联、工作流、工单版本与 `SUPPORT_TICKET_WORKFLOW_STARTED` 审计同事务；工单处理状态保持。申请原因最多 2000 字，版本为正整数且不超过 Java int 上界，沿用严格 JSON/32KiB 边界与 no-store。

V96新增 `support_ticket_evidence` 和独立 `support_evidence_budgets`，原文件存平台数据库，随平台备份恢复，旧表不回填。文件、容量、工单版本与上传审计同事务；同键域为租户/工单/上传者ID/请求键。下载在核对长度/摘要和提交审计后返回。审计仅含证据ID、字节数、版本等元数据，不记录文件名、说明或内容。multipart拒绝未知/重复字段和重复文件，不采用前述JSON的32KiB请求体规则。

本地记录、人工流程及独立文件证据已交付待审。审批人与超时升级由[通用工作流](workflows.md#审批人和超时升级)提供；真实通知仍按已批准权限与契约验收。命令文本附件的待审下载/保留政策保持原边界，不自动转为长期客服附件；真实游戏操作依赖原有游戏适配器及授权。
