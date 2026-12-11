# 运营请求页面与 HTTP 契约

本文档以当前实现为准，前端和后端的 Base URL 均为 `/api`（开发环境由 Vite 代理到 `127.0.0.1:18080`）。所有受保护接口使用 `Authorization: Bearer <JWT>`；客户端会自动附加 `X-Trace-Id`。

## 操作流程

邮件、公告、兑换码、分区和数据修改页面都遵循：

1. 填写结构化表单。
2. `POST /api/operations/{kind}/preview` 进行无副作用校验。
3. 页面展示校验错误、警告和预计影响数量。
4. 操作者勾选二次确认。
5. 使用新的 `Idempotency-Key` 调用正式接口。
6. 后端保存业务实体、调用服务端配置的远程网关并写入审计；页面展示操作 ID、状态和幂等键。

预览执行只读校验。邮件目录奖励会读取已绑定的物品目录以校验版本。

## 邮件奖励附件

在「游戏与环境」为目标环境选择已发布的发奖物品 GET 目录。该目录可以独立配置。邮件操作人具备租户级运营提交权限及该环境的目录执行权限后，可搜索物品并选择数量。游戏和环境用于选择物品目录，邮件收件人由表单中的目标范围指定。

目录奖励的预览和确认均按精确字符串 ID 核对物品及版本。确认后投递到现有邮件适配器的 `reward` 字段，包含 `itemId` 和 `quantity`。同一份确认的提交应答丢失时，界面沿用原幂等键。现有奖励 JSON 入口仍可填写适配器约定的自定义结构。

## 搭建页面的保存查询导出

表格直接绑定保存查询后，可在表格交互中启用「申请保存查询导出」。发布后，具有导出权限的用户从该表格申请 CSV 或 JSON。导出使用已保存查询的字段、过滤条件和版本，沿用数据平台的审批、额度及下载鉴权。页面筛选只调整当前展示。依赖页面参数或结果路径的表格需要先解除该导出设置，再保存配置。

操作按钮可通过「跳转页面」选择已发布的自定义页面。草稿预览展示禁用按钮。发布后用户进入目标时继续使用当前游戏、环境和目标页的读取权限。

## 区服批量导入

在「服务器状态管理」选择目标环境，打开「批量导入区服」，粘贴表格或选取 UTF-8 TSV 文件。表头的五列依次为 `name`、`region`、`capacity`、`tags`、`sortOrder`，各列用制表符分隔。名称和区域必填，容量及排序留空时为 0，多个标签用逗号分隔。每批最多 50 个区服。

平台核验实际环境的配置权限，预览逐行显示错误和可创建内容。确认时需要相同清单及当前环境版本，发生冲突则整批回滚。导入只创建关服期望状态的新区服，远端观测等待后续探测。API 分别为 `POST /api/servers/imports/preview` 和 `POST /api/servers/imports`，后者接收原清单及预览指纹。

## 区服维护窗口

在指定区服打开「维护窗口」，登记一次维护的开始、结束和时区。预览会校验当地时间并显示对应 UTC。遇到夏令时重复时刻，须分别选择起止偏移。确认时校验当前区服版本。移除窗口时可使用「清除维护窗口」，更新和清除均写入审计。

区服列表以登记时的时区和偏移展示该时段。开关服及登录变更继续走各自的申请和审批流程。接口为 `POST /api/servers/{id}/maintenance-window/preview`、`PUT /api/servers/{id}/maintenance-window` 和 `DELETE /api/servers/{id}/maintenance-window?version=<区服版本>`。

## 游戏角色操作记录

在「角色查询」输入角色 ID 后，可按操作类型和任务状态筛选。两项筛选可以组合使用，切换条件时从第一页重新读取。选择「等待人工复核」可以找到仍待核对的任务，并直达该任务详情。

`GET /api/game-players/operations` 接收 `characterId`、可选的 `kind`、`status` 和 `beforeId`。类型和状态使用接口返回的值，向后翻页时将响应的 `nextBeforeId` 传为 `beforeId`。平台在当前游戏和环境内先筛选再分页，任务号和分页位置均使用十进制字符串。

## 按游戏回执查找命令

