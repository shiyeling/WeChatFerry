# WeChatFerry WebSocket 协议分析与双端协作计划

> 分析对象：`wechat-ferry-mvn` 当前工作区中的 WebSocket、HTTP、WCF RPC 与客户端辅助接口。  
> 面向读者：`weizhu-robot-client` 客户端 Agent、WebSocket 服务端实现者、联调与发布负责人。  
> 结论日期：2026-12-24。

## 1. 直接结论

结论是：**可以把机器人控制面、状态上报和 WCF 请求/响应迁到 WebSocket，但不能直接沿用当前 `/wechat-ferry/ws` 实现作为正式协议，也不建议把大文件传输塞进 JSON WebSocket 帧。**

建议采用三层方案：

1. **北向 HTTP API 暂时保留**：外部调用方和管理平台继续访问 `/wechat-ferry/{token}/...`，减少上游同时改动。
2. **服务端到机器人的控制与 RPC 改用 WebSocket**：由机器人客户端主动连接服务端，服务端通过长连接下发 WCF 调用、状态查询和本地控制命令，客户端返回关联结果。
3. **大文件与图片走 HTTPS/对象存储**：上传、下载、截图结果等使用 HTTPS 文件通道，WebSocket 只传 `fileId` 或短元数据。

当前 WebSocket 实现的复用边界如下：

| 现有能力 | 是否可复用 | 说明 |
|---|---|---|
| `PING` / `PONG` 思路 | 可借鉴，需重写 | 应作为独立连接保活，不再与 `SR` 状态上报混用 |
| `SR` 状态上报思路 | 可借鉴，需重写 | 保留字段模型，但需补协议版本、序号、准确状态来源与 ACK |
| `/wechat-ferry/ws` 原始 WebSocket 入口 | 可保留路径 | 需重写握手鉴权、会话管理和消息处理器 |
| `/api/v1/websocket` STOMP/SockJS 入口 | 建议移除或隔离 | 客户端实际使用原生 WebSocket，该入口当前握手实现不完整且无业务 `@MessageMapping` |
| `CommandType` 的 `PLAY/PAUSE/SET_SPEED/SWITCH_PAGE` | 不可复用 | 属于播放终端领域，不是微信机器人能力 |
| `WebSocketSessionManager` | 已修复基础问题，仍需扩展 | 已修复重复连接替换、状态键、并发发送和关闭竞态；完整 v1 仍需拆出连接注册与请求关联组件 |
| `WzWebSocketMessage` / `WzCmdMessage` | 建议替换为 v1 信封 | 缺少请求关联、结果语义、错误码、版本与幂等字段，且使用 `@class` 多态类型 |

## 2. 当前系统真实调用链

```mermaid
flowchart LR
    Caller[调用方/管理平台] -->|HTTPS /wechat-ferry/{token}/...| Gateway[wechat-ferry-mvn]
    Gateway -->|"HTTP PUT /address"| Registry[registeredBots 内存表]
    Registry -->|NNG Pair1 + wcf.proto| WCF[机器人本机 WCF 命令端口]
    Gateway -->|HTTP multipart /upload| Helper[机器人本机辅助 HTTP 端口]
    Robot[weizhu-robot-client] -->|注册 IP 与端口| Gateway
    Robot -. WebSocket 骨架，尚未接业务 .-> Gateway
```

从代码可确认以下事实：

- 北向业务入口是 `WcfMultiplexControllerV2`，路径前缀为 `/wechat-ferry/{token}`。查询和发送操作都通过 `WcfServiceMultiplexerV2.getService(token)` 转发。
- `WcfServiceMultiplexerV2` 当前使用进程内 `ConcurrentHashMap` 保存 `token -> RemoteWcfBotLocator`，再按注册的主机与命令端口创建 `WeChatDllServiceImpl`。
- `WeChatDllServiceImpl` 将 HTTP DTO 转换为 `wcf.proto` 的 `Wcf.Request`，由 `WeChatSocketClient` 通过 NNG `Pair1Socket` 发往机器人命令端口，并同步读取 `Wcf.Response`。命令超时时间为 20 秒。
- 上传接口 `/wechat-ferry/{token}/upload-file` 当前通过 OkHttp 将 multipart 直接发到机器人辅助服务的 `http://{host}:{helperPort}/upload`；二维码图片也有直接访问辅助端口 `/qrcode` 的代码。
- 机器人侧当前仍通过 `PUT /wechat-ferry/{token}/address` 注册可达 IP、WCF 命令端口与辅助端口。这要求服务端能反向访问机器人，也是现在网络部署的主要限制。
- 现有 `/wechat-ferry/ws` 与上述业务完全断开：`WCFServerWebSocketHandler` 没有调用 `WcfServiceMultiplexerV2`，连接成功不会让 HTTP 业务走 WebSocket。

### 2.1 一个必须在客户端先验证的底层事实

`sdk.dll` 当前只导出 `WxInitSDK`、`WxDestroySDK`、`GetScreenshot`，而业务命令由 WCF 的本机 NNG Pair1 端口提供。也就是说，客户端若要让服务端通过 WebSocket 调用联系人、发消息等能力，必须提供一个**本机 WCF 桥接器**：

```text
WebSocket 命令 -> 客户端桥接器 -> NNG Pair1 本机命令端口 -> wcf.proto Request/Response
```

客户端至少需要支持 NNG Pair1 或一个随应用打包的本机 sidecar。该桥接器是否可用，是全部方案的第一项技术验证，不应等到页面和重连做完之后才发现。

另外，当前代码存在一个需要双方确认的端口冲突：WCF 消息接收端使用 `port + 1`（`WeChatSocketClient.enableRecvMsg`），而客户端辅助 HTTP 服务默认使用 `12346`，命令端口默认是 `12345`。未来启用“微信消息实时推到 WebSocket”时，`12345 + 1 = 12346` 会与辅助服务冲突，必须重新分配端口或取消辅助 HTTP 的反向监听。

### 2.2 当前北向 HTTP 能力与后端依赖

`WcfMultiplexControllerV2` 当前暴露的业务能力如下。迁到 WebSocket 后，服务端仍可保留这些 HTTP 路径，只在内部把“服务端 -> 机器人”的传输从 NNG/辅助 HTTP 换成 `wcf.invoke`/本地控制方法。

