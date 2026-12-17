# 串口桥（WebSocket 桥）协议

> 只描述「客户端 ↔ 凑企鹅导程屏 App」之间的**桥**这一层（TCP 8899 + WebSocket）。
> 不涉及、也不定义任何串口/报站业务协议（巴士通、A5 5A 之类）：那部分是固件自己的事，
> 桥只负责把字节原样搬运。
>
> 注：文档里的 **nxbus** 指手机端的报站 App「**瑞希报站模拟器**」（nxbus）。

## 1. 拓扑

```
手机 / 网页客户端
    │  TCP :8899   WebSocket（文本控制帧 + 二进制数据帧）
    ▼
凑企鹅导程屏 App（LzSerialBridge）
    ▼
固件串口（PTY，由固件通过 LzPty 递过来）/ 可选 USB 串口
```

- 监听：**TCP 8899**。启动方式：菜单 →「串口桥（连手机）」→ 启动（或「启动并保持开启」）。
- 本机地址：面板里会列出 IPv4 地址（如 `192.168.x.x(wlan0)`）。
- 桥与 USB 串口**并存**：客户端不需要区分数据来自固件还是 USB。
- 没有鉴权、没有 TLS。**仅在可信局域网内使用**。

## 2. 握手

标准 RFC 6455：

```
GET / HTTP/1.1
Host: <app-ip>:8899
Upgrade: websocket
Connection: Upgrade
Sec-WebSocket-Key: <16 字节随机 base64>
Sec-WebSocket-Version: 13
```

应答：

```
HTTP/1.1 101 Switching Protocols
Upgrade: websocket
Connection: Upgrade
Sec-WebSocket-Accept: <base64(SHA1(key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"))>
```

握手完成后，**服务端立刻发一条文本帧**：

```json
{"type":"hello","app":"nxbus-usbserial","usb":true,"clients":1,"toFirmware":4928}
```

| 字段 | 含义 |
|---|---|
| `app` | 固定 `nxbus-usbserial`（与 nxbus Android 端 UsbBridgeService 对齐；nxbus 即**瑞希报站模拟器**） |
| `usb` | 固定 `true` |
| `clients` | 当前在线客户端数 |
| `toFirmware` | 累计写入固件的字节数 |

## 3. HTTP 探活

**不是** WebSocket 的普通 HTTP 请求（任意路径，例如 `GET /health`）会返回 200 + JSON：

```json
{"ok":true,"app":"nxbus-usbserial","serial_exists":true,"serial":"fakeA","line":"","firmwareSerial":"fakeA","clients":0,"toFirmware":4928}
```

| 字段 | 含义 |
|---|---|
| `ok` | 桥在运行（能应答即 true） |
| `serial_exists` | 固件串口（PTY/文件）是否存在 |
| `serial` / `firmwareSerial` | 串口名（如 `fakeA`） |
| `line` | 线路名（本 App 不跟踪线路，恒为空串） |
| `clients` | 在线客户端数 |
| `toFirmware` | 累计写入固件的字节数 |

响应头带 `Access-Control-Allow-Origin: *`，方便网页端跨域探测。

## 4. 帧类型

桥只处理 4 种操作码：文本（0x1）、二进制（0x2）、关闭（0x8）、ping（0x9）。

### 4.1 客户端 → 桥

| 帧类型 | 语义 | 桥的处理 |
|---|---|---|
| **二进制（0x2）** | 原始串口字节（**不透明**，桥不解析内容） | 写进固件串口（PTY），成功后回文本 `{"type":"ack","bytes":N}`；失败回 `{"type":"error","error":"写固件串口失败"}` |
| **文本（0x1）** | 控制指令（JSON） | 目前只认一种：文本里包含 `"state"` 时回状态；其余内容**忽略**（保持兼容） |
| **关闭（0x8）** | 断开 | 结束连接 |
| **ping（0x9）** | 心跳 | 回 pong（0xA，负载原样） |

文本帧 `"state"` 查询的应答：

```json
{"type":"state","clients":1,"toFirmware":4928}
```

### 4.2 桥 → 客户端（主动推送）

| 帧类型 | 何时发送 |
|---|---|
| **二进制（0x2）** | 固件串口读到的字节 **广播**给所有在线客户端；USB 串口收到的字节同样广播 |
| **文本（0x1）** | 握手后的 `hello`；对 `state` 查询的 `state`；对二进制帧的 `ack` / `error` |

### 4.3 写固件的方式（服务端行为）

- 客户端发的二进制帧会原样写进固件串口。固件有多个串口时（双屏），**388 只写报站口**，
  其余固件往每一路都写。
- 多个客户端同时发帧：服务端**串行写**，广播时同步发送，保证帧不被切碎。

## 5. 限制与约束

- 单帧负载上限：**4 MB**（超过则断开连接）。
- 多客户端：可以同时连多个，都会收到广播。
- 桥只负责字节搬运；报站数据怎么组帧、校验、多久发一次，是上游客户端和固件之间的事。
- 桥不保存历史数据；新连上的客户端只能收到**之后**产生的广播。
- 没有加密与认证：不要在公网暴露 8899。

## 6. 参考实现

代码：`src/com/lz/lzscreen/LzSerialBridge.java`。

- 握手/帧解析：`handleClient()`、`WsClient.readFrame()`
- 写固件：`writeToFirmware()`；读固件：`ptyReadLoop()`
- 广播：`broadcastBinary()` / `broadcastText()`
- 探活：`handleClient()` 中非 WebSocket 分支

## 7. 快速自测

```bash
# 1) 探活（把 IP 换成 App 面板里显示的地址）
curl -s http://192.168.x.x:8899/health

# 2) WebSocket 握手 + 发一帧二进制
#    （任意 WebSocket 客户端均可，例如 wscat）
wscat -c ws://192.168.x.x:8899
#   先应看到 hello 文本帧；随后发送任意二进制内容，应收到 ack。
```
