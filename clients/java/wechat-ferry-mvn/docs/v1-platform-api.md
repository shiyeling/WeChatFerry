# 上行平台调用说明

本文说明系统平台通过现有 `/wechat-ferry/{token}` 接口向新版机器人客户端下发 v1 命令的方式。平台不需要直接连接机器人的本地 NNG 端口。

## 消息接口

以下接口继续使用原有请求结构和 `TResponse` 响应结构：

| 接口 | v1 命令 | 前置文件 |
|---|---|---|
| `POST /wechat-ferry/{token}/send/xmlMsg` | `SEND_XML` | `resourcePath` 可选；非空时需通过 `/upload-file` 获得 `v1-file://...` 引用 |
| `POST /wechat-ferry/{token}/send/emojiMsg` | `SEND_EMOTION` | `resourcePath` 需通过 `/upload-file` 获得 `v1-file://...` 引用 |
| `POST /wechat-ferry/{token}/send/richTextMsg` | `SEND_RICH_TEXT` | 无 |
| `POST /wechat-ferry/{token}/patOnePat` | `SEND_PAT` | 无 |

XML 的 `xmlType` 字符串会转换为非负安全整数，范围与 WebSocket 协议一致。XML 的 `resourcePath` 可为空；表情的 `resourcePath` 必填。`upload-file` 对存在 v1 连接的机器人仍返回不透明引用 `v1-file://<fileId>`。

## 登录控制

- `POST /wechat-ferry/{token}/loginMode`：返回 `loggedIn`、`qrRequired`、`quickLoginAvailable`、`loggingIn`、`unavailable` 或 `unsupportedVersion`。旧协议客户端只返回 `loggedIn` 或 `unavailable`。
- `POST /wechat-ferry/{token}/loginClick`：下发 `WECHAT_CLICK_LOGIN`。兼容别名是 `POST /wechat-ferry/{token}/login/click`。成功只表示点击动作已投递，平台仍需轮询 `loginMode` 或 `loginStatus` 确认登录结果。
- `POST /wechat-ferry/{token}/loginQrCode`：在登录模式为 `qrRequired` 时下发 `GET_LOGIN_QR`，取得登录窗口截图。
- `GET /wechat-ferry/{token}/loginQrCode/{fileId}`：读取登录窗口 PNG。调用方必须是当前持有该机器人 v1 连接的上行调用。

`loginQrCode` 的 `data` 保留 `qrCodeUrl` 和 `msg`，并新增 `fileId`、`mimeType`、`expiresAt`。v1 返回的 `qrCodeUrl` 是同服务相对地址，例如：

```json
{
  "code": "200",
  "data": {
    "qrCodeUrl": "/wechat-ferry/{token}/loginQrCode/{fileId}",
    "msg": "",
    "fileId": "<fileId>",
    "mimeType": "image/png",
    "expiresAt": "2026-12-30T01:02:00Z"
  }
}
```

系统平台将基础地址与该相对地址拼接后读取。登录窗口文件默认只保留 120 秒，不计入普通长期文件存储。服务端校验：

- 文件用途必须为 `LOGIN_QR`，类型和文件名必须为 PNG；
- 文件内容必须具有 PNG 文件头；
- `relatedCommandId` 必须属于同一客户端，且对应未终态的 `GET_LOGIN_QR` 命令；
- 图片只能由返回它的 Token 对应 v1 连接读取。

旧混合协议客户端的 `loginQrCode` 响应仍保持原逻辑；不支持登录控制的旧客户端会继续使用原来的 WCF/辅助 HTTP 获取方式。

## v1 能力与命令

服务端已加入协议文档 1.4 的命令协商：

- 能力：`message.xml`、`message.emotion`、`message.richtext`、`message.pat`、`wechat.login.status`、`wechat.login.qr`、`wechat.login.auto`。
- 命令：`SEND_XML`、`SEND_EMOTION`、`SEND_RICH_TEXT`、`SEND_PAT`、`GET_LOGIN_QR`、`WECHAT_CLICK_LOGIN`。

服务端创建 Token 时可填写 `expectedAccountWxid`，v1 `REGISTER_RESULT` 会下发该字段。客户端在登录后校验实际微信 wxid，不一致时停止业务发送并进入 `ACCOUNT_BINDING_MISMATCH` 状态。

## 灰度迁移与旧协议清理

v1 客户端完成首次 `REGISTER` 后，服务端会立即：

- 以 `4409 / V1_CONNECTION_REGISTERED` 关闭并移除同 Token 的旧 `/wechat-ferry/ws` 会话；
- 注销同 Token 的旧 NNG 地址及客户端连接对象；
- 在 v1 连接就绪期间拒绝旧 WebSocket 握手和 `PUT /wechat-ferry/{token}/address` 重新登记。

因此灰度升级后状态页不会同时保留同一个 Token 的旧 WebSocket、旧 NNG 和 v1 三份活动信息。从未注册过 v1 的活动 Token 仍可继续使用旧混合协议。