| 现有 HTTP 能力 | 路径 | 当前后端动作 |
|---|---|---|
| 查询机器人是否注册在线 | `POST /wechat-ferry/{token}/botStatus` | 查询 `registeredBots`；目标方案应由真实 WS 连接和最近心跳决定 |
| 查询微信登录状态 | `POST /wechat-ferry/{token}/loginStatus` | `FUNC_IS_LOGIN` |
| 查询登录微信 UID | `POST /wechat-ferry/{token}/loginWeChatUid` | `FUNC_GET_SELF_WXID` |
| 查询登录二维码 | `POST /wechat-ferry/{token}/loginQrCode` | `FUNC_IS_LOGIN`、`FUNC_GET_USER_INFO`、`FUNC_REFRESH_QRCODE` |
| 查询登录微信信息 | `POST /wechat-ferry/{token}/loginWeChatInfo` | `FUNC_GET_USER_INFO` |
| 查询消息类型 | `POST /wechat-ferry/{token}/list/msgType` | `FUNC_GET_MSG_TYPES` |
| 查询联系人 | `POST /wechat-ferry/{token}/list/contacts` | `FUNC_GET_CONTACTS` 及联系人头像数据整理 |
| 执行数据库查询 | `POST /wechat-ferry/{token}/list/dbSql` | `FUNC_EXEC_DB_QUERY`；需要增加行数、字节数和 SQL 权限限制 |
| 查询数据库名 | `POST /wechat-ferry/{token}/list/dbTableName` | `FUNC_GET_DB_NAMES` |
| 查询数据库表 | `POST /wechat-ferry/{token}/list/dbTable` | `FUNC_GET_DB_TABLES` |
| 查询群成员 | `POST /wechat-ferry/{token}/list/groupMember` | 多条 `FUNC_EXEC_DB_QUERY` 组合 |
| 发送文本消息 | `POST /wechat-ferry/{token}/send/textMsg` | `FUNC_SEND_TXT` |
| 发送图片消息 | `POST /wechat-ferry/{token}/send/imageMsg` | `FUNC_SEND_IMG` |
| 发送文件消息 | `POST /wechat-ferry/{token}/send/fileMsg` | `FUNC_SEND_FILE` |
| 发送 XML 消息 | `POST /wechat-ferry/{token}/send/xmlMsg` | `FUNC_SEND_XML` |
| 发送表情消息 | `POST /wechat-ferry/{token}/send/emojiMsg` | `FUNC_SEND_EMOTION` |
| 发送富文本消息 | `POST /wechat-ferry/{token}/send/richTextMsg` | `FUNC_SEND_RICH_TXT` |
| 拍一拍 | `POST /wechat-ferry/{token}/patOnePat` | `FUNC_SEND_PAT_MSG` |
| 上传文件 | `POST /wechat-ferry/{token}/upload-file` | 当前直接 multipart 转发到机器人辅助 HTTP `/upload` |
| 注册机器人地址 | `PUT /wechat-ferry/{token}/address` | 记录主机、WCF 端口和辅助端口；WS 模式下由连接身份替代 |
| 注销机器人地址 | `DELETE /wechat-ferry/{token}/address` | 删除地址和 WCF 客户端；WS 模式下由断线/关闭替代 |

另有以下状态需要区分：

- `send/msgMaster` 当前是空实现，直接返回成功，不应作为迁移基线。
- 撤回、好友申请、邀请/删除群成员、朋友圈、接收转账等方法存在于 `WeChatDllService`，但控制器对应路由被注释，暂不属于已上线北向协议。
- `/wechat-ferry/upload-file`（`WcfFileReceiver`）是服务端本机数据目录上传接口，不是机器人文件上传接口，不应与 `/wechat-ferry/{token}/upload-file` 混淆。

## 3. 当前 WebSocket 实现审计

### 3.1 协议与功能缺口

> 下表是 2026-12-24 新增 `STATUS_QUERY` 之前的审计基线。本次实现已修复“解析失败后空指针”“重复 token 替换”“状态键不一致”“并发发送”和“自身状态查询”；下表其余问题仍然适用。

| 级别 | 问题 | 代码位置与影响 |
|---|---|---|
| P0 | 握手只检查 token 非空，不校验真实性、有效期、归属或吊销状态 | `AuthHandshakeInterceptor.beforeHandshake` 只做 `StringUtils.isNotBlank(token)`；任意非空字符串都可建立连接。当前服务也缺少调用平台授权系统校验 token 的逻辑 |
| P0 | token 放在 URL 查询串并输出到日志 | `AuthHandshakeInterceptor` 打印完整 query string 与 token；反向代理、网关、接入日志也可能记录 URL |
| P0 | STOMP 入口的握手处理不完整 | `StompAuthHandshakeHandler.doHandshake` 只调用拦截器并返回布尔值，没有执行标准 WebSocket Upgrade；项目也没有 `configureMessageBroker` 或 `@MessageMapping`，该入口当前不具备可用协议闭环 |
| P0 | 没有微信业务命令与结果协议 | `WCFServerWebSocketHandler` 只处理 `PING`、`SR` 以及播放器命令；没有 `REQUEST/RESPONSE`、请求 ID、结果关联、错误结构、ACK 或业务分发 |
| P0 | 重复 token 建连替换逻辑错误 | `WebSocketSessionManager.addSession` 发现旧连接时，传入的是新连接的 `sessionId`，会移除并关闭新连接，随后仍把已关闭的新连接放进 `tokenSessionMap`；旧连接还会残留在 `sessionMap` |
| P0 | 客户端无法可靠识别目标会话 | 服务端发送命令时把 `tgt` 当成服务端 `sessionId`；客户端事先不知道该值，且连接重建后会变化 |
| P1 | 解析失败后仍继续执行 `switch(type)` | 异常分支发送错误文本后没有 `return`，`type` 仍可能为 `null`，触发 `NullPointerException` |
| P1 | 没有正文大小限制、分片或背压 | 未配置 WebSocket 文本/二进制缓冲上限；Spring/Tomcat 默认约 8 KiB，联系人列表、数据库结果、二维码或文件都可能直接超限；发送队列也没有容量控制 |
| P1 | 无并发发送保护 | `WebSocketSession.sendMessage` 未按会话串行化；多个 HTTP 请求同时经 WebSocket 发送时会竞争同一会话 |
| P1 | 状态存储键不一致 | 状态按 `token` 写入，却按 `sessionId` 读取和删除，导致查询不到或残留 |
| P1 | 异常响应不是 JSON，与正常消息协议不一致 | 对未知类型与解析错误直接返回 `Invalid message: ...` 或 `Unknown type: ...` 文本 |
| P1 | 使用 `@JsonTypeInfo(Id.CLASS)` | `WzWebSocketDataMsg` 要求客户端传 `@class` 全限定类名，耦合内部包结构，并增加不安全反序列化风险 |
| P1 | 心跳与状态上报混在一起 | 客户端同时存在 30 秒 PING 定时器和 30 秒 SR 定时器；服务端不会主动检测失活，状态内容还是写死的未登录状态 |
| P1 | 无断线恢复、去重和幂等语义 | WebSocket 只保证当前连接上的有序传输，不等于可靠投递；当前没有序号、重放、命令 ID 或结果缓存 |
| P2 | 日志记录完整业务载荷 | 收到消息即打印完整 payload；包括群号、联系人、消息内容和可能的敏感字段 |

