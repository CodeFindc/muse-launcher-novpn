# 上传通道交接笔记（网页通道 + 原生 Noise 通道）

## 0. 项目目标

在 `muse-launcher-novpn` 里同时保留两条上传通道：

1. **网页通道**：文件选择后进入页面已有的 Noise RPC 上传逻辑（`fs.write` 分块、暂存、重命名）。
2. **原生第二通道**：主界面/文件管理器的 `⚡ 原生` 按钮直接建立 `wss /v1/noise`、完成 Noise XX 握手，在 Noise 隧道里发 HTTP-over-Noise 请求，走 `/fs/upload` multipart 上传。

原生失败时回退网页通道；网页通道必须保持可用。

## 1. 当前状态（以最新提交为准）

- 最新提交：`827150d`（`fix: Noise handshake payload 0a20+nonce, WS path /v1/noise, detailed failure class/stage`）
- CI：`Build APK` 已通过，run `50384261343`
- 网页通道：现场日志已确认可用（`WEB_INJECT injected 1 files`）。
- 原生 Noise 通道：代码已补齐协议、路径和首帧 payload，**待真机用最新构建再测**。
- 最新真机日志（旧构建）显示 `Noise WebSocket 失败: null`；已针对两个明确原因修复：
  1. 首帧 payload 必须是 protobuf `0a 20` + 32 字节随机 nonce（旧版用了随机 34 字节）；
  2. Noise WebSocket 地址固定为 `wss://hatch.metaaivm.com/v1/noise`，不能把 base 里的密钥路径拼进 WS URL。

> 交接时请先安装最新 CI 构建，再用 `⚡ 原生` 测试；不要只看旧版日志下结论。

## 2. 已确认的协议（按层拆开）

### 2.1 地址和入口

- 页面实际 Noise WebSocket：
  `wss://hatch.metaaivm.com/v1/noise?vm_id=<vm_id>&auth_token=<token>&notary_token=<token>&app_id=hatch-web&app_version=2&request_id=<uuid>`
- `vm_id` 来自 `<vm_id>.metaaivm.com` 或页面 URL 的 `vm_id=`。
- 捕获到的 HTTP base 可能是 `https://hatch.metaaivm.com/<路径令牌>=`；这个路径令牌**不属于 Noise WS**，也不拼进 Noise 内的请求路径。
- Noise 内的 HTTP 路径：
  - `POST /fs/list`，JSON body
  - `POST /fs/upload`，multipart body（`path`、`create_parent`、`overwrite`、`file`）
- 页面 Noise 路由（`fs.list` / `fs.write`）使用 service=`daemon`（枚举值 0）。

### 2.2 Noise 握手

套件：`Noise_XX_25519_AESGCM_SHA256`，空 prologue；协议名零填充到 32 字节后 `MixHash(empty)`。

实测消息长度：

| 消息 | 方向 | 长度 | 内容 |
|---|---|---|---|
| message 1 | client → server | 66 | 32 字节客户端临时公钥 + 34 字节 payload |
| message 2 | server → client | 166（现场样本） | 服务端临时公钥 + 加密的服务端静态公钥 + 加密的 attestation payload |
| message 3 | client → server | 64 | 加密的客户端静态公钥（48）+ 空 payload 的 GCM 结果（16） |

message 1 payload 已从网页首帧解出，固定结构：

```text
0a 20 <32 字节随机 nonce>
```

即 protobuf `field 1, bytes(32)`。代码里在 `NativeNoiseClient.connect()` 生成。

关键顺序（`NoiseXX.java`）：

1. `writeMessage1`：生成客户端临时密钥；`MixHash(e.pub)`；payload 明文参与 `MixHash`。
2. `readMessage2`：保存服务端**临时公钥**和**静态公钥**；依次 `ee`、`es` 两次 `MixKey`。
3. `writeMessage3`：先加密客户端静态公钥；`MixKey` 用的是 `DH(客户端静态私钥, 服务端临时公钥)`（`se`），随后加密空 payload。
4. `split`：HKDF 得到发送/接收两个 `CipherState`；发送用第一段、接收用第二段。

AES-GCM 细节：
- 12 字节 nonce：前 4 字节 0，高 32 位放在字节 4..7，低 32 位放在字节 8..11，均大端。
- 握手阶段 AAD = 当前 `h`；传输阶段 AAD = 空。
- HKDF：HMAC-SHA256(ck, input) 得临时密钥；再 HMAC(临时, `01`) 和 HMAC(临时, `out1 || 02`) 两段输出。

