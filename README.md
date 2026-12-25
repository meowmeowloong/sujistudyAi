<a id="readme-top"></a>

<div align="center">

[![Contributors][contributors-shield]][contributors-url]
[![Forks][forks-shield]][forks-url]
[![Stargazers][stars-shield]][stars-url]
[![Issues][issues-shield]][issues-url]

<h1>速吉学习 · sujiStudy</h1>

<p>
  把视频、讲义与笔记、课件、习题与测验、真题、作业对齐成一份<strong>每条结论都能点回原处</strong>的复习笔记。
  <br />
  <br />
  <a href="https://sujistudy.kooooong.online/"><strong>线上演示（HTTPS）</strong></a>
  ·
  <a href="https://github.com/meowmeowloong/sujistudyAi/releases/download/v1.0.21/SujiStudyAI-Setup-1.0.21.exe"><strong>Windows 桌面端下载（v1.0.21）</strong></a>
  ·
  <a href="https://github.com/meowmeowloong/sujistudyAi/releases/download/v1.0.21/SujiStudyAI-1.0.21-win.zip">便携版（ZIP）</a>
  ·
  <a href="https://github.com/meowmeowloong/sujistudyAi/releases">全部版本</a>
  ·
  <a href="#getting-started">快速开始</a>
  ·
  <a href="#architecture">系统架构</a>
  ·
  <a href="#usage">使用指南</a>
  ·
  <a href="#development">开发者参考</a>
  ·
  <a href="https://github.com/meowmeowloong/sujistudyAi/issues/new">报告问题</a>
</p>

![Java][java-badge]
![Spring Boot][springboot-badge]
![React][react-badge]
![TypeScript][typescript-badge]
![Vite][vite-badge]
![MySQL][mysql-badge]
![Redis][redis-badge]
![RabbitMQ][rabbitmq-badge]
![Qdrant][qdrant-badge]

</div>

<details>
  <summary>目录</summary>
  <ol>
    <li>
      <a href="#about-the-project">关于项目</a>
      <ul>
        <li><a href="#core-features">核心能力</a></li>
        <li><a href="#screenshots">界面预览</a></li>
        <li><a href="#architecture">系统架构</a></li>
        <li><a href="#built-with">技术栈</a></li>
      </ul>
    </li>
    <li>
      <a href="#getting-started">快速开始</a>
      <ul>
        <li><a href="#prerequisites">环境要求</a></li>
        <li><a href="#configuration">配置环境变量</a></li>
        <li><a href="#infrastructure">启动中间件</a></li>
        <li><a href="#installation">启动后端与前端</a></li>
        <li><a href="#one-click-deploy">一键本地部署</a></li>
      </ul>
    </li>
    <li><a href="#usage">使用指南</a></li>
    <li>
      <a href="#development">开发者参考</a>
      <ul>
        <li><a href="#commands">常用命令</a></li>
        <li><a href="#structure">目录职责</a></li>
        <li><a href="#contracts">接口与数据约定</a></li>
        <li><a href="#extensions">扩展点</a></li>
      </ul>
    </li>
    <li><a href="#deployment">部署概览</a></li>
    <li><a href="#roadmap">路线图</a></li>
    <li><a href="#contributing">参与贡献</a></li>
    <li><a href="#license">开源协议</a></li>
    <li><a href="#acknowledgments">贡献者与致谢</a></li>
  </ol>
</details>

![速吉学习 SujiStudy](assets/poster.png)

---

<a id="about-the-project"></a>

## 关于项目

期末复习时，同一个知识点常常散落在三处：教师在某段录像里讲过，课件某一页写过，真题某一年考过。速吉学习（sujiStudy）将多模态学习材料统一入库、切块、向量检索与语义对齐，由六步多智能体协作编排为结构化复习笔记。每张考点卡片都携带可点击的证据定位，视频跳转精确到毫秒级秒数，讲义定位到具体页码，真题定位到题干与解析。

<a id="core-features"></a>

### 核心能力

- **证据强对齐与按需预览**：每条考点结论强制绑定至少一条原始证据；点击证据标签按需加载讲义页图、视频精确时间点或真题原文。
- **六步多智能体编排与可观测性**：通过 `Planner → Harvester → Aligner → Writer → Critic → Examiner` 生成章节化考点卡片、考前速查表、易错辨析与双版模拟卷；支持异常分级与死信分流、保留历史轮次的步骤级断点续跑、429／超时主备模型降级与按角色路由、全链路 Token 与脱敏 Prompt 追踪，以及 Examiner 双任务并行。
- **批量上传与双端零中转交付**：支持长音视频、PDF、PPTX、DOCX、Markdown、纯文本、图片和含 Markdown 的 ZIP 压缩包。支持 MinIO 短效预签名分片并发直传（未启用时自动平滑回退后端中转）与 SHA-256 文件指纹强校验防误续传（409 拦截），合并阶段以 MinIO `listParts` 真实分片与配额复检为准。刚上传的视频可在同一页面通过本地 `ObjectURL` 播放，刷新后云端由 Nginx 通过 `X-Accel-Redirect` 直连 MinIO 响应 206 Range。
- **视频处理**支持并发 ASR（静音切分转写）、MAD + dHash 动态去重抽帧与视觉／Tesseract 双实现 OCR。
- **本地版学在吉大选课与并发导入**：本地形态支持学在吉大账密直登与智慧吉大微信扫码登录，浏览学期／课程／录播（含双机位选择与官方 WebVTT 字幕按需跳过转写），采用 Range 并发流式拉取并边下边传 MinIO。
- **Windows 桌面端免登录与零拷贝引用**：内置 Electron 33 壳与 `jlink` 裁剪 JRE，采用 SQLite WAL 单文件、本地存储与 Apache Lucene 9 混合检索（免装 MySQL／Redis／RabbitMQ／MinIO／Qdrant）；支持视频、PDF、PPT/PPTX、DOC/DOCX、MD、TXT、图片与含 `.md` 的 `.zip` 压缩包免拷贝直接引用本机路径；自带脱敏离线示例包，并可一键领取公益体验额度或填入自有 API Key／Magpie。
- **内嵌图片预览、批量 OCR 与全链路入库**：Markdown 压缩包支持自动拆分、内容哈希去重、同材料安全图片预览、一键全量分批 OCR（带进度条、暂停与失败重试）；识别结果保留原文位置锚点并接入向量检索、二元组兜底、复习笔记采集、题库抽题、考频统计与模拟卷出题。
- **Qdrant 双路混合检索与受控助手／MCP**：Qdrant 同时维护 `bge-m3` 1024 维稠密向量与类 BM25 稀疏向量（`modifier: idf`），通过 `/points/query` 并发双路召回、原生 RRF 融合与对数长度归一化重排，索引加按 `materialId` 细粒度锁并在故障时回退二元组词法检索。**AI 流式助手**支持浮窗、整页和左侧会话入口，超 12 轮自动异步摘要压缩、支持显式确认学习偏好与近 30 天薄弱点画像，工具按只读取证（`search_material_evidence`、`get_weak_points`）与受控写操作（`generate_mock_paper`、`grade_mock_attempt`）分层，并对外暴露复用鉴权的轻量只读 `/api/mcp` JSON-RPC 2.0 端点。
- **材料库／复习笔记双视图**支持分组折叠、失败材料清理、视频总结悬浮预览、浅色／深色主题与本地历史恢复。`local` 形态支持校内导入，`cloud` 形态支持高校邮箱注册策略、可选验证码和管理后台。
- **云端管理后台**支持全局模型、每日额度、用户额度覆盖、清零今日用量、账号状态、强制下线和操作审计。登录按账号与客户端地址限流，问答、材料预处理及模拟卷提交有频次限制，流式问答还有并发限制。