### 3.2 当前消息格式示例

客户端骨架发送的心跳：

```json
{
  "type": "PING",
  "time": "2026-12-24 01:02:03",
  "src": "",
  "tgt": ""
}
```

服务端返回：

```json
{
  "type": "PONG",
  "src": null,
  "tgt": "<server-session-id>",
  "time": null
}
```

客户端状态上报：

```json
{
  "type": "SR",
  "src": "",
  "tgt": "",
  "time": "2026-12-24T01:02:03.456Z",
  "data": {
    "@class": "com.wechat.ferry.controller.ws.dto.RobotStatus",
    "wxStarted": true,
    "loggedIn": false
  }
}
```

这些字段适合证明两端曾经想建立连接，但不足以作为正式协议：没有协议版本，没有主动方独立的请求标识，没有 `ok/error`，没有结果关联，也依赖服务端内部类名。

## 4. 可行性判断

### 4.1 适合迁到 WebSocket 的部分

- 机器人上线、下线、登录状态、WCF 启动状态、最近心跳与能力上报。
- 原有 `Wcf.Request -> Wcf.Response` 的同步 RPC：它本质上已经是请求/响应模型，适合在一条长连接上按请求 ID 复用。
- 需要服务端主动下发、机器人不在公网可达场景下的命令，例如发消息、查询联系人、群成员、数据库元信息、启动/停止控制。
- 未来从本地 WCF 消息端口收到的微信新消息事件，可按序号推送给服务端。

### 4.2 不建议走 WebSocket JSON 的部分

- 最大 128 MB 的文件上传、图片、视频、截图原始数据。JSON Base64 会额外膨胀约 33%，还会造成长时占用连接、内存峰值和队头阻塞。
- 任意 SQL 的大结果集。应在协议层分页、限制行数和字节数，或保留 HTTP 下载式接口。
- 公共北向 API 的立即替换。先让服务端内部把 HTTP 请求适配成 WebSocket RPC，才能在不破坏调用方的情况下切换。

### 4.3 可靠性边界

WebSocket 只提供连接存活期间的字节流和帧有序性，不提供以下保证：

- 断线期间的命令保存；
- 超时后操作到底有没有在机器人上执行；
- 重连后的重复投递去重；
- 多实例之间的会话路由。

因此读操作可自动重试；写操作必须使用 `commandId` / `idempotencyKey` 和客户端去重。没有持久化去重能力前，写命令超时只能返回“结果未知”，不能自动重发“发送消息”等副作用操作。

## 5. 推荐的 WebSocket v1 协议

### 5.1 传输与入口

- 仅使用原生 RFC 6455 WebSocket，生产环境只允许 WSS。
- 不使用 STOMP/SockJS 作为机器人通道；如管理后台浏览器确实需要 STOMP，应另建明确入口和消息代理配置。
- 入口保持 `/wechat-ferry/ws`。发布前必须确认公网入口 `wss://{domain}/wechat-ferry/ws` 经反向代理后仍映射到该路径，并确认代理支持 `Upgrade`、`Connection`、足够长的空闲超时和关闭帧转发。
- 控制、状态、事件使用文本帧（UTF-8 JSON）；WCF RPC 使用二进制帧承载现有 protobuf 字节。

### 5.2 鉴权与身份

生产推荐方案：

1. 机器人客户端使用 Node `ws` 库或等价客户端，在握手请求中发送 `Authorization: Bearer <robotToken>`；不把长期 token 放进 URL。
2. 服务端通过权威授权服务或缓存校验 token 的有效期、状态与机器人归属；当前 WeChatFerry 服务只有 token 字符串，无法独立完成这一步。
3. 校验成功后，把 `botTokenHash`、`botId`（如有）、`connectionId` 写入会话属性；业务层不依赖可变的 `WebSocketSession.id` 作为业务主键。
4. 生产强制 WSS；日志只记录 token 哈希前几位、`botId` 或 `connectionId`，不记录原始 token、ticket、完整握手 URL 或正文。

若客户端受运行库限制无法设置握手请求头，可使用 HTTPS 申请一次性短期 ticket，再放进查询参数连接；ticket 必须单次使用、有效期不超过 60 秒、不可用于 HTTP 业务。**长期 bot token 放在 URL 只允许作为过渡兼容方案，不应进入正式协议。**

### 5.3 统一 JSON 信封

所有文本帧使用统一信封，推荐字段为 camelCase：

```json
{
  "v": 1,
  "type": "REQ",
  "id": "01J9Z8Y6Q4G8T2M3N5P7R9S1V3",
  "method": "robot.status.get",
  "ts": 1766509323456,
  "payload": {},
  "meta": {
    "traceId": "optional-trace-id",
    "idempotencyKey": "optional-for-write-operations"
  }
}
```

字段约定：

| 字段 | 必填 | 说明 |
|---|---|---|
| `v` | 是 | 协议主版本，v1 固定为 `1`；不兼容修改必须升到 `2` |
| `type` | 是 | `HELLO`、`WELCOME`、`PING`、`PONG`、`REQ`、`RES`、`EVT`、`ACK`、`ERROR` |
| `id` | 是 | 每条消息唯一；建议 UUIDv7 或雪花式时间有序 ID |
| `replyTo` | 响应必填 | 等于被响应请求的 `id`，用于并发请求关联 |
| `method` / `event` | 按类型必填 | `REQ` 使用 `method`，`EVT` 使用 `event` |
| `ts` | 是 | Unix 毫秒时间戳，不使用无时区字符串 |
| `payload` | 否 | 业务字段；无内容时为 `{}` |
| `ok` | 响应必填 | 请求成功为 `true`，失败为 `false` |
| `error` | 失败必填 | `{ "code": "ROBOT_OFFLINE", "message": "...", "retryable": true }` |
| `seq` | 事件必填 | 服务端或客户端单调递增序号，用于断线恢复与去重 |
| `meta.traceId` | 否 | 贯穿 HTTP 请求、服务端处理和客户端日志 |
| `meta.idempotencyKey` | 写操作建议必填 | 同一业务命令重试时保持不变 |