> 常见坑：message 3 的 `se` 必须用**服务端临时公钥**，不能用服务端静态公钥；该问题已修复。

### 2.3 Noise 传输帧（WS 二进制帧内层）

每个 WS 二进制消息：

```text
AES-GCM(send_key, nonce, AAD=空, NoiseTransportFrame protobuf)
```

`NoiseTransportFrame`：

| 字段 | 编号 | 类型 | 说明 |
|---|---|---|---|
| `chunk_id` | 1 | int64 | 一次逻辑消息的所有分片共用 |
| `chunk_index` | 2 | uint32 | 从 0 开始 |
| `total_chunks` | 3 | uint32 | 1..256 |
| `payload` | 4 | bytes | 每片最大 65489 字节 |

发送时先序列化完整的 `ServiceRequest`，再按 65489 字节切分。

### 2.4 请求/响应信封

请求（客户端 → 服务端）：

```text
NoiseTransportFrame.payload = ServiceRequest {
  service: 1 (enum; daemon=0),
  payload: 2 (bytes) = ServiceFrame
}
```

服务端回包（服务端 → 客户端）是 **ServiceResponse**，不是 ServiceRequest：

```text
NoiseTransportFrame.payload = ServiceResponse {
  payload: 1 (bytes) = ServiceFrame
}
```

`ServiceFrame`：

| 字段 | 编号 | 类型 |
|---|---|---|
| `stream_id` | 1 | int64 |
| `request` | 2 | ApplicationRequest（oneof） |
| `response` | 3 | ApplicationResponse（oneof） |
| `body_chunk` | 4 | BodyChunk（oneof） |
| `reset` | 5 | Reset（oneof） |

`ApplicationRequest`：

| 字段 | 编号 | 类型 |
|---|---|---|
| `verb` | 1 | string |
| `path` | 2 | string |
| `headers` | 3 | repeated Header{key=1,value=2} |
| `body` | 4 | bytes |
| `end_body` | 5 | bool |

`ApplicationResponse`：`status=1`、`headers=2`、`body=3`、`end_body=4`。
`BodyChunk`：`data=1`、`end_body=2`。

普通请求：`ApplicationRequest.body` 放完整 JSON，`end_body=true`。
大文件上传：先发 `ApplicationRequest`（body 空、`end_body=false`），再连续发 `ServiceFrame.body_chunk`，最后一块 `end_body=true`。

### 2.5 网页上传器行为（作对照）

网页上传模块在 `reference/web-uploader.js`：

- 走 `fs.write` RPC：
  - 每块 `data_base64` 最大 524288 字节（即 512 KiB 原始数据）；
  - 首块 `overwrite:true, create_parent:true`，后续 `append:true`；
  - 多块时先写 `.upload-<uuid>.part`，再 `fs.rename`；
  - 零字节文件有单独的空写入处理。

原生通道没有复用 `fs.write`，而是走同一 Noise 隧道内的 `/fs/upload` multipart；服务端回包字段和错误码以 `ApplicationResponse.status/body` 为准。

## 3. 代码地图

| 文件 | 作用 |
|---|---|
| `app/src/main/java/com/seekstars/muselauncher/NoiseXX.java` | Noise XX 握手、HKDF/HMAC/SHA-256、AES-GCM、`CipherState`、`split` |
| `app/src/main/java/com/seekstars/muselauncher/NativeNoiseClient.java` | WS 连接、首帧 payload、握手状态机、`ServiceRequest/ServiceResponse`、NoiseFrame 分片、`/fs/list` 普通请求、`/fs/upload` 流式 multipart、错误阶段标记 |
| `app/src/main/java/com/seekstars/muselauncher/HatchNativeChannel.java` | 主界面/文件管理器使用的原生通道封装；`listDirectory`、`uploadFile`；失败信息带 `vm_id/notary/auth` |
| `app/src/main/java/com/seekstars/muselauncher/JarvisSessionStore.java` | 捕获 base、VM 主机/`vm_id`、`auth_token`、`notary_token`；页面桥接与诊断（`NOISE_STACK`、`NOISE_RES`、`NOISE_FRAME`） |
| `app/src/main/java/com/seekstars/muselauncher/MainActivity.java` | `openNativeChatUpload`、`openNativeFilesUpload`、原生选择与回退网页通道 |
| `app/src/main/java/com/seekstars/muselauncher/FileManagerActivity.java` | 文件管理器原生上传/目录刷新；`NATIVE_UP_OK/ERR`、`NATIVE_FS_LIST_OK/ERR` |
| `app/build.gradle` | OkHttp 4.12.0、BouncyCastle `bcprov-jdk18on:1.78.1` |