将回执中的完整 `operationId` 粘贴到命令中心的「操作 ID」输入框，点击「查找操作」。可以同时按状态筛选，点任务编号打开原任务。清除操作 ID 后即可恢复当前状态下的完整列表。

`GET /api/commands` 接受可选的 `operationId` 和 `status`。操作 ID 按原值精确匹配，并沿用当前范围与命令读取权限。查询只读取平台任务。

## 游戏角色封禁与解禁

在命令定义接口配置 `executorKind=PLAYER_STATUS` 和显式的 `executorRef=connection:<连接名>#/<路径>`。平台为此命令固定参数、目标类型、`players:write` 权限和独立审批。在「游戏与环境」为目标环境选择角色查询 GET 绑定和已发布的角色状态命令。查询回执需要包含 `characterRevision` 字符串。每次修改账号状态时，游戏服务更新该版本。

操作者在角色查询中输入角色 ID，填写理由并预览封禁或解禁。此预览读取游戏当前角色状态。确认提交时附带预览返回的 `X-Command-Destination` 值和幂等键。命令中心供独立审批人核对游戏、环境、角色、变更前后的状态和理由。审批后，worker 再校验角色状态、版本和权限，随后向配置的游戏连接发送一次请求。

游戏适配器收到写请求后，按 `operationId` 去重，并在同一事务内比较 `payload.characterId`、`expectedState` 和 `characterRevision` 后更新 `status`。成功回执包含原样的 `operationId`、`gameId`、`environmentId`、`characterId`，以及 `outcome=APPLIED`、`succeeded=1`、`failed=0`、`accountState`、`previousRevision` 和更新后的 `characterRevision`。明确拒绝时返回同一身份字段、`outcome=REJECTED`、`succeeded=0` 和 `failed=1`。

响应丢失或回执不匹配时，任务进入人工复核。角色查询可核对远端当前状态。要让审批人在命令中心核定某次申请，请在「游戏与环境」配置游戏回执 GET 绑定。平台在提交申请时记录绑定版本。回执接口接收 `gameId`、`environmentId` 和 `operationId`，从游戏操作记录返回与写接口相同的最终回执。

独立审批人点击「核对游戏回执」。匹配的最终回执更新任务与审计。回执缺失、身份或结果不匹配、绑定变更时，任务继续等待核对。核对只读取游戏记录。以上契约已用于隔离的模拟游戏服务。

### 游戏角色禁言与解除禁言

在命令定义中配置 `executorKind=PLAYER_CHAT` 与明确的游戏连接和路径，再为环境选择聊天状态审批命令和可选的聊天回执绑定。游戏角色查询返回 `chatState` 为 `UNMUTED` 或 `MUTED`，并提供覆盖聊天变更的 `characterRevision`。

平台预览当前聊天状态和目标状态，固定命令版本、角色读回版本与投递位置，然后提交独立审批。游戏写请求按同一 `operationId` 去重并比较版本及 `expectedState`。成功回执以 `chatState` 表示实际聊天状态，使用与角色账号操作相同的请求标识、版本和计数字段。需要对账时，审批人按同一操作 ID 查询聊天回执。

### 游戏角色踢下线

在命令定义中配置 `executorKind=PLAYER_KICK`，再为目标环境选择踢下线审批命令和可选回执绑定。角色查询回执应在 `onlineState` 为 `ONLINE` 时返回标识当前连接的 `sessionRevision`。重连产生新的版本。

申请只能从 `ONLINE` 变更为 `OFFLINE`，并固定读到的 `sessionRevision`。审批后再次查询，游戏执行时按同一 `operationId` 去重并比较连接版本。确认回执以 `onlineState: OFFLINE` 和已结束会话的 `previousRevision` 表示执行事实，并提供变更后的 `sessionRevision`。游戏重新登录后，旧申请会因连接版本变化而终止。审批人可按操作 ID 核对丢失的执行应答。

### 游戏角色资产

发布用途为「游戏角色资产」的 GET API，在环境的角色查询配置中另选该绑定。请求按当前租户、游戏、环境发送 `tenantId`、`gameId`、`environmentId` 和字符串 `characterId`。在角色详情点击「读取资产」发起请求。查询要求实际环境的 `players:read`、`datasource:execute` 和角色 ID 搜索权限。

