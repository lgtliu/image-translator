# API Key 开放接口文档

> 适用版本：image-translator v1（Spring Boot 4.2）
> 开放接口前缀：`/api/open/v1`　管理接口前缀：`/api/admin/keys`
> 本文档面向两类读者：**第三方集成方**（用 API Key 调用翻译接口）与**服务管理员**（创建/吊销 Key、查日志）。

---

## 1. 能力总览

| 能力 | 说明 |
|---|---|
| 密钥生成 | 管理接口创建，返回 `ikt_` 前缀的高强度随机密钥（256 bit），**明文仅返回一次** |
| 密钥查看 | 管理接口只返回打码形式（`ikt_Ab3dEf...Xy90`），无法回取明文 |
| 密钥吊销 | 不可逆，吊销后所有调用立即返回 401，记录保留供审计 |
| 调用方绑定 | 每个 Key 绑定 `appName`（所属应用，必填）与 `callerId`（调用方/环境标识，可选） |
| 调用权限 | Key 携带权限范围（scope），当前支持 `translate`；无权限返回 403 |
| 配额限制 | 每个 Key 可设每日调用次数（`dailyQuota`，-1 为不限量）；超出返回 429；重启不清零 |
| 调用日志 | 每次调用（含失败）记录时间、Key、应用、路径、状态码、耗时、来源 IP；内存保留最近 2 万条，同时按天落盘 JSONL 文件供离线审计 |
| 密钥安全存储 | 落盘内容只有密钥的 SHA-256 哈希，数据文件泄露也无法还原密钥；明文不写日志、不下发前端 |

---

## 2. 鉴权方式（第三方调用方必读）

### 2.1 获取密钥

联系服务管理员，提供以下信息，管理员通过管理接口创建后**一次性**发放明文密钥：

- `appName`：你的应用名称（必填）
- `callerId`：调用方/环境标识（选填，如 `teamA-prod`）
- 所需每日配额

### 2.2 携带密钥

开放接口的**每个请求**必须携带密钥，支持两种写法（推荐前者）：

```
X-API-Key: ikt_A1b2C3d4E5f6G7h8I9j0K1l2M3n4O5p6Q7r8S9t0Uv0
```

或标准头：

```
Authorization: Bearer ikt_A1b2C3d4E5f6G7h8I9j0K1l2M3n4O5p6Q7r8S9t0Uv0
```

### 2.3 密钥安全要求

- 密钥等同于账号凭据：保存在服务端环境变量 / 密钥管理设施（Vault、KMS）中，**禁止**写进前端代码、移动端安装包、公开仓库或日志。
- 疑似泄露立即通知管理员吊销并换发新 Key。
- 所有开放接口必须经 HTTPS 调用（生产部署由 Nginx 终结 TLS）。

### 2.4 鉴权错误码

| 状态码 | 场景 | 响应体示例 |
|---|---|---|
| 401 | 未携带密钥 / 密钥错误 / 已吊销 | `{"error": "API Key 无效或已被吊销"}` |
| 403 | 密钥无 `translate` 权限 | `{"error": "该 Key 不具备 translate 调用权限，请联系管理员"}` |
| 429 | 超出每日配额 | `{"error": "已超出每日调用配额（100 次/日）..."}` |
| 503 | 开放接口被关闭 | `{"error": "开放接口未启用（apikey.enabled=false）"}` |

---

## 3. 开放接口

### 3.1 图片翻译 `POST /api/open/v1/translate`

#### 请求参数

两种传图方式**二选一**（同时提供返回 400）：

| 参数 | 位置 | 必填 | 说明 |
|---|---|---|---|
| `image` | multipart 文件字段 | 二选一 | 图片文件（jpg/png/webp 等），≤ 10MB |
| `imageUrl` | form 字段或查询参数 | 二选一 | 公网可访问的图片 URL，服务端代下载（http/https，`Content-Type` 必须为 `image/*`，≤ 10MB，超时 15s） |
| `sourceLang` | 同上 | 否 | 源语言代码，默认 `auto`（自动检测），如 `en` / `ja` / `ko` |
| `targetLang` | 同上 | 否 | 目标语言代码，默认 `zh-CN`，支持 `en` / `ja` / `ko` / `fr` / `de` / `es` / `ru` |

