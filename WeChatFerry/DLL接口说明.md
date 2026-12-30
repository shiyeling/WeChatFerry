# WeChatFerry SDK / DLL 接口说明

> 目标微信版本：`3.9.12.51`（Windows x64）<br>
> 接口文件：`sdk.dll`<br>
> 接口文档版本：v2（`GetScreenshot` 返回 Base64 PNG，不再返回临时文件路径）<br>
> 配套文件：`spy.dll`、`spy_debug.dll`、`DISCLAIMER.md`、`.license_accepted.flag`
> 适用对象：`weizhu-robot-client` 及其他本机调用方

## 1. 总体结构

客户端进程使用 Koffi 加载 `sdk.dll`。`sdk.dll` 负责启动或定位微信、注入配套 DLL，并暴露登录状态判断和登录窗口截图接口。

- `sdk.dll`：由客户端直接加载，导出本文件列出的 C ABI。
- `spy.dll` / `spy_debug.dll`：由 `sdk.dll` 注入 `WeChat.exe`，客户端不要直接加载或注入。
- 本文件的 `WxGetLoginMode`、`WxClickLogin`、`GetScreenshot` 不需要新增 WCF protobuf 函数号。

当前支持的微信版本固定为 `3.9.12.51`。版本不匹配时，`WxInitSDK` 会失败，登录模式接口返回 `WX_LOGIN_MODE_UNSUPPORTED_VERSION`。

## 2. 通用调用约定

- ABI：Windows x64，`extern "C"`，不使用 C++ 对象或 `std::string` 跨 DLL 边界。
- 字符串：`const char*` 使用 UTF-8；指针所有权和有效期按各接口说明执行。
- `WxInitSDK` / `WxDestroySDK` 应在客户端生命周期中成对调用，不得并发初始化或销毁。
- `WxGetLoginMode`、`WxClickLogin` 和 `GetScreenshot` 在 DLL 内串行保护。
- `WxGetLoginMode` 只返回模式枚举，不返回账号名称、头像、登录凭据或二维码内容。
- `WxClickLogin` 只返回点击动作是否成功投递，不表示登录已经完成。调用方必须继续轮询 `WxGetLoginMode`。
- 客户端与微信应处于同一 Windows 用户会话，并具有相同完整性级别；否则注入、跨进程 MSAA 或窗口消息可能失败。

## 3. 导出函数

### 3.1 `WxInitSDK(bool debug, int port)`

```cpp
__declspec(dllexport) int WxInitSDK(bool debug, int port);
```

功能：

1. 检查免责声明标志；若 `.license_accepted.flag` 不存在，则读取同目录 `DISCLAIMER.md` 并显示确认窗口。
2. 查找或启动 `WeChat.exe`。
3. 向微信进程注入 `debug == false ? spy.dll : spy_debug.dll`。
4. 调用注入 DLL 的 `InitSpy(port)`，启动本地 WCF RPC。

参数：

- `debug`：`false` 使用 `spy.dll`；`true` 使用 `spy_debug.dll`。生产环境应使用 `false`。
- `port`：WCF 命令端口。消息推送使用 `port + 1`，因此建议范围 `1..65534`。客户端默认使用 `12345`，推送端口为 `12346`。

返回值：

| 返回值 | 含义 |
|---:|---|
| `0` | 初始化成功 |
| 正数 Windows 错误码 | 找不到或启动微信失败；`ERROR_FILE_NOT_FOUND` 也可能表示配套 DLL 缺失 |
| `-1` | 打开微信进程或注入失败 |
| `-2` | `spy.dll` 不接受当前微信版本或未找到 `WeChatWin.dll` |
| `-3` | 远程调用 `InitSpy` 失败 |

说明：`WxInitSDK` 当前是同步调用；初始化过程中包含约 2 秒的微信启动等待。
客户端安装包应随 `sdk.dll` 一起部署 `.license_accepted.flag` 和 `DISCLAIMER.md`；若标志缺失且用户拒绝声明，当前实现会调用 `exit(-1)` 终止调用进程。

### 3.2 `WxDestroySDK()`

```cpp
__declspec(dllexport) int WxDestroySDK();
```

功能：

1. 清理登录模式判定中的临时点击状态。
2. 调用 `spy.dll!CleanupSpy` 停止本地 RPC。
3. 卸载注入的 `spy.dll`。

返回值：