网关返回相同的作用域和角色 ID，并提供布尔 `found`。已找到时返回最多 64 项 `balances`、最多 200 项 `items` 及布尔 `itemsTruncated`。余额含 `currency` 和十进制字符串 `amount`，物品含字符串 `itemId`、`name` 和非负整数字符串 `quantity`。列表中币种和物品 ID 各自唯一。网关截断物品列表时将 `itemsTruncated` 设为 true。

平台通过 `game_player_asset_balances` 和 `game_player_asset_items` 的字段策略控制显示。作用域不匹配、非字符串金额、连接或绑定在读取期间变更时，接口拒绝交付该回执。资产读取只使用环境绑定和已发布的专用 API。

读取资产后，可在「余额调整预览」里选币种、调整方向和金额。预览重新读取游戏余额，以十进制计算调前和预估金额，并显示这次读取的时间。预估余额低于零或超出资产接口金额范围时会明确提示。币种或金额受隐藏或脱敏策略限制时，预览不可用。

`POST /api/game-players/assets/balance-preview` 接受字符串 `characterId`、`currency`、`direction` 和 `amount`。方向为 `ADD` 或 `SUBTRACT`，金额为正十进制字符串，整数最多 38 位，小数最多 12 位。返回 `before`、`after`、`withinAssetRange` 和资产读取回执。此接口只读游戏资产。

### 单角色物品发放

租户命令管理员发布 `executorKind=PLAYER_ITEM_GRANT` 的命令，指定已配置的游戏连接和写入路径。在目标环境同时配置角色查询、已发布的物品目录、发放审批命令和单次发放上限。角色查询返回标识角色版本的 `characterRevision`。发奖目录返回带 `itemRevision` 的条目，按完整物品 ID 搜索时可查询该条目。

操作人从实际游戏目录选择物品，填写数量和原因。平台按固定范围、角色及物品版本预览，单次额度由服务端核验。申请由另一名具备实际游戏环境审批权限的人员裁决。worker 发放前复核角色、目录、连接及权限；配置、角色或物品版本变化时需重新申请。

游戏网关按 `operationId` 去重，在写入事务内核对角色、物品版本和数量。回执原样返回 `operationId`、`tenantId`、`gameId`、`environmentId`、`characterId`、`characterRevision`、`itemId`、`itemRevision` 和 `quantity`。已发放返回 `outcome=APPLIED`、`succeeded=1`、`failed=0`，明确拒绝返回 `outcome=REJECTED`、`succeeded=0`、`failed=1`。应答丢失或回执不匹配时任务进入人工复核，资产查询可查看当前库存。

如游戏保存发奖账本，可为环境绑定用途为「游戏发奖回执」的已发布 GET API。平台在申请时固定回执绑定版本。账本以 `tenantId`、`gameId`、`environmentId` 和原 `operationId` 查找最终记录，返回与发放接口相同的回执字段。审批人在命令中心点击「核对发奖回执」。匹配的最终记录更新该任务；回执缺失、目标或数量不符、绑定变更时保留人工复核。核对只读取原操作。为旧任务新增回执绑定不会改变其申请时的能力。

### 批次物品发放

在角色详情的发放面板输入其他角色 ID，每行一个，同一游戏环境一次最多 10 个不同角色。预览逐个核对角色，确认后同一事务创建批次及各目标的独立审批任务。命令中心可展开该批次，具备环境范围的独立审批人可一并裁决当前待审的目标。平台按角色显示结果和每次任务的操作 ID。

批次明细可点击操作 ID 找到原命令。具备目标环境审批权限的独立审批人，可对有原回执绑定的待复核目标直接点击「核对发奖回执」。平台按该目标的操作 ID 读取游戏账本，核对成功后刷新该目标及批次汇总。缺失或无法匹配的游戏回执仍保留待复核状态。

确认失败且没有任何发放成功的目标可单独重发。平台重新读取角色和目录，按原角色、物品及数量生成新预览，要求补充原因并重新审批。原尝试和新尝试并列保留，批次汇总使用各角色的最新尝试。待人工复核的目标继续通过原操作 ID 核对游戏账本。

## Kind 与字段