#### 方式一：multipart 上传（curl 示例）

```bash
curl -X POST "https://<host>/api/open/v1/translate" \
  -H "X-API-Key: ikt_xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx" \
  -F "image=@/path/to/poster.jpg" \
  -F "sourceLang=auto" \
  -F "targetLang=zh-CN"
```

#### 方式二：图片 URL（application/x-www-form-urlencoded）

```bash
curl -X POST "https://<host>/api/open/v1/translate" \
  -H "X-API-Key: ikt_xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx" \
  -H "Content-Type: application/x-www-form-urlencoded" \
  --data-urlencode "imageUrl=https://cdn.example.com/poster.jpg" \
  --data-urlencode "targetLang=zh-CN"
```

#### 响应结构（HTTP 200）

```json
{
  "image": "/api/translate/r-8f3a91c2/image",
  "lines": [
    {
      "source": "LIMITED TIME OFFER",
      "translated": "限时特惠",
      "box": { "x": 120, "y": 88, "width": 300, "height": 42 }
    }
  ],
  "engine": "glm-4-flash",
  "sourceLang": "en",
  "targetLang": "zh-CN",
  "message": "翻译完成",
  "detectedLanguage": "English（英文）",
  "warnings": [],
  "needsReview": false,
  "timings": { "OCR": 812, "TRANSLATE": 930, "ERASE": 1104, "RENDER": 260 },
  "edit": null,
  "damage": { "damaged": false, "residuals": 0 }
}
```

| 字段 | 类型 | 说明 |
|---|---|---|
| `image` | string | 翻译后结果图的相对地址（PNG）。第三方需拼接主机名访问：`https://<host> + image`；结果图有过期时间（约 30 分钟），请及时下载 |
| `lines` | array | 逐行翻译明细：原文 `source`、译文 `translated`、在原图中的坐标框 `box` |
| `engine` | string | 实际使用的翻译引擎标识（云端模型或内置词典降级） |
| `sourceLang` / `targetLang` | string | 实际采用的语言；`auto` 时 `sourceLang` 为检测结果 |
| `detectedLanguage` | string | 自动检测出的可读语言名；非 auto 时为 `null` |
| `message` | string | 结果说明（如「未识别到文字」） |
| `warnings` | array | 需要关注的告警（如擦除复核提示），空数组表示无 |
| `needsReview` | bool | 是否建议人工复核 |
| `timings` | object | 各阶段耗时（毫秒） |
| `damage` | object | 擦除损伤自检报告 |

#### 配额响应头

每次成功响应附带（不限量 Key 为 `-1`）：

```
X-Quota-Limit: 100
X-Quota-Remaining: 97
```

#### 同步耗时提示

单张图翻译通常 3~15 秒（复杂照片背景可达分钟级），HTTP 客户端请把读超时设置为 **120 秒以上**。

### 3.2 配额自查 `GET /api/open/v1/quota`

```bash
curl "https://<host>/api/open/v1/quota" -H "X-API-Key: ikt_xxx"
```

```json
{
  "keyId": "a1b2c3d4",
  "appName": "商城App",
  "callerId": "teamA-prod",
  "dailyQuota": 100,
  "used": 3,
  "remaining": 97,
  "date": "2026-11-29"
}
```

---

## 4. 管理接口（管理员专用）

**鉴权**：请求头 `X-Admin-Token: <apikey.admin-token 配置值>`。此令牌与 API Key 是两套体系，**不可下发第三方**。未配置 `apikey.admin-token` 时管理接口整体禁用（503）。

### 4.1 创建 Key