Native 通道调用链：

```text
MainActivity / FileManagerActivity
  -> HatchNativeChannel
    -> NativeNoiseClient.connect()
       -> wss /v1/noise  (Noise XX 握手)
    -> NativeNoiseClient.request("/fs/list", JSON)
    -> NativeNoiseClient.uploadMultipart("/fs/upload", file)
       -> ServiceRequest(ServiceFrame(ApplicationRequest))
       -> ServiceFrame(body_chunk...) 
       -> 读取 ServiceResponse(ServiceFrame(ApplicationResponse/BodyChunk))
```

网页通道调用链（保持不动）：

```text
⚡ 上传文件 / 📎 添加附件
  -> 原生文件选择器
  -> injectFilesToWebPage()
  -> 页面隐藏 input[type=file] / Blob File
  -> 网页 Noise RPC fs.write
```

## 4. 研究资料位置

### 4.1 已放入当前项目的固定目录

`docs/upload-channel-handover/reference/`

| 项目内文件 | 原临时位置 | 内容 |
|---|---|---|
| `web-noise-core.js` | `/tmp/noisejs/0dcbah224elen.js` | Noise XX、Noise 传输、protobuf 定义、请求构造 |
| `web-noise-router.js` | `/tmp/noisejs/1y6bwm958emkj.js` | Noise 连接编排、地址解析 |
| `web-uploader.js` | `/tmp/uploader.js` | 网页 `fs.write` 分块上传逻辑 |
| `noise_handshake_responder.py` | `/tmp/noise_responder2.py` | 独立 Noise responder，本地验证握手 |
| `NoiseTestMain.java` | `/tmp/NoiseTestMain.java` | 本地握手测试入口 |

### 4.2 仅在本机临时目录的资料（交接前可忽略，固定目录已有核心副本）

- `/tmp/muse_init/`、`/tmp/muse_chunks2/`、`/tmp/muse_chunks3/`、`/tmp/muse_all/`：页面脚本 chunks 记录
- `/tmp/muse_apk/base.apk`：客户端安装包基础文件
- `/tmp/apklibs/lib/arm64-v8a/`：客户端原生库（用于确认协议名 `Noise_XX_25519_AESGCM_SHA256`）
- `/tmp/smali*`：客户端代码片段目录
- `/tmp/jlibs/`：本地编译/测试 jar（OkHttp、Okio、Kotlin、BouncyCastle、json、junit）
- `/tmp/jbuild4/`：本地编译输出
- `/tmp/test_inject.js`、`/tmp/test_probe.js`、`/tmp/test_noise.js`：JS 逻辑自检
- `/tmp/auto.js`：页面桥接脚本的拼接文本

> `/tmp` 会随环境重置丢失；交接以项目内 `docs/upload-channel-handover/reference/` 和代码为准。

## 5. 本地自检步骤

### 5.1 静态检查

```bash
cd /sdcard/Download/muse/muse-launcher-novpn
java -cp /tmp/jlibs/javaparser.jar:/tmp/jlibs ParseCheck \
  app/src/main/java/com/seekstars/muselauncher/NoiseXX.java \
  app/src/main/java/com/seekstars/muselauncher/NativeNoiseClient.java \
  app/src/main/java/com/seekstars/muselauncher/HatchNativeChannel.java \
  app/src/main/java/com/seekstars/muselauncher/JarvisSessionStore.java
```

### 5.2 Noise 握手自检（不依赖真实令牌）

需要 `NoiseTestMain.java` 和 `bcprov-jdk18on-1.78.1.jar`：

```bash
# 准备 BouncyCastle jar（项目依赖已声明：bcprov-jdk18on:1.78.1）
mkdir -p build/noise-handshake-test
export BCPROV_JAR=/path/to/bcprov-jdk18on-1.78.1.jar

# 1) 编译客户端握手类
javac --release 17 -cp "$BCPROV_JAR" -d build/noise-handshake-test \
  app/src/main/java/com/seekstars/muselauncher/NoiseXX.java \
  docs/upload-channel-handover/reference/NoiseTestMain.java

# 2) 运行 responder；脚本会启动 Java 客户端并完成 XX 握手
NOISE_TEST_BUILD=build/noise-handshake-test \
python3 docs/upload-channel-handover/reference/noise_handshake_responder.py
```

