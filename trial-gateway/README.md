# SujiStudyAI 公益体验转发网关（`trial-gateway/`）

独立轻量网关，供桌面端首次启动时免注册领取体验令牌，并把对话、语音转写与向量请求纯流式转发到上游模型服务。工程只使用 Node.js 22 及以上版本的内置模块（`node:http`、`node:sqlite`、`node:crypto`、`fetch`），零第三方 runtime 依赖，单进程即可运行。

## 目录结构

```text
trial-gateway/
├─ package.json
├─ .env.example
├─ Dockerfile
├─ README.md
├─ deploy/
│  └─ trial-gateway.service
├─ src/
│  ├─ config.js      # 环境变量解析与默认值
│  ├─ store.js       # node:sqlite 存储、事务与原子额度扣减
│  └─ server.js      # HTTP 路由、HMAC 体验令牌、流式透传
└─ test/
   └─ gateway.test.js
```

## 快速开始

需要 Node.js 24（或 22 及以上版本，内置 `node:sqlite` 可用）。

```powershell
cd trial-gateway
Copy-Item .env.example .env
# 编辑 .env，至少填写 TRIAL_TOKEN_SECRET 或上游地址与密钥
node src/server.js
```

Linux 与 macOS 下把 `Copy-Item` 换成 `cp .env.example .env`。执行 `node src/server.js` 时会自动读取当前工作目录下的 `.env`，已经存在的同名进程环境变量优先。

不创建 `.env` 也能在开发机直接启动：未配置 `TRIAL_TOKEN_SECRET` 且 `NODE_ENV` 不属于 `production` 时，进程会生成临时随机签名密钥，重启后旧令牌自然失效。生产环境必须显式配置 `TRIAL_TOKEN_SECRET`，长度不少于 16 个字符。

## 接口

### `GET /health`

返回非敏感运行状态：

```json
{ "ok": true, "dailyBudgetReached": false, "day": "2026-05-20" }
```

`day` 按 UTC 日期切换，`dailyBudgetReached` 表示当日已用额度是否达到全局日预算。

### `POST /trial/claim`

请求体：

```json
{ "machineCodeHash": "0123456789abcdef0123456789abcdef" }
```

`machineCodeHash` 仅允许 16 至 128 位字母、数字、短横线与下划线。领取成功返回：

```json
{
  "token": "<HMAC-SHA256 签名体验令牌>",
  "expiresAt": "2026-06-19T00:00:00.000Z",
  "remainingUnits": 1000,
  "limitUnits": 1000,
  "guides": [
    {
      "provider": "siliconflow",
      "name": "硅基流动 SiliconFlow",
      "url": "https://cloud.siliconflow.cn",
      "description": "注册并登录控制台，在「API 密钥」中创建个人 Key，可领取平台提供的免费模型额度。"
    },
    {
      "provider": "zhipu",
      "name": "智谱 AI 开放平台",
      "url": "https://open.bigmodel.cn",
      "description": "注册并完成个人认证，在控制台「API 密钥」中创建个人 Key，可使用个人免费额度。"
    }
  ]
}
```

同一 `machineCodeHash` 重复领取会签发新令牌并让旧令牌失效，同时保留数据库中的 `used_units`、`limit_units` 与 `created_at`，不重置已用额度。每个 IP 每日领取次数受 `TRIAL_IP_DAILY_CLAIM_LIMIT` 限制，超限返回 HTTP `429` 与 `IP_LIMIT_REACHED`。

### 模型转发接口

三个接口都要求请求头 `Authorization: Bearer <trialToken>`，请求体从客户端流式转发到上游，上游状态码、响应头与响应体同样实时流式回写客户端，网关不在内存缓冲整段音频或完整 SSE。

| 本地路径 | 上游追加路径 | 消耗配置项 |
| --- | --- | --- |
| `POST /v1/chat/completions` | `/chat/completions` | `TRIAL_CHAT_COST_UNITS` |
| `POST /v1/audio/transcriptions` | `/audio/transcriptions` | `TRIAL_ASR_COST_UNITS` |
| `POST /v1/embeddings` | `/embeddings` | `TRIAL_EMBEDDING_COST_UNITS` |

网关在转发前通过 SQLite 事务原子预扣本次请求的单位额度，同一事务内依次校验全局日预算、IP 每日请求数与单机总剩余额度。请求被受理即消耗额度，不设单条音频或视频时长上限，也不对上传体积做整段缓冲。