```bash
curl -X POST "http://127.0.0.1:8080/api/admin/keys" \
  -H "X-Admin-Token: <管理令牌>" \
  -H "Content-Type: application/json" \
  -d '{
        "appName": "商城App",
        "callerId": "teamA-prod",
        "scopes": ["translate"],
        "dailyQuota": 200,
        "description": "首页海报翻译"
      }'
```

响应（`key` 为完整明文，**仅此一次**，请立即安全保存）：

```json
{
  "id": "a1b2c3d4",
  "key": "ikt_A1b2C3d4E5f6G7h8I9j0K1l2M3n4O5p6Q7r8S9t0Uv0",
  "maskedKey": "ikt_A1b2C3d...0Uv0",
  "appName": "商城App",
  "callerId": "teamA-prod",
  "scopes": ["translate"],
  "dailyQuota": 200,
  "createdAt": "2026-11-29T08:00:00Z"
}
```

### 4.2 其他管理操作

| 操作 | 方法与路径 | 说明 |
|---|---|---|
| 列出全部 Key | `GET /api/admin/keys` | 打码形式，含当日用量/余量/最近使用 |
| Key 详情 | `GET /api/admin/keys/{id}` | 同上 |
| 吊销 Key | `POST /api/admin/keys/{id}/revoke` | 不可逆，立即生效 |
| 该 Key 的调用日志 | `GET /api/admin/keys/{id}/logs?limit=100` | 按时间倒序 |
| 全局调用日志 | `GET /api/admin/keys/logs?limit=100` | 全部 Key 的审计视角 |

### 4.3 调用日志结构

```json
{
  "ts": "2026-11-29T08:30:12.345Z",
  "keyId": "a1b2c3d4",
  "appName": "商城App",
  "callerId": "teamA-prod",
  "method": "POST",
  "path": "/api/open/v1/translate",
  "status": 200,
  "costMs": 3120,
  "ip": "203.0.113.7",
  "error": null
}
```

除内存查询外，日志按天追加写入 `apikey.storage-dir` 下的 `usage-YYYYMMDD.log`（每行一个 JSON），保留 30 天后启动时自动清理；配额计数持久化在同目录 `quota-counters.json`，Key 元数据在 `keys.json`（内含 SHA-256 哈希，注意该目录权限应仅限运行账号读写）。

---

## 5. 部署配置速查（`application.properties`）

```properties
apikey.enabled=true                       # 开放接口总开关
apikey.storage-dir=./data/apikey          # Key/日志持久化目录
apikey.admin-token=change-me-in-production  # 管理令牌，生产必须改强随机值
apikey.default-daily-quota=100            # 新 Key 默认每日配额
apikey.log-capacity=20000                 # 内存日志上限
apikey.max-url-image-bytes=10485760       # imageUrl 下载上限（字节）
apikey.url-download-timeout-ms=15000      # imageUrl 下载超时
```

> **生产检查清单**：① 修改 `apikey.admin-token` 为 32 位以上随机值；② `apikey.storage-dir` 指向持久盘并限制目录权限；③ 由 Nginx 统一终结 HTTPS；④ 管理（`/api/admin/**`）建议仅限内网/VPN 访问，不经外网反代暴露。

---

## 6. 集成方常见问题

- **`image` 与 `imageUrl` 都传了？** 返回 400：`image 与 imageUrl 只能二选一`。
- **imageUrl 下载失败？** 返回 502，错误信息含原因（非 200、超时、Content-Type 不是 `image/*`、超过 10MB）。
- **密钥可以在前端网页里直接调用吗？** 不可以。开放接口凭据必须保存在你自己的服务端，由服务端转发调用；否则任何访客都能提取密钥消耗你的配额。
- **结果图多久过期？** 约 30 分钟，请成功响应后立即下载保存。
- **并发限制？** 服务端有全局限流（超出排队满时 429），请控制并发 ≤ 2 并对 429 做指数退避重试。