响应示例：

```json
{
  "v": 1,
  "type": "RES",
  "id": "01J9Z8YAC52WQ0V6S4K8M1H7D9",
  "replyTo": "01J9Z8Y6Q4G8T2M3N5P7R9S1V3",
  "method": "robot.status.get",
  "ts": 1766509323502,
  "ok": true,
  "payload": {
    "wxStarted": true,
    "wxStartError": "",
    "loggedIn": true,
    "weChatUid": "wxid_xxx",
    "weChatNickname": "robot"
  },
  "error": null
}
```

### 5.4 建连、保活与重连

1. 建连后客户端先发 `HELLO`，携带协议版本、客户端版本、稳定 `instanceId`、能力列表和本地最近已处理的 `seq`。
2. 服务端返回 `WELCOME`，携带 `connectionId`、服务器时间、心跳周期、空闲超时、最大帧大小、WCF 最大并发数。
3. 客户端每 20 秒发送 JSON `PING`，服务端立即回 `PONG` 并回显 `nonce`。服务端 60 秒未收到任何有效帧则关闭连接；客户端连续两个周期未收到 `PONG` 或任何业务帧即主动重连。
4. 重连使用指数退避加随机抖动，例如 `1s, 2s, 4s, 8s, 16s, 30s`，上限 30 秒或 60 秒；主动调用 `disconnect()` 必须取消正在等待的重连定时器。
5. 同一个机器人只允许一条活跃连接。新连接鉴权通过后，服务端先完整注册新会话，再以私有关闭码 `4009 SESSION_REPLACED` 关闭旧会话；旧连接的延迟关闭回调不得删除新会话。
6. 状态上报与心跳分开：状态变化时立即上报，之后最多每 30 秒校准一次；不能再把状态帧当作心跳。

建议私有关闭码：

| 代码 | 名称 | 含义 |
|---:|---|---|
| 1000 | `NORMAL` | 主动正常关闭 |
| 4001 | `AUTH_FAILED` | token/ticket 无效、过期或归属不符 |
| 4002 | `PROTOCOL_ERROR` | 消息结构非法或版本不支持 |
| 4003 | `AUTH_TIMEOUT` | 建连后规定时间未完成握手 |
| 4008 | `RATE_LIMITED` | 客户端发送过频 |
| 4009 | `SESSION_REPLACED` | 同一机器人被新连接替换 |
| 4010 | `SERVER_SHUTDOWN` | 服务端维护或重启 |
| 4013 | `PAYLOAD_TOO_LARGE` | 帧或业务载荷超限 |

### 5.5 消息类型与方法分层

建议把“协议控制”“机器人本地操作”“WCF 业务调用”分开：

| 类型/方法 | 方向 | 传输 | 用途 |
|---|---|---|---|
| `HELLO` / `WELCOME` | 双向各一次 | 文本 JSON | 协议协商、能力交换、续传序号 |
| `PING` / `PONG` | 客户端到服务端为主 | 文本 JSON | 连接保活 |
| `robot.status.report` | 客户端到服务端 | 文本 JSON | 主动上报真实 `RobotStatus` |
| `robot.status.get` | 服务端到客户端 | 文本 JSON | 服务端实时查询状态 |
| `robot.control.start` / `stop` / `restart` | 服务端到客户端 | 文本 JSON | 调用客户端本地生命周期能力 |
| `helper.screenshot` | 服务端到客户端 | 文本 JSON | 触发本地截图，返回 `fileId` 或本地路径元数据 |
| `wcf.invoke` | 服务端到客户端 | 二进制帧 | 透明转发 `wcf.proto` 的 `Request/Response` |
| `wcf.message` | 客户端到服务端 | 二进制帧 | 转发本机 WCF 消息端口收到的 `WxMsg` |
| `file.download` / `file.prepare` | 服务端到客户端 | 文本 JSON | 通过 HTTPS 拉取服务端文件，不走大正文 WS |

说明：

- `wcf.invoke` 由服务端继续负责将 HTTP DTO 转换为 `Wcf.Request`，并解析 `Wcf.Response`。客户端桥接器无需重复实现业务 DTO，只负责把 protobuf 字节交给本机 NNG Pair1 并返回原始响应字节。
- 这样 `WcfMultiplexControllerV2` 与大部分 `WeChatDllServiceImpl` 的业务转换可以保持稳定，只需替换 `WeChatSocketClient` 这一层传输。
- 状态中的 `wxStarted`、`loggedIn` 等必须来自客户端真实状态，不再写死 `false`。

### 5.6 `wcf.invoke` 二进制帧格式

一个 WebSocket 二进制消息即一次完整帧，不再额外套 Base64：

```text
+----------+------------------+----------------------------+----------------------+
| 4 bytes  | 4 bytes uint32BE | UTF-8 JSON header          | raw protobuf body    |
| "WFW1"   | headerBytes      | 与控制信封同构的元数据      | Wcf.Request/Response |
+----------+------------------+----------------------------+----------------------+
```

请求头示例：

```json
{
  "v": 1,
  "type": "REQ",
  "id": "01J9Z8Y...",
  "method": "wcf.invoke",
  "ts": 1766509323456,
  "payload": {
    "func": "FUNC_GET_CONTACTS",
    "encoding": "protobuf",
    "schema": "wcf.proto",
    "timeoutMs": 20000
  },
  "meta": {
    "traceId": "..."
  }
}
```

响应头包含相同 `id`、`replyTo`、`method` 和 `ok`；成功时后接 `Wcf.Response` 原始字节，失败时正文为空并填写 `error`。

边界要求：

- 客户端对同一本机 WCF Pair1 连接串行调用，建议 `wcfMaxInFlight = 1`。WebSocket 上可以有多个在途请求，但客户端桥接器应按队列顺序执行，避免并发读写同一 NNG socket。
- 服务端默认单命令超时保持 20 秒，可配置；队列已满时立即返回 `QUEUE_FULL`，不要无限堆积。
- 服务端建议允许控制帧最大 64 KiB，WCF 二进制帧最大 4 MiB；联系人等大结果应在 `WeChatDllServiceImpl` 层分页或在协议层约定分块，避免单帧无限增长。
- `FUNC_EXEC_DB_QUERY` 必须限制返回行数、字节数与超时时间；不建议允许外部无约束执行任意 SQL。