| 页面 | kind | 必填字段 | 说明 |
| --- | --- | --- | --- |
| 邮件管理 | `mails` | `title`, `content` | `targetScope` 默认为 `ALL`。预览与确认请求在 `REGION` 下填写 `region`，在 `PLAYER` 下填写非空且无重复的 `playerIds`。建议以字符串传递玩家 ID，保留长整数和前导零。 |
| 公告管理 | `announcements` | `title`, `content` | `region` 默认为 `ALL` |
| 兑换码管理 | `redeem-codes` | `batchName`, `reward` | `quantity` 默认为 1，最大 10000 |
| 分区管理 | `regions` | `name`, `region` | `status` 为 `ONLINE`、`MAINTENANCE` 或 `OFFLINE` |
| 数据修改 | `data-mutations` | `mutationType`, `targetPlayerIds`, `payload`, `reason` | mutation 类型仅允许 `GRANT_ITEM`、`GRANT_CURRENCY`、`SET_PLAYER_STATUS` |

## 预览接口

```http
POST /api/operations/mails/preview
Content-Type: application/json
Authorization: Bearer <JWT>
X-Trace-Id: 01J...
```

```json
{
  "title": "版本更新福利",
  "targetScope": "PLAYER",
  "playerIds": ["10002841"],
  "content": "感谢参与测试",
  "reward": {"itemId": "gift-box", "quantity": 1}
}
```

成功响应统一包装为 `success/data/message`：

```json
{
  "success": true,
  "data": {
    "kind": "mails",
    "dryRun": true,
    "valid": true,
    "targetCount": 1,
    "errors": [],
    "warnings": [],
    "normalizedBody": {"targetScope": "PLAYER"}
  },
  "message": "OK"
}
```

`valid=false` 时页面不得提交；参数错误返回 HTTP 400，`data.code` 为 `VALIDATION_ERROR`。

## 正式提交接口

除 `data-mutations` 外，提交地址为 `/api/operations/{kind}`；数据修改地址为 `/api/operations/data-mutations`。正式请求必须携带 `Idempotency-Key`，请求体必须包含 `confirm: true`。

```http
POST /api/operations/mails
Authorization: Bearer <JWT>
Idempotency-Key: mails-01J...
Content-Type: application/json
```

```json
{
  "title": "版本更新福利",
  "targetScope": "ALL",
  "content": "感谢参与测试",
  "confirm": true
}
```

返回：

```json
{
  "success": true,
  "data": {
    "operationId": "mail-42",
    "status": "QUEUED",
    "idempotencyKey": "mails-01J...",
    "targetCount": 1,
    "message": "邮件操作已受理"
  },
  "message": "OK"
}
```

远程网关失败时，本地实体会被标记为 `FAILED` 并写审计，接口仍返回可追踪的操作结果；前端应展示状态而不是重复点击提交。

## 兑换码兑付

新兑付服务接受配置的游戏适配器已经认证的玩家身份。批次须绑定具体游戏环境与奖励包版本并经独立审批。预占事务同时锁定批次和兑换码，检查有效期、渠道、区服、平台和玩家限额，再保存兑付记录。作废和到期会阻止新的预占，已预占的申请按原奖励版本继续结算。

`RESERVED` 是待投递的发奖请求。启用 `app.redeem.worker.enabled` 且部署提供 `RedeemRewardGateway` 后，worker 持久化操作 ID 和游戏绑定版本，再向游戏发奖。游戏需要按操作 ID 幂等，并保存可按原操作 ID 查询的权威回执。回执须匹配租户、游戏、环境、兑付记录、操作、玩家及奖励版本。

- `APPLIED` 消耗预占并登记已使用次数。`REJECTED` 仅在匹配且明确拒绝的游戏回执下释放预占。
- `UNKNOWN` 保留预占。超时、回执缺失、回执不符和绑定变更都会保留待核验状态。worker 使用同一版本的绑定查询游戏账，查无结果时继续等待。
- 进程中断导致 `DISPATCHING` 超过一分钟时进入回执查询。重复查询只能结算一次，游戏账与平台账分别持久化。

游戏身份和奖励适配器的正式协议由游戏方提供。当前验收使用测试适配器，生产投递默认关闭。备份恢复后需检查待发奖和待核验记录，再启用 worker。

## 工作流定义和审批

`POST /api/workflows/definitions?key=…&version=…` 发布指定版本。修改定义时递增版本号。`POST /api/workflows/instances` 按指定版本受理，平台固定提交人、当前游戏范围、业务引用和输入。相同 `Idempotency-Key` 可重放原提交。修改其中一项时提交新的申请。