| 返回值 | 含义 |
|---:|---|
| `0` | 清理并卸载成功 |
| `1` | 当前没有已注入的 SDK |
| `-1` | 调用 `CleanupSpy` 失败 |
| `-2` | 从微信进程卸载 DLL 失败 |

### 3.3 `WxGetLoginMode()`

```cpp
__declspec(dllexport) int WxGetLoginMode();
```

功能：只读判断当前登录状态，不读取或返回账号、二维码和本机敏感信息。应在 `WxInitSDK` 成功后调用。

返回常量：

| 常量 | 值 | 含义 |
|---|---:|---|
| `WX_LOGIN_MODE_UNSUPPORTED_VERSION` | `-1` | 已初始化，但当前微信不是支持的 `3.9.12.51` |
| `WX_LOGIN_MODE_UNAVAILABLE` | `0` | SDK 未初始化、登录窗口未就绪、窗口最小化或 MSAA 无法读取 |
| `WX_LOGIN_MODE_QR_REQUIRED` | `1` | 当前只能扫码登录 |
| `WX_LOGIN_MODE_QUICK_LOGIN_AVAILABLE` | `2` | 当前显示历史账号，可点击“登录”或“进入微信” |
| `WX_LOGIN_MODE_LOGGING_IN` | `3` | 已由 `WxClickLogin` 投递点击，等待微信进入主窗口 |
| `WX_LOGIN_MODE_LOGGED_IN` | `4` | 已发现 `WeChatMainWndForPC` 主窗口 |

判定优先级：

1. 当前 PID 不存在：`UNAVAILABLE`。
2. 微信版本不受支持：`UNSUPPORTED_VERSION`。
3. 存在 `WeChatMainWndForPC`：`LOGGED_IN`。
4. 最近 12 秒内已经投递一键登录：`LOGGING_IN`。
5. 存在可见的 `WeChatLoginWndForPC`：
   - MSAA 中存在可用按钮“登录”“进入微信”“登录微信”或“进入登录”：`QUICK_LOGIN_AVAILABLE`；
   - MSAA 中存在“扫码登录”“二维码登录”文本或“二维码”按钮：`QR_REQUIRED`；
   - 其他情况：`UNAVAILABLE`。

登录页 MSAA 判定只使用控件角色、名称和状态，不读取二维码内容。

### 3.4 `WxClickLogin()`

```cpp
__declspec(dllexport) int WxClickLogin();
```

功能：在历史账号页面点击一次“登录”或“进入微信”按钮。

实现流程：

1. 使用 `AccessibleObjectFromWindow(hwnd, OBJID_CLIENT, IID_IAccessible)` 获取 MSAA 树。
2. 查找角色为 `ROLE_SYSTEM_PUSHBUTTON`、名称匹配且未处于 Unavailable/Invisible/Offscreen 的按钮。
3. 调用 `accLocation` 取得按钮的物理屏幕矩形。
4. 在 Per-Monitor DPI-Aware 线程上下文中转换成微信登录窗口的客户区坐标。
5. 向 `WeChatLoginWndForPC` 发送标准 `WM_MOUSEMOVE`、`WM_LBUTTONDOWN`、`WM_LBUTTONUP`。
6. 成功后进入 12 秒 `LOGGING_IN` 状态，等待调用方轮询 `WxGetLoginMode`。

当前实现不使用以下方式：

- 不使用 UIAutomation。微信 3.9.12.51 的 UIA 树只暴露根节点和 `popupshadow`。
- 不使用固定坐标；坐标来自 MSAA `accLocation`。
- 不调用 `IAccessible::accDoDefaultAction`；实测该接口不会触发 DuiLib 按钮。
- 不调用微信内部 `LoginWnd::OnLoginBtnClick` / `DoPushLoginUrl`，不依赖内部偏移。

返回值：

| 常量 | 值 | 含义 |
|---|---:|---|
| `WX_LOGIN_ACTION_FAILED` | `-2` | 已找到按钮，但坐标转换或窗口消息投递失败 |
| `WX_LOGIN_ACTION_UNSUPPORTED_VERSION` | `-1` | 微信版本不支持 |
| `WX_LOGIN_ACTION_OK` | `0` | 点击已成功投递；不代表已经登录 |
| `WX_LOGIN_ACTION_ALREADY_LOGGED_IN` | `1` | 已经发现微信主窗口 |
| `WX_LOGIN_ACTION_NOT_AVAILABLE` | `2` | 当前是二维码页或没有可用的一键登录按钮 |
| `WX_LOGIN_ACTION_BUSY` | `3` | 12 秒等待窗口内已触发过一键登录 |
| `WX_LOGIN_ACTION_WINDOW_NOT_FOUND` | `4` | 未找到可见的登录窗口，或登录窗口已最小化 |