### 5.7 结果语义、幂等与顺序

- `REQ` 与 `RES` 通过 `id`/`replyTo` 一一对应，客户端可以收到乱序响应，服务端必须按请求 ID 匹配，禁止“把下一帧当作上一请求的结果”。
- 读请求超时可有限重试 1 次；写请求只有在相同 `idempotencyKey` 且客户端有去重缓存时才能自动重试。
- 客户端至少缓存最近 24 小时的已处理写命令 ID 与结果；同一个 `idempotencyKey` 再次到达时直接重放结果，不再次调用 WCF。
- 若客户端目前只能内存去重，则服务端不得自动重试超时写命令，返回 `RESULT_UNKNOWN` 由上层决定是否人工核对。
- 服务端命令序号和客户端事件序号分别单调增加；`HELLO.resumeFromSeq` 用于补发可恢复事件。会话记录只保留在内存时，只支持短时重连，不支持服务端重启后的补发。

### 5.8 大文件边界

首版建议明确采用以下流程：

1. 外部调用方仍通过 HTTPS 上传到服务端 `/wechat-ferry/{token}/upload-file`。
2. 服务端将文件放入对象存储或受控文件目录，生成短期可下载的 `fileId`/URL。
3. 服务端通过 WebSocket 下发 `message.sendFile` 或 `file.download`，只携带元数据。
4. 客户端主动通过 HTTPS 下载到本地临时目录，校验大小和 SHA-256 后，再调用本机 WCF 发送。
5. 截图、二维码等反方向文件由客户端主动上传到服务端文件接口，再通过 WebSocket 事件回报 `fileId`。

如果短期内必须复用现有 `/upload` 辅助接口，可把它作为过渡兼容路径，但这不是消除反向可达性的最终方案。

## 6. 服务端改造建议

### 6.1 先抽离传输层

建议在 `WeChatDllServiceImpl` 与 `WeChatSocketClient` 之间增加接口，例如：

```java
public interface RobotRpcTransport {
    Wcf.Response invoke(String botToken, Wcf.Request request, Duration timeout);
}
```

提供两个实现：

- `NngRobotRpcTransport`：保留现有直连机器人端口的能力，用于回滚和老客户端。
- `WebSocketRobotRpcTransport`：按 token 找到当前活跃 WebSocket，序列化请求、登记等待器、发送二进制帧、等待关联响应。

服务选择器按配置或机器人能力决定走哪条链路；首版不要对所有机器人同时启用两条写链路。

### 6.2 重写会话与请求关联组件

- `RobotConnectionRegistry`：维护 `botTokenHash -> ConnectionContext`、`connectionId -> ConnectionContext`；以 CAS 或锁保证单机器人只有一条有效连接。
- `ConnectionContext`：保存 `WebSocketSession`、`connectionId`、`instanceId`、能力、最近心跳、最近状态、最近事件序号和发送队列。
- 所有发送通过 `ConcurrentWebSocketSessionDecorator` 或每连接单线程发送器串行化，禁止直接并发调用 `WebSocketSession.sendMessage`。
- `PendingRequestRegistry`：以 `requestId` 保存 `CompletableFuture<Response>`、超时任务和 `traceId`；超时或断线时完成异常结果并清理，避免永不完成和内存泄漏。
- 删除 `robotStatusMap` 的双键存储；状态归属 `ConnectionContext`，对外通过稳定业务 ID/ token 查询。

### 6.3 清理旧 WebSocket 代码

- 删除未使用的 STOMP/SockJS 入口，或明确移动到独立配置并补齐真正的握手与消息映射。机器人通道不依赖 STOMP。
- 删除 `CommandType` 中播放器枚举与 `PLAY/PAUSE/SET_SPEED/SWITCH_PAGE` 分支。
- 去掉 `@JsonTypeInfo(Id.CLASS)` 与 `@class` 字段，改为白名单的明确 payload DTO。
- 所有错误统一返回 JSON `ERROR` 或失败 `RES`，解析失败后立即返回，不能继续进入 `switch(null)`。
- 日志降噪：记录 `requestId`、`botId/tokenHash`、方法、耗时和结果码，不打印 token、完整请求体、消息正文或数据库结果。

### 6.4 服务端侧业务切换顺序

1. 只读且低风险：`botStatus`、`loginStatus`、`loginWeChatUid`、`loginWeChatInfo`、`list/msgType`、`list/groupMember`、`list/dbTableName`、`list/dbTable`。
2. 只读但体积大：`list/contacts`、`list/dbSql`，先完成分页/大小限制和超时，再切。
3. 低风险写：`patOnePat` 以及可明确测试的测试文本消息。
4. 高风险写：`send/textMsg`、`send/imageMsg`、`send/fileMsg`、`send/xmlMsg`、`send/emojiMsg`、`send/richTextMsg`、上传和后续好友/群管理。
5. 最后下线 `PUT /address` 与 `DELETE /address` 的强依赖，保留兼容期；HTTP API 本身可继续存在，只是在内部换成 WebSocket 传输。

## 7. 客户端改造建议

- 把 `WebsocketClient.ts` 重写为显式状态机：`DISCONNECTED -> CONNECTING -> AUTHENTICATING/HELLO -> READY -> RECONNECT_WAIT -> CLOSING`。
- `connect()` 只创建一个连接，不允许重复构造定时器；把 `onopen/onmessage/onerror/onclose` 在创建 `WebSocket` 时一次绑定。
- 删除 `WebsocketClient` 与 `WcfRpcService` 两处各自维护的心跳定时器，只保留协议层一个心跳和一个状态上报调度器。
- 连接地址由 `https://host/wechat-ferry/` 正确转换为 `wss://host/wechat-ferry/ws`；去掉尾斜杠后再拼接，避免双斜杠；生产拒绝 `ws://` 和明文 HTTP。
- 认证完成后发送 `HELLO`，收到 `WELCOME` 才允许发送业务请求；服务端 `WELCOME` 前拒绝业务帧。
- 用请求 ID 匹配响应，支持乱序；为每个在途请求设置超时；断线时对所有在途请求产生明确的 `CONNECTION_CLOSED` 结果。
- 实现有界离线队列、指数退避加抖动、主动断开取消重连、事件序号 ACK、写命令本地去重。
- 实现 WCF 本机桥接器，先验证 NNG Pair1 能完成 `FUNC_IS_LOGIN` 的 `Request -> Response` 闭环，再扩展到全部 `Functions`。
- 将状态上报改成真实字段；处理消息、登录变化、DLL 错误/退出事件时要及时上报，并在重连后补发当前快照。
- 本地 Express 辅助服务只绑定 `127.0.0.1` 或直接取消反向监听；若仍需 HTTP，保留 token 校验、来源校验和安全上传限制。
- 在 `before-quit` 清理顺序中先发送关闭帧、等待短时 flush，再停止 WCF/WS 资源；注意现有 `sdk.dll` 加载后可能阻止正常进程退出的已知问题。