<p align="right">(<a href="#readme-top">返回顶部</a>)</p>

<a id="screenshots"></a>

### 界面预览

以下均为最新版实机运行截图（浅色主题）：

| 介绍页 | 液态玻璃登录弹窗 |
|---|---|
| ![介绍页](assets/screenshots/landing-light.png) | ![液态玻璃登录弹窗](assets/screenshots/login-dialog.png) |

| 材料库与批量上传 | 复习笔记列表 |
|---|---|
| ![材料库](assets/screenshots/materials-light.jpg) | ![复习笔记列表](assets/screenshots/notes-list.png) |

| 复习笔记与原文溯源 |
|---|
| ![复习笔记](assets/screenshots/notes-light.png) |

<p align="right">(<a href="#readme-top">返回顶部</a>)</p>

<a id="architecture"></a>

### 系统架构

```mermaid
flowchart LR
    subgraph FE["前端 React 18 · Vite 5"]
        UP["分片上传与选课导入"]
        LIB["材料库"]
        PACK["复习笔记与考点卡片"]
        CHAT["AI 助手（SSE 流式）"]
    end

    subgraph API["接入层 Spring Boot 3.3.5"]
        GW["Controller · JWT 鉴权与限流"]
    end

    subgraph ASYNC["异步管线 RabbitMQ"]
        MQ["preprocess · harness · ilearn"]
        CON["幂等消费者 · 重试与死信"]
    end

    subgraph PIPE["分析与检索管线"]
        EXT["ASR · 动态抽帧 OCR · 文档解析与 ZIP 解包"]
        VEC["向量索引 · 混合检索"]
        AGT["六步编排（Planner 至 Examiner）"]
    end

    subgraph INFRA["基础设施"]
        MY[("MySQL 8")]
        RD[("Redis 7")]
        MIN[("MinIO")]
        QD[("Qdrant")]
        LLM["模型端点 · CHAT / ASR / OCR / EMBEDDING"]
    end

    FE --> GW
    GW --> MY
    GW --> RD
    GW --> MIN
    GW --> MQ
    MQ --> CON
    CON --> EXT
    EXT --> LLM
    EXT --> VEC
    VEC --> QD
    VEC --> LLM
    VEC --> AGT
    AGT --> LLM
    AGT --> MY
    GW --> VEC
    GW --> LLM
```

<p align="right">(<a href="#readme-top">返回顶部</a>)</p>

<a id="built-with"></a>

### 技术栈

| 分层 | 核心选型 |
|---|---|
| 后端框架 | Java 17、Spring Boot 3.3.5、MyBatis-Plus 3.5.9、Flyway（32 个 SQL 迁移，V1 至 V32） |
| 前端界面 | React 18.3、TypeScript 5.6、Vite 5.4、react-markdown、KaTeX、Lucide Icons |
| 数据存储 | MySQL 8、Redis 7、MinIO（对象存储）、Qdrant v1.12.4（向量检索） |
| 异步消息 | RabbitMQ 3.13（`preprocess`、`harness`、`ilearn` 任务流转与死信处理） |
| 模型接入 | LangChain4j 1.24.0（同步与流式对话），四槽位对接兼容 OpenAI 协议的服务，可使用 Magpie 作为网关 |
| 文档与识别 | Apache PDFBox 3.0.3、Apache POI 5.3.0、可选 MinerU 侧车、FFmpeg、Tesseract |
| 安全认证 | 可撤销的会话 JWT、短效预览凭证、AES-GCM 加密存储模型 API Key、管理员会话与运维令牌 |

<p align="right">(<a href="#readme-top">返回顶部</a>)</p>

---

<a id="getting-started"></a>

## 快速开始