新流程可以设置 `runtime` 为 `GRAPH`，定义 2 到 64 个节点。支持一个 `START`、条件 `CONDITION`、人工审批 `APPROVAL`、受控命令 `COMMAND` 和一个或多个 `END`。普通节点的 `next` 指向后继节点。条件的 `next` 指定 `true`、`false` 两条后继边，`condition` 用 `field`、`operator` 和 `value` 读取提交时固定的顶层输入。`EQ` 与 `NE` 比较标量并区分字符串、数字和布尔值，`EXISTS` 只检查字段是否存在且省略 `value`。流程拒绝环、未连接的节点和无效引用。

实例只创建实际走到的路径上的任务。审批使用同一实例的真实提交人校验四眼原则，每个审批人每个节点只计一次。多审批节点提交时带上当前 `nodeKey`。可通过 `deadlineSeconds` 设置实例时限，或在审批节点设置 `maxExecutionSeconds`。详情与 `GET /api/workflows/{id}/timeline` 可查看各节点及已记录的批准和驳回。

`COMMAND` 需要已发布的 `commandKey`、准确的 `commandVersion`，以及从命令字段到提交输入字段的 `inputs` 映射。受理时预览并固定远端绑定版本，推进到节点后以原提交人重新校验权限，并通过命令中心创建独立审批任务。命令成功后流程继续。缺失或不确定的回执保留在命令中心复核，工作流保持等待。工作流超期后禁止批准或发送关联命令。

## 管理员多因素认证

在安全治理创建 TOTP 密钥引用，通过部署的 Secret 注入该引用对应的 Base32 种子，并在认证器中配置相同种子。输入当前动态验证码确认注册。种子由部署方保管，数据库记录引用及最后成功使用的时间步。

启用或停用因素会使此前的登录和刷新会话失效。已启用因素的账号在输入正确密码后需要一个新的动态验证码，同一时间步的验证码只接受一次。启用 `MFA_REQUIRED_FOR_ADMINS=true` 前先完成管理员因素注册。启用策略后，缺少有效因素的管理员登录会被拒绝。

已注册管理员可以用新的动态验证码生成八个恢复码，或撤销未使用的恢复码。生成会替换上一批，恢复码在发放时展示一次。登录时可用一个未使用的恢复码代替动态验证码。停用因素时同时撤销余下的恢复码。

命令、工作流、兑换码批次和字段解密审批会检查已启用 MFA 的会话证明。超过 `MFA_STEP_UP_MAX_AGE_SECONDS` 后，在安全治理输入新的动态验证码或恢复码并选择“重新验证”。默认时限为 300 秒，重新验证后重试原审批。会话刷新沿用原验证时间。

## 企业单点登录