说明：`WX_LOGIN_ACTION_OK` 是异步触发结果。调用方应以 `WxGetLoginMode()` 最终返回 `WX_LOGIN_MODE_LOGGED_IN` 作为登录完成依据。

### 3.5 `GetScreenshot()`

```cpp
__declspec(dllexport) const char* GetScreenshot();
```

功能：捕获当前受管微信进程的 `WeChatLoginWndForPC` 客户区，在内存中编码为 PNG，再返回 Base64 字符串。接口不创建临时文件，不依赖外部可写目录。

返回格式：

- 成功：返回纯 Base64 字符串，解码后的字节为 PNG 图片；不带 `data:image/png;base64,` 前缀。
- 图片格式：PNG。
- 失败：返回空字符串 `""`。
- 仅捕获登录窗口；已登录后没有登录窗口时返回空字符串。

生命周期：

- 返回字符串由 DLL 持有，仅在当前线程下一次调用 `GetScreenshot()` 前有效。调用方应立即复制字符串。
- 每次调用都会重新捕获并返回新的 Base64 字符串，不需要调用方清理文件或缓存。
- Base64 编码会使字符串体积约为 PNG 原始字节的 4/3；调用方应避免在 UI 渲染线程执行，也不要把字符串写入日志。

适用场景：

- 推荐只在 `WxGetLoginMode() == WX_LOGIN_MODE_QR_REQUIRED` 时调用。
- Base64 只是编码，不是加密。返回内容可能包含登录二维码，二维码属于登录凭据，不应写入日志，也不应发给与登录流程无关的服务器或人员。

## 4. 建议客户端流程

```text
WxInitSDK(false, 12345)
        |
        v
轮询 WxGetLoginMode()
        |
        +-- LOGGED_IN
        |      完成
        |
        +-- QUICK_LOGIN_AVAILABLE
        |      若本地策略允许自动登录：
        |      WxClickLogin()
        |        OK -> 轮询，等待 LOGGED_IN
        |        BUSY -> 继续等待
        |        NOT_AVAILABLE / FAILED -> 回退二维码流程
        |
        +-- QR_REQUIRED
        |      GetScreenshot()
        |        非空 -> Base64 解码为 PNG 并展示二维码
        |        空   -> 稍后重试
        |
        +-- LOGGING_IN
        |      继续轮询 WxGetLoginMode()
        |
        +-- UNAVAILABLE
        |      稍后重试；检查登录窗口是否存在
        |
        +-- UNSUPPORTED_VERSION
               停止重试并提示版本不匹配
```

建议：

- 登录模式轮询间隔为 `300..1000 ms`。
- 点击后最多等待 `15..20 秒`，再判定超时并回退二维码。
- 不要连续调用 `WxClickLogin`。DLL 已提供 12 秒单飞保护，重复调用返回 `WX_LOGIN_ACTION_BUSY`。
- 二维码图片仅在本地解码或展示。若业务要求上传到服务器，应由独立且受控的登录流程处理，并遵循最小化与访问控制要求。

## 5. `weizhu-robot-client` 的 Koffi 映射

```ts
import koffi from 'koffi';

const sdk = koffi.load('resources/x64/sdk.dll');

const WxInitSDK = sdk.func('int WxInitSDK(bool debug, int port)');
const WxDestroySDK = sdk.func('int WxDestroySDK()');
const WxGetLoginMode = sdk.func('int WxGetLoginMode()');
const WxClickLogin = sdk.func('int WxClickLogin()');
const GetScreenshot = sdk.func('const char* GetScreenshot()');
```

常量建议直接使用文档表格中的整数，或在客户端定义同名枚举常量。不要依赖字符串返回值判断登录模式。

## 6. 线程、超时和并发

- `WxGetLoginMode` 不点击界面，但会读取 MSAA 树；可能受微信 UI 阻塞影响。
- `WxClickLogin` 最多执行三次 `SendMessageTimeout`，单次超时 1500 ms；调用方仍应避免在渲染线程执行。
- `GetScreenshot` 会创建 DIB、调用 `PrintWindow`，并在内存中完成 PNG 编码和 Base64 转换，建议在主进程异步任务或工作线程调用。
- DLL 内部串行保护这些调用，但客户端仍应为登录流程维护单一状态机，避免轮询、点击和截图并发进入不同阶段。