- **桌面端安装包（Windows x64，推荐个人使用）**：直接前往 [GitHub Releases（v1.0.21）](https://github.com/meowmeowloong/sujistudyAi/releases/download/v1.0.21/SujiStudyAI-Setup-1.0.21.exe) 下载 `SujiStudyAI-Setup-1.0.21.exe` 安装运行；如需免安装解压即用，可下载同版本 [便携版（`SujiStudyAI-1.0.21-win.zip`）](https://github.com/meowmeowloong/sujistudyAi/releases/download/v1.0.21/SujiStudyAI-1.0.21-win.zip)。
  - **免部署**：内置裁剪 JRE、SQLite 单文件、本地存储与 Lucene 9，打开即可使用，支持离线示例包与免拷贝引用本地视频、PDF、PPT/PPTX、DOC/DOCX、MD、图片及含 `.md` 的 `.zip` 压缩包（≤ 100 MB、≤ 1,000 条目）。
  - **首次运行提示**：安装包暂未配置代码签名证书，Windows 弹出 SmartScreen「Windows 已保护你的电脑」时，依次选择「更多信息 → 仍要运行」。
  - **模型配置**：可一键领取公益体验额度，也可填入硅基流动／智谱／DeepSeek 或本地 Magpie 的 OpenAI 兼容 API Key。
  - **本地开发预览**：在 `desktop/` 目录执行 `npm run dev`（或跳过构建 `npm run dev:fast`）可直接读取 `server/target/` 与 `client/dist/` 启动桌面壳，免去反复 `jlink` 与打包安装。

下面的 Docker Compose 流程面向服务端或本地完整集群部署：

<a id="prerequisites"></a>

### 环境要求

- **基础运行环境**：JDK 17 及以上、Node.js 18 及以上、Docker 与 Docker Compose、MySQL 8
- **媒体与识别工具**：FFmpeg / FFprobe（音视频处理与抽帧）；推荐安装 Tesseract（真题图片题干本地识别优先）；启用 MinerU 文档侧车时额外需要 Python 环境

<a id="configuration"></a>

### 配置环境变量

在仓库根目录按所在系统运行初始化脚本。

```bash
bash scripts/init-env.sh
```

```powershell
.\scripts\init-env.ps1
```

脚本根据 `infra/.env.example` 与 `server/.env.example` 生成运行所需的随机密码和密钥，写入各自目录的 `.env`。两份文件中的 Redis、RabbitMQ 和 MinIO 凭证应保持一致。默认保留已有的 `.env`，`--force`／`-Force` 会重新生成凭证。首次启动前确认数据库连接信息，模型 API Key 可在网页上配置。

| 分类 | 主要环境变量 |
|---|---|
| 数据库 | `SUJISTUDY_DB_URL`、`SUJISTUDY_DB_USER`、`SUJISTUDY_DB_PASSWORD` |
| 缓存与队列 | `SUJISTUDY_REDIS_HOST`、`SUJISTUDY_REDIS_PORT`、`SUJISTUDY_REDIS_PASSWORD`、`SUJISTUDY_RABBITMQ_HOST`、`SUJISTUDY_RABBITMQ_PORT`、`SUJISTUDY_RABBITMQ_USERNAME`、`SUJISTUDY_RABBITMQ_PASSWORD` |
| 对象存储 | `SUJISTUDY_MINIO_ENDPOINT`、`SUJISTUDY_MINIO_ACCESS_KEY`、`SUJISTUDY_MINIO_SECRET_KEY`、`SUJISTUDY_MINIO_BUCKET` |
| 安全与账户 | `SUJISTUDY_JWT_SECRET`、`SUJISTUDY_SECRET_KEY`、`SUJISTUDY_ADMIN_TOKEN`、`SUJISTUDY_ROOT_PASSWORD` |
| 模型与向量检索默认值 | `SUJISTUDY_MAGPIE_BASE_URL`、`SUJISTUDY_MAGPIE_API_KEY`、`SUJISTUDY_MAGPIE_CHAT_MODEL`、`SUJISTUDY_MAGPIE_VISION_MODEL`、`SUJISTUDY_EMBEDDING_MODEL`、`SUJISTUDY_RAG_ENABLED`、`SUJISTUDY_QDRANT_URL`、`SUJISTUDY_QDRANT_COLLECTION`（默认 `sujistudy_chunks_hybrid`）、`SUJISTUDY_EMBEDDING_BATCH` |
| 降级路由与预算 | `SUJISTUDY_LLM_FALLBACK_BASE_URL`、`SUJISTUDY_LLM_FALLBACK_API_KEY`、`SUJISTUDY_LLM_FALLBACK_MODEL`、`SUJISTUDY_LLM_ROLE_MODEL_PLANNER` 等六角色覆盖、`SUJISTUDY_HARNESS_TOKEN_SOFT_BUDGET`（默认 `200000`） |
| 语音与关键帧 | `SUJISTUDY_ASR_BASE_URL`、`SUJISTUDY_ASR_API_KEY`、`SUJISTUDY_ASR_MODEL`、`SUJISTUDY_ASR_MODE`、`SUJISTUDY_FRAME_OCR`（默认 `vision`，可切 `tesseract`）、`SUJISTUDY_FRAME_DEDUP`、`SUJISTUDY_FRAME_CONCURRENCY` |
| 上传直传与预览 | `SUJISTUDY_UPLOAD_PRESIGN_ENABLED`、`SUJISTUDY_MINIO_PUBLIC_ENDPOINT`、`SUJISTUDY_PREVIEW_TOKEN_TTL_SECONDS`、`SUJISTUDY_VIDEO_DELIVERY_MODE`、`SUJISTUDY_VIDEO_ACCEL_PREFIX`、`SUJISTUDY_VIDEO_PRESIGNED_TTL_SECONDS` |
| 文档与音视频 | `SUJISTUDY_DOC_PARSER`（`pdfbox` 或 `mineru`）、`SUJISTUDY_TESSERACT_PATH`、`SUJISTUDY_TESSERACT_LANG`、`SUJISTUDY_TESSDATA_DIR`、`SUJISTUDY_FFMPEG_PATH`、`SUJISTUDY_FFPROBE_PATH` |
| 部署与校内导入 | `SUJISTUDY_DEPLOY_MODE`（`local` 或 `cloud`）、`SUJISTUDY_REGISTRATION`、`SUJISTUDY_ALLOWED_EMAIL_DOMAINS`、`SUJISTUDY_ACCOUNT_MANAGEMENT`、`SUJISTUDY_VIDEO_IMPORT_HOSTS` |
| 邮箱与 A2A | `SUJISTUDY_SMTP_*`、`SUJISTUDY_A2A_PUBLIC_URL`、`SUJISTUDY_A2A_API_KEY`、`SUJISTUDY_A2A_TASK_TIMEOUT_SECONDS` |

### 多模态与四槽位模型选型说明

系统将大模型能力拆分为四个独立槽位，均采用 OpenAI 兼容协议，按「用户个人配置 → 管理后台系统共享配置 → 环境变量缺省值」优先级解析：

| 槽位 | 承担能力 | 代码内置与演示站当前使用模型 | 推荐替代与选型建议 |
|---|---|---|---|
| `CHAT`（文本对话） | 六步 Harness 编排、模拟卷出题批改、AI 助手与超 12 轮异步摘要 | 演示站：`xiaomi/mimo-v2.6-flash`；本地默认：`auto/deepseek-v4.1-flash`；预设含 `Qwen/Qwen2.5-72B-Instruct`、`deepseek-chat`、`glm-4-flash` | **性价比首选**：DeepSeek（`deepseek-chat`）或硅基流动 `Qwen/Qwen2.5-72B-Instruct`；**零成本体验**：智谱 `glm-4-flash`；建议额外配置 `SUJISTUDY_LLM_FALLBACK_*` 备用通道防 429 限流 |
| `OCR`（多模态视觉） | 视频去重关键帧识别（`SUJISTUDY_FRAME_OCR=vision`）、图片材料理解及真题图片 OCR 回退 | 演示站：`ai/xing-vl2.0`；本地默认：`auto/glm-5.3`；预设含 `Qwen/Qwen2.5-VL-72B-Instruct`、`glm-4v-flash`、`qwen-vl-plus` | **中文板书／公式高精度**：硅基流动 `Qwen/Qwen2.5-VL-72B-Instruct` 或百炼 `qwen-vl-plus`；**免费体验**：智谱 `glm-4v-flash`；**纯离线零费用**：将 `SUJISTUDY_FRAME_OCR` 改为 `tesseract` 走本地 Tesseract 中英文包 |
| `ASR`（多模态语音） | 录播视频与长音频静音切分并发转写、说话人字幕生成 | 演示站与本地：`siliconflow/XingChenAGI/XingChenASR-Diarize-V3.0`（`transcriptions` 模式）；预设含 `FunAudioLLM/SenseVoiceSmall`、`whisper-large-v3`、`whisper-large-v3-turbo` | **中文课程免费／低成本**：硅基流动 `FunAudioLLM/SenseVoiceSmall`；**说话人分离场景**：`XingChenASR-Diarize-V3.0`；**极速英文／中英混合**：Groq `whisper-large-v3-turbo` 或天翼云 `whisper-large-v3` |
| `EMBEDDING`（向量嵌入） | Qdrant 双路混合检索的 1024 维稠密语义召回（配合后端确定性稀疏向量与 IDF 权重） | 演示站与预设：`BAAI/bge-m3`（1024 维，8192 token 长上下文，中英公式表现均衡） | **强烈推荐保持 `BAAI/bge-m3`**（与 Qdrant 集合 1024 维定义完全对齐）；若不配向量模型，系统自动降级回退二元组词法检索 |

<a id="infrastructure"></a>

### 启动中间件

1. 使用生成的 `infra/.env` 启动 Redis 7、RabbitMQ 3.13、MinIO 与 Qdrant 容器。

   ```bash
   docker compose --env-file infra/.env -f infra/docker-compose.yml up -d
   ```

2. 在本机 MySQL 8 创建业务库，并授予 `server/.env` 所配置的数据库账号迁移和应用所需权限。

   ```sql
   CREATE DATABASE sujistudy CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
   ```

<a id="installation"></a>

### 启动后端与前端

1. 启动 Spring Boot 后端。Flyway 自动执行缺少的迁移，当前最新版本为 V32。后端监听 `8080`。

   ```bash
   cd server
   ./mvnw spring-boot:run
   ```

2. 安装前端依赖并启动 Vite 开发服务器。默认监听 `5173`，将 `/api` 代理至后端。

   ```bash
   cd client
   npm install
   npm run dev
   ```

3. 打开网页。新库会显示 `SetupWizard`，依次选择 `local`／`cloud`、创建首位管理员、填写部署策略及所需默认模型。已有用户的数据库直接进入登录流程。需要在启动时创建 root 账号的既有部署可使用 `SUJISTUDY_ROOT_PASSWORD`。
4. 如需启用 MinerU 文档解析侧车，在 Windows PowerShell 运行 `scripts/mineru-up.ps1`。侧车使用 `8100`、`8101` 端口。

<a id="one-click-deploy"></a>

### 一键本地部署

上面的手工步骤可以交给一键脚本完成。脚本按顺序执行环境检查、密钥生成、中间件启动、后端打包与启动、前端依赖安装与启动，最后打印访问地址与管理员密码来源。

```bash
# Linux / macOS
bash scripts/deploy-local.sh

# Windows PowerShell
powershell -ExecutionPolicy Bypass -File scripts\deploy-local.ps1

# Windows 双击
scripts\deploy-local.bat
```

脚本依次完成这些动作：

1. 检查 `docker`（含守护进程）、`docker compose` v2、`java` 17 及以上、`node` 18 及以上与 `npm`。缺少哪一项就打印该平台的准确安装命令并退出。
2. `infra/.env` 或 `server/.env` 缺失时调用 `scripts/init-env.sh`／`scripts/init-env.ps1` 生成随机密码与密钥；两份文件都存在时保留原内容。
3. 用 `infra/.env` 启动 `infra/docker-compose.yml` 里的 `redis`、`rabbitmq`、`minio` 与 `qdrant`。
4. 轮询 MySQL `3306`、Redis `6379`、RabbitMQ `5672`、MinIO `9000` 与 Qdrant `6333`，最多等待 `120` 秒，超时会指出哪一项没有就绪。
5. 按 `SUJISTUDY_DB_URL` 里的库名确认业务库存在；源码比 jar 新时才执行 `./mvnw -q -DskipTests package`。
6. 后台启动后端 jar 与 Vite，日志与 PID 文件写入 `logs/` 目录。
7. 轮询 `http://127.0.0.1:8080/api/setup/status` 与 `http://127.0.0.1:5173`，就绪后打印访问地址。

后端固定从仓库根目录启动，`application.yml` 里 `optional:file:./server/.env` 的相对路径因此始终指向 `server/.env`。后端或前端的端口已被其他进程占用时，脚本只提示并不结束占用者，此时跳过对应的 HTTP 就绪检查。

停止与清理：

```bash
# 只停后端与前端，中间件容器继续运行
bash scripts/deploy-local.sh --stop

# 停后端与前端，再停止中间件容器（数据卷保留）
bash scripts/deploy-local.sh --clean
```

Windows 上对应 `-Stop` 与 `-Clean`：

```powershell
powershell -ExecutionPolicy Bypass -File scripts\deploy-local.ps1 -Stop
powershell -ExecutionPolicy Bypass -File scripts\deploy-local.ps1 -Clean
```

脚本可以重复执行：进程已在运行时跳过启动，端口被其他进程占用时只提示、不结束占用者。`logs/` 内容如下：

| 文件 | 用途 |
|---|---|
| `logs/backend.log`、`logs/backend.err.log` | 后端标准输出与错误输出，Windows 下保留上一轮为 `.prev` |
| `logs/backend.pid` | 后端进程号 |
| `logs/frontend.log`、`logs/frontend.err.log` | Vite 标准输出与错误输出 |
| `logs/frontend.pid` | 前端进程号 |

日志（`*.log`）由 `.gitignore` 覆盖；PID 文件同样只留在本机。

> **MySQL 需要单独确认**：`infra/docker-compose.yml` 只定义 Redis、RabbitMQ、MinIO 与 Qdrant，不含 MySQL。脚本检测宿主 `3306`：已监听就复用；未监听时先打印准备方式，其余准备动作（打包 jar、安装前端依赖）照常执行，最后汇总未满足项并以退出码 `2` 结束，补齐数据库后重跑即可。需要用 Docker 起一个 `mysql:8.0` 时显式加参数，该容器占用 `3306`，账号与库名取 `server/.env` 的 `SUJISTUDY_DB_USER` 与 `SUJISTUDY_DB_URL`：

```bash
# Linux / macOS
bash scripts/deploy-local.sh --with-mysql

# Windows PowerShell
powershell -ExecutionPolicy Bypass -File scripts\deploy-local.ps1 -WithMysql
```

> **管理员密码**：管理员账号是 `root`，初始密码取 `server/.env` 里的 `SUJISTUDY_ROOT_PASSWORD`。该键为空时不会预建 `root`，首次打开网页由 `SetupWizard` 向导创建首位管理员。脚本只打印键名，不打印密码本身。

其余前置条件需要自行准备：`server/.env` 里的 `SUJISTUDY_MAGPIE_BASE_URL` 与 `SUJISTUDY_MAGPIE_API_KEY`（也可在网页的模型设置里按槽位填写）、`ffmpeg`／`ffprobe`（视频转码与抽帧）、MinerU 侧车（`SUJISTUDY_DOC_PARSER=mineru` 时先运行 `scripts/mineru-up.ps1`）。脚本结尾会列出这些未满足项。

> **同名容器冲突**：若某个中间件容器不是由 `infra/docker-compose.yml` 创建（例如早先手工 `docker run` 起的同名容器），`docker compose up -d` 会因名称被占用而报错。脚本在四个端口都已监听时打印原因并继续部署，不会删除该容器；需要由 compose 统一管理时先自行删除外部容器再重跑。`--clean` 同样只处理 compose 管理的容器。

<a id="backend-container"></a>

### 后端容器化部署

后端也可以跑在容器里，前端仍由 nginx 托管静态目录。镜像基于 `eclipse-temurin:17-jre-jammy`，内含 `ffmpeg`、`tesseract` 与中英文语言包，以非 root 用户运行。

```bash
# 仓库根目录，先产出 jar
cd server
./mvnw -DskipTests package
docker build -t sujistudy-backend:latest .
```

`infra/docker-compose.backend.yml` 是叠加文件，与中间件编排一起使用：

```bash
cd infra
docker compose -f docker-compose.yml -f ../infra/docker-compose.backend.yml up -d backend
```

叠加文件做了四件事：容器接入 `infra_default` 网络，按 `mysql`／`redis`／`rabbitmq`／`minio`／`qdrant` 别名访问中间件；`8080` 只绑 `127.0.0.1`，仍由 nginx 反代；Magpie 走 docker 网关 `172.18.0.1:3425`；`mem_limit` 设 900m。

从 systemd 版本迁移时有三处必须同步改动，否则模型调用与视频播放会失败：

| 位置 | 改成 | 原因 |
|---|---|---|
| `magpie.service` | 加 `Environment=MAGPIE_ADDR=172.18.0.1:3425` | 容器访问不到宿主的 `127.0.0.1` |
| ufw | `allow from 172.18.0.0/16 to 172.18.0.1 port 3425` | 默认拒绝转发会拦住容器到宿主 |
| nginx `/_minio_internal/` | `proxy_set_header Host minio:9000;` | 预签名按 `minio:9000` 签发，Host 不一致会 403 |

回滚到 systemd 只需停容器、启服务；Magpie 的网关地址与 ufw 规则可以保留，nginx 的 Host 头要改回 `127.0.0.1:9000`。

<p align="right">(<a href="#readme-top">返回顶部</a>)</p>

---

<a id="usage"></a>

## 使用指南

1. 本地版支持**开放注册**，云端版注册按允许的邮箱域名校验，初始默认域名为 `jlu.edu.cn`。开启云端邮箱验证码前需配置 SMTP。
2. **上传材料**时支持批量拖拽，可核对并修改视频、讲义与笔记、课件、习题与测验、真题、作业六类材料类型。浏览器传输期间会提示确认离开，刷新后可在左栏查看已传分片、重选原文件续传或放弃并删除。`local` 模式下可打开「学在吉大导入」，按学期筛选课程录播并选择机位与官方字幕。
3. **生成复习笔记**：勾选状态为就绪的材料后点击生成，界面实时展现六步编排进度与耗时；生成完成后获得唯一复习笔记编号，日后可通过编号或本地最近记录快速打开。
4. **阅读复习笔记与出处预览**：
   - **笔记**：按章节整理的考点卡片、AI 补充与用户修订记录。
   - **证据**：按考点归类的原始出处，点击即在侧边预览讲义原页图、真题题干或视频精确跳秒。
   - **速查表 & 易错辨析**：考前高频条目梳理与成对概念对比。
   - **模拟卷**：支持指定范围定制出题，留白版作答提交后自动批改得分、展示解析并更新薄弱考点。
5. 从右下角浮窗、左侧「AI 助手」或 `/assistant` 进入**AI 助手**。可使用通用会话，也可从复习笔记进入绑定会话并查看考点引用。切换显示形态时会保留当前对话和流式进度，点击「停止生成」可中止并保留提问草稿。新建会话与完整对话保存在 MySQL，删除会话前需要确认。模拟卷出题与批改的结果卡片可直接打开对应记录。
6. 在**模型设置**中配置 `CHAT`（文本对话）、`ASR`（语音转写）、`OCR`（视觉识别）和 `EMBEDDING`（向量检索）。各槽位独立填写模型地址、名称和 API Key，并可分别测试连通性。服务按用户配置、系统共享配置、环境变量缺省配置的顺序查找可用模型。本地版免每日额度，云端版支持默认额度与用户覆盖值。
7. 在**云端管理后台**可修改注册与模型设置、调整用户额度、清零今日用量、启用或禁用账号、强制下线和查询操作审计。管理员重置自己的密码后，当前窗口自动更新凭证，此前签发的会话和预览凭证随即失效。

<p align="right">(<a href="#readme-top">返回顶部</a>)</p>

---

<a id="development"></a>

## 开发者参考

<a id="commands"></a>

### 常用命令

| 目的 | 命令 | 说明 |
|---|---|---|
| 启动后端开发 | `cd server && ./mvnw spring-boot:run` | 监听 `8080` |
| 打包后端 | `cd server && ./mvnw -DskipTests package` | 输出可运行 jar 至 `server/target/` |
| 启动前端开发 | `cd client && npm run dev` | 监听 `5173` |
| 构建前端与类型检查 | `npm --prefix client run build` | 执行 `tsc -b && vite build` |
| 运行前端单测 | `npm --prefix client run test` | Vitest 覆盖上传、管理后台、初始化向导和材料预览等流程 |
| 运行后端单测 | `cd server && ./mvnw test` | Maven Surefire 报告位于 `server/target/surefire-reports/` |
| 运行全量验证 | `bash scripts/verify.sh` | 执行 `mvn clean verify` |
| 构建后端镜像 | `cd server && docker build -t sujistudy-backend:latest .` | 需先打包 jar，镜像内含 ffmpeg 与 tesseract |
| 启动后端容器 | `docker compose -f infra/docker-compose.yml -f infra/docker-compose.backend.yml up -d backend` | 见「后端容器化部署」 |
| 一键本地部署 | `bash scripts/deploy-local.sh` | 环境检查、中间件、后端与前端一次拉起，加 `--stop`／`--clean` 停止 |
| 数据库备份 | `bash scripts/backup.sh` | 生成 MySQL 压缩逻辑备份与 MinIO／Qdrant 数据目录摘要 |
| 运行健康巡检 | `bash scripts/check-health.sh` | 检查后端、中间件、Magpie 与磁盘余量，异常时返回非零退出码 |

> **注意**：Windows 下执行 `scripts/verify.sh` 会重新打包并触发 `clean`，运行前须先停止占用 `8080` 端口的后端进程，避免命中 jar 文件锁。

<a id="structure"></a>

### 目录职责

```text
.
├── client/                                 # React + TypeScript + Vite 前端应用
│   └── src/
│       ├── components/                     # 初始化向导、管理后台、材料库、复习笔记与预览
│       ├── lib/                            # 材料类型推断、视频会话缓存、公式与存储工具
│       ├── AssistantPanel.tsx              # AI 助手浮窗、整页对话与工具卡片
│       ├── MaterialUpload.tsx              # 批量拖拽、分片上传与中断恢复
│       └── api.ts                          # HTTP 与 SSE 流式客户端封装
├── server/                                 # Spring Boot 3.3.5 后端服务
│   ├── src/main/java/com/sujistudy/
│   │   ├── a2a/                            # A2A 任务事件流与服务端契约
│   │   ├── archive/                        # ZIP 条目、Markdown 与配图清理
│   │   ├── asr/                            # 并发语音转写与字幕处理
│   │   ├── assistant/                      # AI 助手流式问答、引用校验、会话持久化与受控工具
│   │   ├── auth/                           # 初始化、登录注册、令牌校验、限流与管理后台
│   │   ├── config/                         # 模型 Bean、队列、线程与基础设施配置
│   │   ├── controller/                     # REST 与 SSE 控制器
│   │   ├── entity/                         # MyBatis-Plus 数据表实体
│   │   ├── extract/                        # PDF、PPTX、DOCX 与 MinerU 文档解析器
│   │   ├── frame/                          # 动态抽帧去重与关键帧识别
│   │   ├── harness/                        # 六步编排角色与提示词模板
│   │   ├── ilearn/                         # 学在吉大 CAS/扫码认证、课程浏览与并发导入
│   │   ├── image/                          # 真题图片识别（Tesseract 优先 ＋ 视觉回退）
│   │   ├── knowledge/                      # 近 30 天薄弱点画像与正确率统计
│   │   ├── llm/                            # 四槽位配置、端点校验与同步／流式模型调用
│   │   ├── mapper/                         # MyBatis-Plus Mapper 接口
│   │   ├── model/                          # 材料类型、编排角色等领域枚举
│   │   ├── rag/                            # 分窗切块、embedding 与 Qdrant 混合检索
│   │   ├── redis/                          # 缓存与生成互斥锁
│   │   ├── service/                        # 预处理、编排调度、材料删除与分片上传
│   │   ├── storage/                        # MinIO 对象存储封装
│   │   ├── supplement/                     # 材料不足时的考点 AI 补充
│   │   └── videoimport/                    # 校内视频直链并发下载与导入
│   └── src/main/resources/db/migration/    # Flyway SQL 迁移脚本（V1 至 V32）
├── desktop/                                # Electron 33 桌面壳、dev-desktop 直启脚本与 NSIS 打包脚本
├── trial-gateway/                          # 轻量公益体验转发网关（Node.js + SQLite）
├── infra/                                  # Redis、RabbitMQ、MinIO、Qdrant Compose 配置
├── scripts/                                # 密钥初始化、验证、备份、巡检与 MinerU 启停
└── tools/mineru/                           # MinerU 侧车运行工作目录
```

<a id="contracts"></a>

### 接口与数据约定

- 浏览器**初始化**时通过 `GET /api/setup/status` 检查状态，通过 `POST /api/setup/initialize` 创建首位管理员。需要鉴权的请求用 `Authorization: Bearer <token>` 携带会话凭证。指定的材料内容与页面预览 `GET` 路由接受 `?access_token=`，其值须为短效预览凭证。会话和预览凭证均校验 `token_version`。
- **管理接口** `/api/admin/*` 支持管理员会话或运维 `X-Admin-Token`。`POST /api/admin/users/{id}/password` 在管理员用会话重置自己密码时返回 `200` 与新凭证。通过运维令牌重置密码或重置他人密码时返回 `204`。可通过 `POST /api/admin/users/{id}/revoke-tokens` 撤销凭证，通过 `GET /api/admin/audit-logs` 分页查询操作记录。
- **分片上传**通过 `POST /api/uploads/init` 创建会话，经 `PUT /api/uploads/{uploadId}/parts/{partNo}` 写入分片后调用 `POST /api/uploads/{uploadId}/complete` 合并。`GET /api/uploads/{uploadId}` 提供已传分片号，`GET /api/uploads/active` 返回当前用户待续传的会话与进度。
- **材料列表**由 `GET /api/materials` 返回。`DELETE /api/materials/{id}` 校验归属后级联清理关联数据并异步回收 MinIO 与 Qdrant 点位。`GET /api/materials/{id}/content` 支持视频 `Range` 分段读取，并为 Markdown 返回 `text/markdown`。
- **学在吉大导入（仅 `local` 生效）**：涵盖 `/api/ilearn/login`、`/api/ilearn/qr-login/start`、`/api/ilearn/qr-login/{uuid}`、课程录播查询与 `/api/ilearn/import`（返回 `202` 与 `jobId` 轮询实时进度）。
- **AI 助手与流式输出**
  - `/api/harness/runs/{runId}/assistant` 下的 `POST /chat`、`POST /chat/stream`、`GET /sessions` 及 `GET` 和 `DELETE /sessions/{sessionId}` 按指定复习笔记校验归属。对话引用仍须通过当前笔记的证据校验。
  - `GET /api/assistant/sessions` 列出当前用户的近期会话，可用 `?runId=` 筛选。`POST /api/assistant/sessions` 新建会话，可选传入 `runId` 绑定笔记。`GET` 和 `DELETE /api/assistant/sessions/{sessionId}` 读取或删除指定会话。
  - `POST /api/assistant/chat/stream` 接受 `message` 及可选的 `sessionId`、`runId`。流式接口返回 `text/event-stream`，响应头含 `Cache-Control: no-cache` 与 `X-Accel-Buffering: no`。文本和终止事件为 `delta`、`done`、`error`。出题和批改通过 `tool_call`、`tool_result` 推送进度与结果，工具卡片随会话保存。
  - 工具结果可用 `GET /api/harness/runs/{runId}/papers/{paperId}` 或 `GET /api/harness/runs/{runId}/attempts/{attemptId}` 按编号读取。
- **数据模型**：`MaterialType` 包含 `VIDEO`、`LECTURE_PDF`、`SLIDE`、`QUIZ`、`ASSIGNMENT`、`PAST_EXAM`；每条证据定位信息记录在 `pack_evidence.locator_json`（视频毫秒时间戳、讲义页码、真题题号）。

<a id="extensions"></a>

### 扩展点

- **新增材料类型**：在 `MaterialType` 补充枚举并扩展 `MaterialPreprocessService`，同步更新前端材料类型枚举与文案映射，必要时添加 Flyway 迁移脚本。
- **扩展编排角色**：在 `AgentRole` 注册新角色并实现 `HarnessAgent`，由 `HarnessOrchestrator` 插入调度步骤。
- 从模型设置或管理后台配置对应槽位可**切换模型供应商**，可直接连接兼容端点或使用 Magpie 网关。服务端环境变量提供缺省配置。
- **接入自定义文档解析器**：实现 `DocumentExtractor` 并注册为 Spring Bean，通过 `SUJISTUDY_DOC_PARSER` 开关选用。
- **提交规范**：提交信息使用中文，前缀采用 `feat:`、`fix:`、`docs:` 或 `test:`，提交前运行 `bash scripts/verify.sh` 与前端测试确认通过。

<p align="right">(<a href="#readme-top">返回顶部</a>)</p>

---

<a id="deployment"></a>

## 部署概览

[打开速吉学习线上演示（HTTPS）](https://sujistudy.kooooong.online/)。

线上环境采用轻量云单机架构：

- 后端以 `sujistudy-backend` Docker 容器运行（监听 `127.0.0.1:8080`，内存上限 900m）；Nginx 托管前端静态文件（`/www/wwwroot/sujistudy`）、反向代理 `/api`、关闭 SSE 响应缓冲，并在启用 `SUJISTUDY_VIDEO_DELIVERY_MODE=accel` 时通过 `/_minio_internal/` 转发经鉴权的预签名视频请求。开启前端直传时另参考 [infra/nginx-minio-presign.conf.example](infra/nginx-minio-presign.conf.example) 配置公网 `Host` 透传与 CORS。
- **中间件隔离**：MySQL、Redis 7、RabbitMQ 3.13、MinIO 与 Qdrant 均以 Docker 容器运行并只绑定本机回环地址 `127.0.0.1`。
- **模型代理**：Magpie 以 CLI 服务模式监听 `127.0.0.1:3425`，敏感配置均通过环境变量文件注入运行进程。
- 可定时执行 `scripts/backup.sh` 与 `scripts/check-health.sh` 进行**备份与巡检**。`SUJISTUDY_BACKUP_DIR` 和 `SUJISTUDY_BACKUP_RETENTION_DAYS` 控制备份目录与保留期，MinIO 与 Qdrant 的归档提供数据目录摘要。

<p align="right">(<a href="#readme-top">返回顶部</a>)</p>

---

<a id="roadmap"></a>

## 路线图

- [x] 多格式材料分片上传、MinerU／PDFBox 文档解析、FFmpeg 转码与并发 ASR／动态抽帧 OCR（M1–M10，M24–M25）
- [x] 六步多智能体编排、强证据绑定、题库排序、AI 补充与双版模拟卷／薄弱点画像（M11–M19）
- [x] 本地与云端双部署形态、高校邮箱注册校验、学在吉大选课／双机位字幕与并发导入及微信扫码登录（M20–M22，M31）
- [x] Qdrant 混合向量检索与全站阅读视觉升级（材料与笔记双视图、KaTeX 公式、浅色／深色主题、一键清理与视频总结悬浮卡片）（M28–M30）
- [x] AI 助手 MySQL 会话持久化、历史管理、SSE 流式输出与随时停止生成（M32–M33）
- [x] 随机密钥初始化、网页向导、四槽位模型与云端管理后台（M34–M35）
- [x] 备份与巡检脚本、视频内网加速与同会话本地预览、令牌撤销、管理审计与防刷（M35.1–M35.3）
- [x] 腾讯云同步部署与生产端到端验收（M36）
- [x] 管理员自改密会话续接、上传刷新续传与中文 ZIP、Markdown 自动解析（M36.1）
- [x] 助手三态与出题改卷 Tool Calling、Harness 断点续跑与主备降级及 Trace、Qdrant 原生双路混合检索与 36 题四路消融离线评测门禁、上下文异步压缩与受控学习画像、轻量只读 MCP Server、MinIO 预签名分片直传与 SHA-256 续传校验（M48–M53）
- [x] 视频课堂口头重点提炼、真题考频统计、扫描版 PDF 选页码识别与分类型上传面板（M54–M56）
- [x] Electron 桌面端、SQLite 单文件、Lucene 9 检索、公益体验网关、三栏讲义／Markmap 导图／闪卡重练／分支对话与离线示例包（M57–M67）
- [x] 公益体验网关上线、全类型免拷贝引用、多材料全量编排覆盖、目录整理、统一 `.zip` 格式标签、内嵌图片安全预览与批量 OCR 全链路接入（M68–M79）
- [x] 桌面端开发模式直启（`npm run dev`）与 `PackService` 考频重算移出长事务修复（M79）
- [x] 桌面端应用图标与便携版 ZIP 交付、桌面端与 Web 全栈更新检测（v1.0.20）
- [x] AI 助手 DSML 内部标记清洗、工具轮次引用容错与卡片默认折叠、目录整理／补充待确定考点写工具及本机 stdio MCP 服务（v1.0.21）
- [ ] 通用 ZIP 内容识别与解析（纯 PDF／DOCX／视频包，待评估）
- [ ] AI 材料类型建议与人工确认（待评估）
- [ ] 课程论坛与资料分享（后续演进）

<p align="right">(<a href="#readme-top">返回顶部</a>)</p>

---

<a id="contributing"></a>

## 参与贡献

欢迎通过 Issue 反馈缺陷或提出改进想法，也欢迎按以下流程提交代码贡献：

1. Fork 本仓库。
2. 创建特性分支（例如 `git checkout -b feat/your-feature`）。
3. 编写对应功能与单元测试，跑通 `bash scripts/verify.sh` 与 `npm --prefix client run test`。
4. 按中文提交规范提交变更并推送至个人分支。
5. 发起 Pull Request 并说明修改动机与验证情况。

<p align="right">(<a href="#readme-top">返回顶部</a>)</p>

---

<a id="license"></a>

## 开源协议

本仓库已公开供查看。项目尚未附带开源许可协议。

<p align="right">(<a href="#readme-top">返回顶部</a>)</p>

---

<a id="acknowledgments"></a>

## 贡献者与致谢

- **AI 协作贡献者**：Codex、DSH、哈基米gemini。
- README 版式结构参考开源项目 [othneildrew/Best-README-Template](https://github.com/othneildrew/Best-README-Template)。
- 核心能力依托以下优秀开源项目与社区工具：[Spring Boot](https://spring.io/projects/spring-boot)、[LangChain4j](https://github.com/langchain4j/langchain4j)、[React](https://react.dev/)、[Vite](https://vitejs.dev/)、[Qdrant](https://qdrant.tech/)、[MinerU](https://github.com/opendatalab/MinerU)、[KaTeX](https://katex.org/) 与 [Shields.io](https://shields.io/)。

<p align="right">(<a href="#readme-top">返回顶部</a>)</p>

<!-- Markdown 链接与徽章引用 -->
[contributors-shield]: https://img.shields.io/github/contributors/meowmeowloong/sujistudyAi.svg?style=for-the-badge
[contributors-url]: https://github.com/meowmeowloong/sujistudyAi/graphs/contributors
[forks-shield]: https://img.shields.io/github/forks/meowmeowloong/sujistudyAi.svg?style=for-the-badge
[forks-url]: https://github.com/meowmeowloong/sujistudyAi/network/members
[stars-shield]: https://img.shields.io/github/stars/meowmeowloong/sujistudyAi.svg?style=for-the-badge
[stars-url]: https://github.com/meowmeowloong/sujistudyAi/stargazers
[issues-shield]: https://img.shields.io/github/issues/meowmeowloong/sujistudyAi.svg?style=for-the-badge
[issues-url]: https://github.com/meowmeowloong/sujistudyAi/issues

[java-badge]: https://img.shields.io/badge/Java-17-ED8B00?style=flat-square&logo=openjdk&logoColor=white
[springboot-badge]: https://img.shields.io/badge/Spring_Boot-3.3.5-6DB33F?style=flat-square&logo=springboot&logoColor=white
[react-badge]: https://img.shields.io/badge/React-18-61DAFB?style=flat-square&logo=react&logoColor=black
[typescript-badge]: https://img.shields.io/badge/TypeScript-5.6-3178C6?style=flat-square&logo=typescript&logoColor=white
[vite-badge]: https://img.shields.io/badge/Vite-5.4-646CFF?style=flat-square&logo=vite&logoColor=white
[mysql-badge]: https://img.shields.io/badge/MySQL-8-4479A1?style=flat-square&logo=mysql&logoColor=white
[redis-badge]: https://img.shields.io/badge/Redis-7-DC382D?style=flat-square&logo=redis&logoColor=white
[rabbitmq-badge]: https://img.shields.io/badge/RabbitMQ-3.13-FF6600?style=flat-square&logo=rabbitmq&logoColor=white
[qdrant-badge]: https://img.shields.io/badge/Qdrant-1.12-DC244C?style=flat-square