## 8. 双端协作工作计划

估计周期：两位 Agent/开发并行约 1–2 个自然周；如果客户端 NNG 桥接或原生打包无法复用现成库，需把阶段 0 的 spike 单列评估。每个阶段以双方运行同一组契约用例作为出口，不以“单边能编译”作为完成标准。

### 阶段 0：协议冻结与关键技术验证（0.5–1 天）

**服务端负责：**

- 确认公网 `wss://.../wechat-ferry/ws` 到后端 `/wechat-ferry/ws` 的真实转发路径、代理空闲超时与压缩/帧大小限制。
- 明确 token 的权威校验来源、过期/吊销策略及是否支持多实例路由。
- 和客户端确认 v1 信封、二进制 `wcf.invoke` 帧、错误码、关闭码和幂等规则。
- 准备仅用于本地联调的测试 token、mock WCF 响应与消息样本。

**客户端负责：**

- 做 NNG Pair1 最小验证：连接本机 WCF 命令端口，发送 `FUNC_IS_LOGIN` protobuf 字节，读取并解析 `Wcf.Response`。
- 确认 Node/Electron 采用的 WebSocket 库是否支持握手 `Authorization` 头；若不支持，确定一次性 ticket 方案。
- 确认 WCF 消息端口（`cmdPort + 1`）与辅助 HTTP 端口 12346 的冲突处理方式。
- 给出 DLL 启动/停止/截图状态如何映射到 `RobotStatus` 和本地控制方法。

**出口标准：**

- 双方签署一页 v1 协议契约和消息样例，不再使用 `@class`、播放器命令或双心跳。
- NNG 最小闭环在开发机通过；如不通过，立即改为 sidecar 方案，不继续在后层堆功能。

### 阶段 1：服务端 WebSocket 基础设施（1–2 天）

**服务端任务：**

- 重写 `WebSocketConfig`、`AuthHandshakeInterceptor`、`WCFServerWebSocketHandler`、`WebSocketSessionManager`（或替换为新组件）。
- 实现 token 校验接入点、`HELLO/WELCOME`、JSON 错误结构、协议版本判断、最大帧大小、速率限制和心跳超时。
- 实现单机器人唯一连接替换、稳定的 `connectionId`、每连接串行发送和有界队列。
- 实现 `PendingRequestRegistry` 与 `RobotRpcTransport` 接口，先不切任何业务。
- 清理 STOMP/SockJS 死入口、旧 `CommandType` 和 `@JsonTypeInfo`。
- 增加服务端契约测试与本地假客户端。

**客户端暂不依赖实现细节：**

- 按契约实现 `HELLO/WELCOME`、PING/PONG、协议错误处理、关闭码日志脱敏和重连状态机。

**出口标准：**

- 缺 token、错 token、重复 token、重复建连、畸形 JSON、超时、超限帧、并发发送和关闭竞态测试全部通过。
- 同一机器人切换连接时，旧会话收到 `4009`，新会话可用，服务层查询到的状态始终来自新连接。

### 阶段 2：双端连接闭环与状态链路（1–2 天）

**客户端任务：**

- 重写 `WebsocketClient.ts` 生命周期；用显式状态机取代散落的 `isConnected` 布尔值和两套定时器。
- 接通真实 `RobotStatus`、状态变化上报、`WELCOME` 后的能力协商与重连后状态快照。
- 实现有界离线队列、请求关联、超时、错误归一化和日志脱敏。

**服务端任务：**

- 将连接状态和最近状态接到业务查询层，支持服务端按 token 判断在线状态。
- 编写 mock 客户端和断线/重连/重复连接集成测试。

**出口标准：**

- 客户端连续断网、重连 30 次不残留定时器、不重复建连，抖动退避生效。
- 机器人状态在服务端可在 1 秒内反映，断线后在服务端超时窗口内转为离线。
- 日志中不出现 token、Authorization 头、完整握手 URL 或消息正文。

### 阶段 3：只读 WCF 业务经 WebSocket 试运行（2–4 天）

**客户端任务：**

- 完成 NNG Pair1 本机桥接器和单 worker 串行队列；实现请求超时和 WCF 错误转换。
- 先支持 `FUNC_IS_LOGIN`、`FUNC_GET_SELF_WXID`、`FUNC_GET_USER_INFO`、`FUNC_GET_CONTACTS`、`FUNC_GET_MSG_TYPES`、数据库元信息等只读函数。
- 大结果按契约上限返回；超限时返回明确错误，不能截断后伪装成功。

**服务端任务：**

- 新增 `WsWcfTransport`，用特性开关按 token/环境灰度；保留 NNG 直连回滚。
- 将 `botStatus`、`loginStatus`、`loginWeChatUid`、`loginWeChatInfo`、`list/msgType`、`list/contacts`、`list/groupMember`、`list/dbTableName`、`list/dbTable` 接入 WebSocket 传输。
- 对只读接口做 HTTP 与 WS 结果对比（shadow compare），不向真实用户暴露差异。

**出口标准：**

- 黄金样本下 HTTP 返回与 WS 返回字段一致；不会把响应匹配到错误请求。
- 断线时所有在途请求在超时内明确失败；连接恢复后无残留 pending future。
- 至少一个测试机器人连续运行 24 小时无内存、会话或线程泄漏。

### 阶段 4：写操作、文件与端到端任务闭环（2–4 天）

**客户端任务：**