期望结果：`m1 len 66`、`m3 len 64`、`msg3 payload b''`、`split ok`、`responder OK`。

> 该 responder 只验证握手/密钥顺序，不验证真实服务端令牌和 transport 业务回包。

## 6. 真机验证步骤

1. 从最新 `Build APK` run 下载并安装构建（当前 `50384261343`，提交 `827150d`）。
2. 打开页面，等待 `VM_ID`、`CAPTURED`、`WS_OPEN` 出现（确保 `auth_token`、`notary_token` 已捕获）。
3. 在对话里点 `⚡ 原生`，或在文件管理器里选文件上传。
4. 观察轨迹顺序：
   - `NATIVE_UP_START`（或原生列表请求）
   - 成功：`NATIVE_UP_OK`
   - 失败：`NATIVE_UP_ERR`，紧接着 `NATIVE_UP_FALLBACK` 并出现 `WEB_INJECT`
5. 页面会周期性建立自己的 Noise 连接；只要页面还在用，网页通道始终可作为兜底。

## 7. 失败时的定位表

新版错误格式已包含阶段、异常类、HTTP 状态：

```text
Noise WebSocket 失败 [wait-open] java.net.ProtocolException: Expected HTTP 101 response but was '502 Bad Gateway' http=502
Noise 通道失败 [read-msg2(len=166)] ... 
Noise 通道失败 [request] ...
```

按阶段处理：

| 现象 | 优先检查 |
|---|---|
| `[wait-open]` + `http=401/403/502` | 令牌是否捕获、是否过期；`WS_OPEN` 里的 URL；`vm_id` 是否正确；`notary_token` 是否为空或已失效 |
| `[wait-open]` 超时 | 网络/代理/容器路由；OkHttp 是否和页面走同一网络出口 |
| `[read-msg2(len=N)]`，`N` 很小或 `AEADBadTagException` | 首帧 payload 是否为 `0a 20 + 32 随机`；对照网页 `NOISE_FRAME out len=66 head=` 的前两字节 |
| `[read-msg2]` 通过但 `[wait-msg2]` 超时 | 服务端是否回 message 2；核对 `Origin/User-Agent`、URL 参数 |
| `[request]` 超时 | 服务端是否接受 `ServiceRequest`；`ApplicationResponse` 是否到达；服务是否应为 `daemon(0)` |
| 回包解析报错 | 服务端回包必须是 `ServiceResponse{payload=1}`，不是 `ServiceRequest` |
| `/fs/upload` 业务失败 | 看 `ApplicationResponse.status` 与响应 body 片段；核对 multipart 字段顺序/名称、目标路径 |
| 原生列表失败但网页上传仍成功 | 原生列表不是网页通道的前置条件；先排查原生上传，网页兜底可继续工作 |

### 7.1 下一步建议（按优先级）

1. **真机验证 `827150d`**：确认 `[send-msg1] → [read-msg2] → [write-msg3] → handshake-ok` 是否走通。
2. 若卡在令牌/notary：
   - 在页面中捕获最新一次 Noise URL 的 `auth_token`、`notary_token`；
   - 必要时由页面侧按需刷新 `notary_token` 后再给原生通道使用；
   - 不要在日志里输出完整令牌（当前只打印 `auth=yes/no`、`notary=yes/no`）。
3. 若握手通过但请求失败：
   - 对照 `reference/web-noise-core.js` 的 `decryptFrame` / `#V` 检查字段（尤其 `ServiceResponse` 与 `ServiceFrame`）；
   - 浏览器 `NOISE_FRAME` 的 out/in 长度可作为对照。
4. 性能优化：
   - `NativeNoiseClient` 目前每次请求独立握手；稳定后可改为连接复用；
   - `FileManagerActivity.refreshDirectory()` 目前先尝试原生 Noise 列表；若握手耗时明显，改成网页列表优先或加成功缓存；
   - 保持网页通道不回归。

## 8. 交接注意事项

- 不要把完整 `auth_token`、`notary_token`、`VM_JWT` 写入日志、截图或提交记录；诊断只保留状态标记和长度/前缀。
- `JarvisSessionStore` 会把捕获的 `notary_token`、`noise_token` 写入本机 SharedPreferences；交接时如涉及共享设备，注意清理账号数据。
- 文档和提交记录中统一使用“协议研究 / 客户端资源资料 / 页面桥接”等中性措辞。