业务错误返回 JSON，包含 `code`、中文 `message`；`429`、`502`、`503`、`504` 响应同时附带 `guides` 个人 Key 申请指引：

| HTTP 状态 | `code` | 含义 |
| --- | --- | --- |
| `400` | `INVALID_MACHINE_CODE` / `INVALID_REQUEST` | 机器码格式错误或领取请求体不合法 |
| `401` | `UNAUTHORIZED` / `INVALID_TRIAL_TOKEN` / `TRIAL_TOKEN_REVOKED` | 缺少令牌、签名错误、已过期或令牌已被新领取替换 |
| `429` | `TRIAL_QUOTA_EXHAUSTED` | 本机体验总额度已用尽 |
| `429` | `IP_LIMIT_REACHED` | 同 IP 每日领取次数或每日请求次数已达上限 |
| `503` | `DAILY_BUDGET_REACHED` | 全局日预算硬熔断已触发 |
| `502` / `504` | `UPSTREAM_UNAVAILABLE` / `UPSTREAM_TIMEOUT` | 上游模型服务不可用或超时 |
| `503` | `UPSTREAM_NOT_CONFIGURED` | 网关未配置有效的上游地址 |

## 环境变量

| 变量 | 默认值 | 说明 |
| --- | --- | --- |
| `HOST` | `127.0.0.1` | 监听地址，容器或独立公网服务使用 `0.0.0.0` |
| `PORT` | `8787` | 监听端口 |
| `TRIAL_DB_PATH` | `data/trial-gateway.sqlite` | SQLite 数据库路径 |
| `TRIAL_TOKEN_SECRET` | 开发环境随机生成 | 体验令牌 HMAC-SHA256 签名密钥 |
| `TRIAL_TOKEN_TTL_HOURS` | `720` | 体验令牌有效期小时数 |
| `TRIAL_MACHINE_LIMIT_UNITS` | `1000` | 单机器码总体验额度上限 |
| `TRIAL_IP_DAILY_CLAIM_LIMIT` | `3` | 同 IP 每日领取次数上限 |
| `TRIAL_IP_DAILY_REQUEST_LIMIT` | `60` | 同 IP 每日模型请求次数上限 |
| `TRIAL_GLOBAL_DAILY_BUDGET_UNITS` | `20000` | 全局每日额度硬熔断阈值 |
| `TRIAL_CHAT_COST_UNITS` | `10` | 单次 Chat 请求消耗额度 |
| `TRIAL_ASR_COST_UNITS` | `20` | 单次音频转写请求消耗额度 |
| `TRIAL_EMBEDDING_COST_UNITS` | `5` | 单次 Embeddings 请求消耗额度 |
| `TRIAL_UPSTREAM_BASE_URL` | 空 | 通用上游地址，建议带 `/v1` |
| `TRIAL_UPSTREAM_API_KEY` | 空 | 通用上游 API Key |
| `TRIAL_CHAT_BASE_URL` / `TRIAL_CHAT_API_KEY` | 回退到通用上游 | Chat 能力专用上游覆盖 |
| `TRIAL_ASR_BASE_URL` / `TRIAL_ASR_API_KEY` | 回退到通用上游 | 音频转写能力专用上游覆盖 |
| `TRIAL_EMBEDDING_BASE_URL` / `TRIAL_EMBEDDING_API_KEY` | 回退到通用上游 | Embeddings 能力专用上游覆盖 |
| `TRIAL_TRUST_PROXY` | `false` | 位于可信反向代理后设为 `true`，读取 `X-Forwarded-For` 首段 |
| `TRIAL_UPSTREAM_TIMEOUT_MS` | `0` | 上游响应超时毫秒数，`0` 表示关闭超时 |

上游地址拼接规则为 `BASE_URL + 追加路径`。例如 `TRIAL_UPSTREAM_BASE_URL=https://api.siliconflow.cn/v1` 时，Chat 转发到 `https://api.siliconflow.cn/v1/chat/completions`。不同能力需要不同供应商时，分别配置 `TRIAL_CHAT_*`、`TRIAL_ASR_*`、`TRIAL_EMBEDDING_*`。

## 部署方式

### 方式一：独立端口与 systemd