部署通过 `OIDC_ENABLED` 开启单一可信签发方，并配置 `OIDC_ISSUER`、`OIDC_CLIENT_ID`、`OIDC_CLIENT_SECRET` 和 `OIDC_REDIRECT_URI`。回调地址的路径为 `/api/auth/oidc/callback/gmweb`。签发方、回调及发现端点使用 HTTPS。隔离测试可用 `OIDC_ALLOW_LOOPBACK=true` 配合回环地址。多副本部署需让同一次授权和 MFA 挑战落在持有握手会话的副本。采用 Spring Security 的授权码流程，通过 state、nonce 和 S256 PKCE 绑定回调。[Spring Security OAuth2 登录配置](https://docs.spring.io/spring-security/reference/servlet/oauth2/login/advanced.html)

具备租户级 `sso:manage` 的管理员在安全治理绑定本地用户 ID 和身份提供方的 `sub`。登录后的角色、租户和权限来自所绑定的本地账号。已启用本地 MFA 的账号在回调后还需完成验证。撤销绑定立即废止该绑定版本签发的访问令牌和刷新会话。默认关闭 OIDC。

## 邮件与公告正文

邮件和公告支持纯文本与结构化正文。结构化正文可包含标题、段落和列表项。预览展示将发送的纯文本，定时邮件在排程前保存同一文本。每份正文最多 20 节，渲染后最多 4,000 个字符。

`contentBlocks` 使用 `HEADING`、`PARAGRAPH` 或 `BULLET` 类型及 `text` 字段。适配器继续通过 `content` 接收正文。

定时邮件可填写当地时间和 IANA 时区，如 `Asia/Shanghai`。预览展示最终 UTC 时刻。夏令时跳过的时刻需改选，重复时刻需明确选择 UTC 偏移。保存排程时固定 UTC 时刻，列表按所选时区和偏移显示。API 也接受原有 UTC `scheduledAt` 字段。

邮件投递沿用原幂等键并只向选定的游戏入口发送一次。明确拒绝会显示失败。超时、连接中断、空回执或不明确的响应显示「待核对」，邮件列表提供原投递请求标识用于查游戏账本。定时邮件只对发送前的准备错误安排重试。V102 开始记录调度领取时间，超过一分钟的未结算领取转入待核对。

## 文本附件存取

具备当前范围 `command:submit` 的用户可用 `POST /api/page-attachments` 的 multipart `file` 字段上传非空 UTF-8 `.txt` 文件。响应提供附件 ID、文件名、字节数、SHA-256 和到期时间。上传者在原租户、游戏、环境和区服范围内通过 `GET /api/page-attachments/{id}/content` 下载，或通过 `DELETE /api/page-attachments/{id}` 删除。

默认每份上限 1 MiB，同一用户最多保留 20 份有效附件，保留 24 小时。部署可用 `PAGE_ATTACHMENT_MAX_BYTES`、`PAGE_ATTACHMENT_MAX_ACTIVE_PER_USER` 和 `PAGE_ATTACHMENT_RETENTION_SECONDS` 调整。待审命令引用的附件计入容量上限，保留到最后一个引用该文件的待审任务完成裁决或撤回。其余附件到期后由后台调度分批回收。文件和任务引用随平台 MySQL 备份恢复。

在命令输入 schema 的顶层字符串字段声明 `"x-gmweb-attachment": true` 可在页面搭建器生成文本附件字段。字段须现场上传。同一账号可在精确相同的租户、游戏、环境和区服范围内引用尚未到期的文件。预览只校验引用，提交后根据原命令策略进入队列或等待审批，执行参数保留文件 ID。

命令中心展示附件文件名和大小。待审期间，上传者和当前拥有精确任务范围 `command:approve` 权限的人可通过 `GET /api/commands/{id}/attachments/{field}/content` 下载原文。任务下载会记录审计，任务完成裁决或撤回后关闭原文入口。上传者仍可在原范围内访问有效期内的个人附件。

## 物品目录选择

将已登记的 GET 接口用途设为「游戏物品目录」，配置请求参数 `gameId`、`environmentId` 和 `q`，发布接口并关联模块。操作表单选择「物品选择」并填写该模块标识。查询采用当前游戏和环境，接收端返回同一范围和物品列表。

```json
{
  "gameId": "12",
  "environmentId": "34",
  "items": [
    { "itemId": "0009007199254740993", "name": "示例物品" }
  ]
}
```

目录选择接口核对环境和当前 `module:execute` 权限，返回最多 50 项 ID 与名称。物品 ID 按字符串传入命令。该类型的目录由专用读取入口按当前范围调用。

可重复明细也可配置物品选择子字段。每行输入搜索词后读取目录，各行独立保存物品 ID 和数量，按对象数组传入命令。

## 区服拟改绑测试

区服改绑预览显示当前绑定、拟绑定与观测影响。具备该区服范围 `config:write` 和 `datasource:execute` 权限的用户可选择「测试拟绑定连通性」，对发生变更的新目标逐项执行受控 JDBC 连接检查、HTTP 读取或区服 GET 探测。

测试固定区服版本，区服 GET 要求回执标识与当前区服一致。发现区服或连接版本变化时返回 409 并提示重新预览。测试返回每个目标的结果并记录审计。点击「确认改绑」发布预览中的配置，观测状态仍由正常的区服探测更新。

区服管理通过 `ZONE_SERVER_BINDING` 用途读写主备数据源路由。调用 `POST /api/data-sources/resolve?purpose=ZONE_SERVER_BINDING` 时提供区服及适用的游戏和环境范围。主数据源停用时返回同一范围的可用备用路由。被区服引用的数据源需解除绑定后才能删除。V80 将同租户的有效引用写入路由表，并保留旧列作为迁移前记录。

新区服探测 API 使用「区服状态探测」用途。GET 接收路径或查询参数 `zoneId`，回执包含相同的区服 ID、状态和可选在线数。支持登录观测的游戏网关另返回 JSON 布尔值 `loginOpen`。已有通用 GET 绑定继续按原参数位置读取。探测按实际区服核验权限，并在请求完成时核验 API、远程连接和凭据引用版本。配置变化返回 409，原观测由后续成功探测更新。

### 区服登录开关

租户命令管理员通过 `POST /api/commands/definitions` 发布 `ZONE_LOGIN` 定义，`executorRef` 使用 `connection:<已配置连接>#/<写入路径>`。在对应游戏环境的区服配置中选择「登录审批命令」并绑定支持 `loginOpen` 的状态探测。区服范围内同时具有 `config:release`、`command:submit` 和 `datasource:execute` 的操作人，可在成功探测后填写原因、预览并提交。另一名具备该区服审批权限的人员在命令中心裁决。预览本身无远端请求。

执行器重新读取实际登录状态，按已批准的区服版本及远端连接版本发送一次。游戏网关按请求中的 `tenantId`、`gameId`、`environmentId`、`zoneId` 定位目标，原子比较 `payload.expectedLoginOpen` 后应用 `payload.loginOpen`，并按 `X-Idempotency-Key` 去重。回执须带相同的 `operationId` 和上述目标标识。已应用回执返回 `outcome: "APPLIED"`、`succeeded: 1`、`failed: 0`，并提供布尔 `previousLoginOpen` 与 `loginOpen`。明确拒绝回执返回 `outcome: "REJECTED"`、`succeeded: 0`、`failed: 1`。

匹配的应用回执记录登录目标，后续探测更新游戏实际状态。应答不明确时，命令任务进入人工复核。有效的登录探测可解除区服执行占用，同时保留原任务等待核对；重新变更须提交新的审批。区服原有开服、维护、关服状态及平台启用标志继续独立显示。

## MockWebServer 联调契约

后端测试使用五个 MockWebServer 分别模拟 mail、redeem、announcement、zone、mutation 网关。每个正式操作都应收到 `POST` JSON，并带有 `X-Idempotency-Key` 和配置签名 `X-Signature`。预览请求不得收到任何网关请求。网关返回 5xx 时，邮件保留待核对，其他操作沿用已有的失败处理。

可用 Swagger UI：`/swagger-ui/index.html`；OpenAPI JSON：`/v3/api-docs`。

## 定时公告

配置 `REMOTE_ANNOUNCEMENT_SCHEDULED_URL` 后，拥有租户范围运营提交权限的人员可按 UTC 预览、提交和取消待发布公告。到达计划时间时，后台重新检查提交人权限和租户状态。

- 网关接收带 `X-Idempotency-Key` 的 `POST`，请求包含字符串 `operationId` 和 `tenantId`，以及 `title`、`content`、`region`、UTC `publishAt` 和可选 UTC `expireAt`。
- 网关在发布后通过 2xx JSON 返回相同 `operationId` 和 `published: true`。请求包含 `expireAt` 时，回执应确认相同的失效时间，由游戏服务在该时刻失效公告。
- 结果不明确的投递显示待人工核对及操作 ID。后台保留首次投递状态供核对，定时取消可在领取前执行。
- 配置可选的 `REMOTE_ANNOUNCEMENT_RECEIPT_URL` 后，新计划可在待人工核对时查询原投递记录。网关通过 `GET` 接收 `operationId` 和 `tenantId`，发布回执需要回显这两个字符串以及 UTC `publishedAt`、`published: true` 和原定 `expireAt`（若有）。
- 配置可选的 `REMOTE_ANNOUNCEMENT_WITHDRAWAL_URL` 后，新计划成功发布且在有效期内可请求撤回。撤回 `POST` 包含新的 `operationId`、发布时的 `announcementOperationId` 和 `tenantId`，幂等头使用撤回操作 ID。确认回执回显三个字符串以及 `withdrawn: true` 和实际 UTC `withdrawnAt`。撤回结果未知时，可用已固定的查询网关按撤回操作 ID 核对。