- 接入发送文本、图片、文件、XML、表情、富文本、拍一拍等 WCF 写函数。
- 实现 `idempotencyKey` 去重与结果缓存；写命令超时返回明确状态，禁止无依据重试。
- 实现文件下载或本地上传策略；截图、二维码等通过 HTTPS 文件通道回传 `fileId`。
- 将微信消息接收事件接到 `wcf.message`（先解决端口冲突），实现事件序号与 ACK。

**服务端任务：**

- 在特性开关下切换写接口到 WebSocket；同一写命令只能走一条传输，禁止 HTTP 与 WS 双写造成重复发送。
- 增加幂等键生成/透传、服务端结果未知状态和超时策略。
- 实现文件引用、短期 URL、大小与哈希校验；保留旧 HTTP 上传作为回滚路径。

**出口标准：**

- 测试环境完成“查询联系人 -> 上传文件 -> 发文件消息 -> 结果回执”完整链路。
- 同一 `idempotencyKey` 重复发送两次只产生一次实际微信发送。
- 客户端在收到命令后、执行前/执行中断线，两端都能给出确定且不误导的结果。

### 阶段 5：灰度切换、观测与收尾（1–2 天，另加观察期）

**双端共同任务：**

- 建立指标：在线机器人数、握手失败、重连次数、心跳 RTT、pending 数、超时数、队列深度、WCF 延迟、去重命中、帧字节数。
- 用配置开关按机器人灰度：1 个测试机器人 -> 小批 -> 全量；保留一键回退 NNG/HTTP 路径。
- 先观察一个完整业务周期，再停止要求机器人开放 12345/12346 入站端口；确认仍依赖反向访问的接口已全部迁移。
- 下线旧 STOMP、播放器命令、`/address` 强依赖和机器人侧对公网暴露的辅助 HTTP。

**出口标准：**

- 机器人位于 NAT/无入站端口环境时，只靠主动 WSS 出站即可完成查询、发送和状态上报。
- 回滚开关验证通过；告警能发现失活、重连风暴、队列积压和 WCF 超时。

## 9. 双端协作方式

建议双方按“契约先行”协作：

1. **唯一协议源**：本文档 + 后续生成的 JSON Schema/消息样例是唯一依据；任何一方新增字段先更新契约，不在聊天或代码里口头约定。
2. **兼容规则**：v1 内只允许新增可选字段；删除、改语义、改类型必须升 `v`。未知 `type`、未知方法、未知错误码必须可诊断并保持连接或按关闭码退出。
3. **共享样例**：建议新增 `protocol-fixtures/`，至少放 `hello`、`welcome`、`ping`、`pong`、`status`、`wcf-invoke`、`wcf-message`、`error` 的请求/响应样本，两端 CI 均解析同一份文件。
4. **阶段门禁**：每阶段结束由服务端跑服务端契约测试、客户端跑客户端单测，双方联跑一项端到端测试；通过后才进入下一阶段。
5. **变更节奏**：阶段 3 之前尽量冻结消息字段；阶段 3 之后只做向后兼容补充。不要一边改字段名一边灰度。
6. **责任边界**：
   - 服务端负责 token 校验接入、会话生命周期、协议版本、请求关联、HTTP 北向兼容、灰度开关与观测。
   - 客户端负责出站连接、状态机、重连、本地 WCF 桥接、真实状态、去重、执行结果与日志脱敏。
   - 文件存储/对象存储部署由服务端牵头，客户端只负责通过 HTTPS 上传/下载及校验。

## 10. 联调前必须敲定的问题

1. **token 校验来源**：WeChatFerry 当前服务没有授权数据，应由哪个平台服务提供 token 有效性、所属机器人、过期/吊销和多连接策略校验？
2. **客户端 NNG 能力**：使用 Node 原生 NNG 包，还是随 Electron 打包一个小型 sidecar？该决定直接影响包体、签名和原生 DLL 生命周期。
3. **公网路径与代理**：`wxrobot.weizhukeji.net/wechat-ferry/ws` 是否原样转发到后端 `/wechat-ferry/ws`？代理最大帧、空闲超时、`Upgrade` 头和连接数限制是多少？
4. **端口冲突**：WCF 消息端口 `cmdPort + 1` 与本地辅助 HTTP 12346 如何分离？
5. **部署形态**：WeChatFerry 是单实例还是多实例？当前会话在进程内 HashMap 中；若多实例，必须增加会话路由、共享状态或粘性路由。
6. **写命令可靠性**：首版是否接受“超时返回结果未知且不自动重试”，还是一开始就做服务端 outbox + 客户端持久化去重？
7. **文件通道**：是否已有对象存储/文件服务可用？若没有，大文件阶段需要先补文件持久化，否则只能维持反向 HTTP，无法真正解决 NAT 部署。
8. **多机器人共用 token**：业务上是否允许？当前 `token -> 单 session` 假设一个 token 只对应一个机器人；如允许多个，应从协议层改为 `botId + token`。

## 11. 给客户端侧 Agent 的交接摘要

- 可以把 `/wechat-ferry/ws` 作为入口，但当前服务端实现只能当连接骨架参考，不能直接按它的 `PLAY/PAUSE` 或 `@class` 格式开发正式业务。
- 先解决两件事：客户端本机 NNG Pair1 -> WCF 命令端口的最小闭环，以及公网 WSS 路径/鉴权方式确认。
- v1 使用版本化 JSON 信封做控制与状态；WCF 请求/响应建议使用 `WFW1` 二进制帧透明转发现有 `wcf.proto`，避免客户端重复实现整套业务 DTO。
- 心跳只保留一套，状态上报独立；重连使用指数退避+抖动；写命令必须带幂等键，未确认时不要无依据重发。
- 文件保持 HTTPS/对象存储，WebSocket 只传 `fileId`/元数据；`128 MB` 以内的文件都不要用 JSON Base64 直接塞进 WS。
- 服务端会先提供：单 bot 单连接、`HELLO/WELCOME`、`PING/PONG`、结构化 `RES/ERROR`、请求 ID 关联、状态查询、`wcf.invoke`、灰度开关与契约测试。
- 客户端需要先提供：真正的状态机与重连、真实 `RobotStatus`、NNG 桥接、结果回执、幂等去重、文件 HTTPS 拉取/上传和日志脱敏。
- 推进顺序固定为：协议/技术 spike -> 连接与状态闭环 -> 只读 WCF -> 写操作与文件 -> 灰度切换；写操作不要 HTTP 与 WebSocket 同时双发。

## 12. 代码证据索引

服务端：