1. 把 `trial-gateway/` 目录放到 `/opt/trial-gateway`，确认 `node -v` 不小于 v22.0.0。
2. 创建运行用户可写的数据目录 `/var/lib/trial-gateway`。
3. 创建 `/etc/sujistudy/trial-gateway.env`，权限设置为 `640 root:www`，写入真实配置，其中 `TRIAL_DB_PATH=/var/lib/trial-gateway/trial-gateway.sqlite`、`HOST=127.0.0.1`、`TRIAL_TRUST_PROXY=true`。
4. 复制 `deploy/trial-gateway.service` 到 `/etc/systemd/system/trial-gateway.service`，按实际 Node 路径确认 `ExecStart`。
5. 执行 `systemctl daemon-reload && systemctl enable --now trial-gateway`。

### 方式二：Docker

```bash
cd trial-gateway
docker build -t sujistudy-trial-gateway .
docker run -d --name sujistudy-trial-gateway \
  --env-file .env \
  -p 127.0.0.1:8787:8787 \
  -v trial-gateway-data:/app/data \
  --restart unless-stopped \
  sujistudy-trial-gateway
```

镜像内默认 `HOST=0.0.0.0`，端口只映射到宿主机回环地址，由 Nginx 对外提供访问。SQLite 数据持久化到 `/app/data`。

### 方式三：腾讯云 Nginx 反向代理

独立域名或独立端口时，直接代理根路径：

```nginx
location / {
    proxy_pass http://127.0.0.1:8787;
    proxy_http_version 1.1;
    proxy_set_header Host $host;
    proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
    proxy_set_header X-Forwarded-Proto $scheme;
    proxy_buffering off;
    proxy_request_buffering off;
    proxy_read_timeout 3600s;
    proxy_send_timeout 3600s;
    client_max_body_size 0;
}
```

复用现有域名子路径时，`proxy_pass` 末尾保留斜杠以剥离前缀：

```nginx
location /trial-gateway/ {
    proxy_pass http://127.0.0.1:8787/;
    proxy_http_version 1.1;
    proxy_set_header Host $host;
    proxy_set_header X-Forwarded-For $proxy_add_x_forwarded_for;
    proxy_set_header X-Forwarded-Proto $scheme;
    proxy_buffering off;
    proxy_request_buffering off;
    proxy_read_timeout 3600s;
    proxy_send_timeout 3600s;
    client_max_body_size 0;
}
```

子路径模式下外部访问地址为 `https://<域名>/trial-gateway/trial/claim` 与 `https://<域名>/trial-gateway/v1/chat/completions`。`proxy_buffering off` 与 `proxy_request_buffering off` 对流式 SSE 和长音频上传都是必需项。网关位于 Nginx 后时设置 `TRIAL_TRUST_PROXY=true`，同时保证 8787 只监听回环地址。

## 安全与预算开关

- 真实上游 API Key 只从进程环境变量读取，仓库内不保存真实值；`.env`、`data/` 与 SQLite 文件已加入 `trial-gateway/.gitignore`。
- 网关日志只记录请求方法、路径、状态码与耗时，不记录请求头、请求体、响应体或用户令牌。请求失败日志会先脱敏再写出。
- 转发上游时，客户端体验令牌会被替换为配置的上游 Key；上游响应头中若出现任何已配置密钥内容会被剔除。
- 固定费用模型便于预算封顶：每受理一次请求即原子扣减一个单位，可在 `.env` 中调整单次消耗与三层上限，把公益成本锁定在设定范围内。
- `TRIAL_GLOBAL_DAILY_BUDGET_UNITS` 是硬熔断阈值，达到后所有模型转发返回 `503 DAILY_BUDGET_REACHED`，`GET /health` 同步显示 `dailyBudgetReached: true`。
- 机器码摘要无法绝对防止刷取，因此单机总额度、同 IP 每日领取与请求次数、全局日预算三层规则必须同时启用，并把 `TRIAL_IP_DAILY_CLAIM_LIMIT`、`TRIAL_IP_DAILY_REQUEST_LIMIT` 保持在较低水平。
- 首次上线前用 SQLite 命令确认 `trial-gateway.sqlite` 权限仅运行用户可读写，并定期备份数据库文件。

## 测试

```powershell
cd trial-gateway
node --test test/*.test.js
```

也可以执行 `npm test`。测试使用 Node 原生 `node:test` 与本地 Mock 上游服务，覆盖健康检查、机器码校验、重复领取保留已用额度、SSE 分块实时透传、multipart 音频流式转发、Embeddings 转发与额度扣减、并发扣减不超额、单机额度耗尽、IP 日上限、全局日预算熔断与密钥脱敏。