## 7. 隐私和安全边界

- `WxGetLoginMode` 不返回账号昵称、头像、wxid、手机号、登录 token 或二维码内容。
- `WxClickLogin` 只点击当前登录窗口中已经选中的历史账号，不选择、不切换账号。
- 若业务要求登录指定机器人账号，客户端应在登录后读取 `wxid` 并与预期机器人绑定关系比对；不匹配时不得继续业务。
- `GetScreenshot` 直接返回登录窗口截图的 Base64 内容。调用方应仅在本地展示或解码；若业务要求传输图片，应由独立且受控的登录流程处理，并按产品要求保护图片内容和传输链路。
- 不得把 `.license_accepted.flag`、DLL 调用日志中的 Token、二维码图片或账号信息写入远程日志。
- `spy.dll` 的本地 RPC 不应暴露给不可信主机；该登录接口本身不扩展任何远程调用能力。

## 8. 构建和部署

构建：

- Visual Studio：`SDK.vcxproj`，`Release|x64`。
- CMake：`sdk/CMakeLists.txt`。
- Windows 链接依赖：`gdiplus`、`user32`、`ole32`、`crypt32`、`oleacc`、`oleaut32`、`shlwapi`、`version`。

部署目录至少包含：

```text
sdk.dll
spy.dll
DISCLAIMER.md
.license_accepted.flag
```

调试构建使用 `spy_debug.dll`，不能与生产 `spy.dll` 混用。

## 9. 版本兼容规则

- 本文档对应客户端协议能力 `wechat.login` 的本地 DLL 实现，不改变 v1 控制协议本身。
- 当前只支持微信 `3.9.12.51`。新增微信版本前必须重新验证：
  - `WeChatLoginWndForPC` / `WeChatMainWndForPC` 类名；
  - MSAA 角色和“扫码登录”“二维码”“登录”“进入微信”节点；
  - DPI 与客户区坐标映射；
  - 登录窗口到主窗口的切换行为。
- 增加接口或修改返回语义时应提升 DLL 接口文档版本，并同步更新客户端类型定义。

## 10. 已完成的真实环境验证

在 Windows x64、微信 `3.9.12.51`、150% DPI 环境下验证：

- 扫码页：登录窗口识别与截图链路已在 Windows x64 环境验证；`GetScreenshot()` 返回的纯 Base64 PNG 已在打包客户端完成规范解码和二维码展示。`WxGetLoginMode()` 返回 `QR_REQUIRED`；`WxClickLogin()` 返回 `NOT_AVAILABLE`。
- 历史账号页：MSAA 可找到 `ROLE_SYSTEM_PUSHBUTTON` 名称“登录”，动态坐标点击后窗口从 `WeChatLoginWndForPC` 切换为 `WeChatMainWndForPC`。
- MSAA 的 `accDoDefaultAction` 不会实际触发 DuiLib 按钮，因此未采用。

以上验证未读取聊天内容、联系人列表或账号凭据。

## 11. 接口实现变更记录

### v2（2026-12-29）：`GetScreenshot()` 改为纯内存 Base64 PNG

- `GetScreenshot()` 的返回语义由“临时 BMP 文件路径”改为“PNG 图片的纯 Base64 字符串”。该变更为不兼容变更，旧调用方不能再将返回值作为本地文件路径读取。
- 捕获流程改为：`PrintWindow` 将登录窗口客户区渲染到内存 DIB，GDI+ 通过 `IStream` 在内存中编码 PNG，Crypt32 使用 `CRYPT_STRING_BASE64 | CRYPT_STRING_NOCRLF` 生成纯 Base64 字符串。
- 不再创建 `%TEMP%\wcf-login-qr-<pid>.bmp` 或 `.tmp` 文件；`WxDestroySDK()` 不再承担截图临时文件清理职责。
- 返回值继续使用 `const char*` C ABI，由 DLL 的 `thread_local std::string` 持有，仅在当前线程下一次调用 `GetScreenshot()` 前有效；失败时返回空字符串。
- 调用方需按 PNG 解码 Base64 结果。浏览器可直接拼接 `data:image/png;base64,<返回值>` 后用于图片展示。
- 构建依赖增加 `crypt32`；`Release|x64` 编译成功。内存编码测试生成有效 PNG 文件头，Base64 前缀为 `iVBORw0KGgo`。
- 已在 Windows x64、微信 `3.9.12.51`、150% DPI 的扫码页完成内存 PNG 返回、Base64 解码及客户端二维码展示验证。