- `src/main/java/com/wechat/ferry/controller/ws/WebSocketConfig.java`：两个 WebSocket 入口与跨域配置。
- `src/main/java/com/wechat/ferry/controller/ws/AuthHandshakeInterceptor.java`：查询参数 token、日志输出与仅判空鉴权。
- `src/main/java/com/wechat/ferry/controller/ws/StompAuthHandshakeHandler.java`：不完整的 STOMP 握手实现。
- `src/main/java/com/wechat/ferry/controller/ws/WCFServerWebSocketHandler.java`：当前消息类型、解析、状态与命令分发。
- `src/main/java/com/wechat/ferry/controller/ws/WebSocketSessionManager.java`：会话映射、状态缓存、关闭和发送逻辑。
- `src/main/java/com/wechat/ferry/controller/ws/msg/`：当前消息模型、`CommandType` 与 `@class` 多态字段。
- `src/main/java/com/wechat/ferry/controller/WcfMultiplexControllerV2.java`：现有北向 HTTP 业务接口与 `/address` 注册。
- `src/main/java/com/wechat/ferry/service/impl/WcfServiceMultiplexerV2.java`：内存注册表、HTTP 上传与辅助端口访问。
- `src/main/java/com/wechat/ferry/service/impl/WeChatDllServiceImpl.java`：HTTP DTO 与 `wcf.proto` 的转换。
- `src/main/java/com/wechat/ferry/handle/WeChatSocketClient.java`：NNG Pair1、20 秒超时与 `port + 1` 消息接收端口。
- `src/main/resources/proto/wcf.proto`：WCF 请求/响应与函数枚举。

客户端侧现有线索（供联调对照）：

- `D:/src/weizhu-robot-client/工作日志.md`：v2 目标、现有 WebSocket/SDK 限制。
- `D:/src/weizhu-robot-client/packages/main/src/modules/WebsocketClient.ts`：当前查询参数 token、双定时器与连接骨架。
- `D:/src/weizhu-robot-client/packages/main/src/modules/WcfRpcService.ts`：`connect-ws`、SR 状态上报与本地 REST 服务。
- `D:/src/weizhu-robot-client/packages/main/src/dll/DllManager.ts`：`sdk.dll` 当前仅导出的函数。

## 13. 当前已实现的自身机器人状态查询（2026-12-24）

服务端已在现有 `/wechat-ferry/ws` 通道上实现按连接 token 查询自身机器人状态。此实现兼容当前客户端使用的 `PING`、`SR` 消息；它属于旧消息体系的增量能力，完整 v1 信封方案见第 5 节。

### 13.1 连接与身份

- 客户端连接：`wss://{domain}/wechat-ferry/ws?token={自己的token}`。
- 服务端把握手 token 绑定到当前 WebSocket 会话。
- 查询默认使用当前连接绑定的 token；请求中也可以显式传 `token`，但必须与当前连接一致，否则返回 `FORBIDDEN`。该接口不能查询其他 token 的机器人。

### 13.2 查询请求

```json
{
  "type": "STATUS_QUERY",
  "requestId": "status-query-001"
}
```

字段说明：

- `type` 必填，固定为 `STATUS_QUERY`。
- `requestId` 可选，响应会原样返回，便于客户端关联请求。
- `token` 可选；不传时使用 WebSocket 握手绑定的 token，传入时必须与握手 token 完全相同。

### 13.3 查询响应

```json
{
  "type": "STATUS_RESULT",
  "src": "server",
  "tgt": "<server-session-id>",
  "time": "2026-12-24T01:02:03.456Z",
  "requestId": "status-query-001",
  "data": {
    "clientOnline": true,
    "statusReported": true,
    "wxRunning": true,
    "wxOnline": true,
    "wxStartError": "",
    "weChatUid": "wxid_xxx",
    "weChatNickname": "机器人昵称",
    "phone": "13800000000",
    "homePath": "C:/wcf",
    "connectedAt": 1766509323456,
    "lastReportAt": 1766509324000
  }
}
```

字段语义：

| 字段 | 说明 |
|---|---|
| `clientOnline` | 主控服务器视角：当前 token 是否有一条有效的 WebSocket 会话 |
| `statusReported` | 客户端是否已通过 `SR` 上报过状态；连接后尚未上报时为 `false` |
| `wxRunning` | 客户端最近上报的 `wxStarted`，即微信进程是否运行 |
| `wxOnline` | 客户端最近上报的 `loggedIn`，即微信是否登录在线 |
| `wxStartError` | 微信启动错误信息 |
| `weChatUid` / `weChatNickname` / `phone` / `homePath` | 客户端最近上报的微信信息 |
| `connectedAt` | 当前 WebSocket 会话建立时间，Unix 毫秒时间戳 |
| `lastReportAt` | 最近一次状态上报时间，Unix 毫秒时间戳；未上报时为 `null` |

示例说明：连接刚建立但客户端还没发送 `SR` 时，返回 `clientOnline=true`、`statusReported=false`、`wxRunning=false`、`wxOnline=false`。客户端可以通过以下消息上报真实状态：

```json
{
  "type": "SR",
  "src": "",
  "tgt": "",
  "time": "2026-12-24T01:02:03.456Z",
  "data": {
    "wxStarted": true,
    "wxStartError": "",
    "loggedIn": true,
    "weChatUid": "wxid_xxx",
    "weChatNickname": "机器人昵称",
    "phone": "13800000000",
    "homePath": "C:/wcf"
  }
}
```

### 13.4 错误响应

错误统一使用 JSON 文本帧：

```json
{
  "type": "ERROR",
  "src": "server",
  "tgt": "<server-session-id>",
  "time": "2026-12-24T01:02:03.456Z",
  "requestId": "status-query-001",
  "code": "FORBIDDEN",
  "message": "Token does not match the connected robot"
}
```

常见错误码：`INVALID_MESSAGE`、`INVALID_STATUS_REPORT`、`FORBIDDEN`、`SESSION_REPLACED`、`UNSUPPORTED_MESSAGE`、`UNSUPPORTED_COMMAND`。

### 13.5 会话规则

- 同一 token 建立新连接时，服务端注册新会话并以关闭码 `4009 SESSION_REPLACED` 关闭旧会话。
- 旧连接之后到达的 `SR` 或查询会被视为非当前会话，不能覆盖新连接状态。
- 旧连接关闭回调不会删除已经替换它的新会话。
- 当前实现只在进程内存中保存会话和最近状态；服务重启后状态清空，客户端需要重连并重新上报 `SR`。

