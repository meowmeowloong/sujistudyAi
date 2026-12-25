# 速吉学习 SujiStudyAI 桌面端

桌面端使用 Electron 33 承载本机 Spring Boot 后端与前端静态资源。主进程负责单实例锁、空闲端口与访问令牌生成、后端进程生命周期管理，以及本机视频文件选择的白名单 IPC。

## 目录结构

- `src/main.js`：Electron 主进程，负责启动后端、创建窗口、IPC 与退出清理。
- `src/preload.js`：预加载脚本，仅向页面暴露 `window.sujistudyDesktop.pickVideoFile()`。
- `src/runtime.js`：无 Electron 依赖的运行时逻辑，可直接由 Node 单元测试导入。
- `scripts/build-desktop.ps1`：构建后端 JAR、前端产物、精简 JRE 与 Windows NSIS 安装包。
- `test/runtime.test.js`：端口、令牌、路径解析、后端启动参数、生命周期与安全配置测试。

## 开发模式运行

前置条件：Node.js 18 或更高版本、JDK 17，以及可用的本地后端与前端构建产物。

1. 构建后端 JAR：

   ```powershell
   cd server
   .\mvnw.cmd -DskipTests package
   ```

2. 构建前端静态产物：

   ```powershell
   cd client
   npm install
   npm run build
   ```

3. 安装桌面端依赖并启动：

   ```powershell
   cd desktop
   npm install
   npm start
   ```

开发模式下，如果 `desktop/resources/app.jar` 存在，主进程优先使用 `desktop/resources` 下的 `jre`、`app.jar` 与 `client`。该 JAR 不存在或设置了 `SUJISTUDY_DESKTOP_DEV_MODE=1` 时，主进程回退到 `server/target/sujistudy-server-*.jar` 与 `client/dist`，Java 可执行文件从 `JAVA_HOME` 查找，再回退到 `javaw`（Windows）或 `java`。

直接启动开发环境（跳过 `jlink` 与 NSIS 打包，无需重新安装）：

```powershell
cd desktop
npm run dev       # 重建后端 JAR 与前端 dist 后直接启动 Electron
npm run dev:fast  # 跳过构建，直接用已有 server/target 与 client/dist 启动
```

也可直接调用 `scripts/dev-desktop.ps1`，支持 `-SkipBuild`、`-SkipBackend`、`-SkipFrontend`、`-JavaHome`。当仓库目录带 Windows `Low Mandatory Level` 标记时，脚本会自动将 `electron\dist` 同步到 `%LOCALAPPDATA%\SujiStudyAI-Dev\electron` 再启动，避免单实例锁因低完整性权限被拒绝而静默退出。

## 环境变量

| 变量 | 说明 |
| --- | --- |
| `SUJISTUDY_DESKTOP_DATA_DIR` | 覆盖桌面端数据目录。值会去除首尾空白，非空时优先于系统默认目录。 |
| `LOCALAPPDATA` | Windows 默认数据目录的上级目录；未设置 `SUJISTUDY_DESKTOP_DATA_DIR` 时，数据目录为 `%LOCALAPPDATA%\SujiStudyAI`。 |
| `JAVA_HOME` | 开发模式查找 `bin\javaw.exe` 或 `bin\java.exe` 的候选目录，也作为打包脚本的 JDK 候选路径。 |
| `SUJISTUDY_DESKTOP_IPC_TOKEN` | 运行时自动生成的每次启动随机令牌，由管理窗口请求头 `X-Desktop-Token` 携带，无需手动设置。 |
| `SUJISTUDY_SERVER_ADDRESS` | 运行时自动设置为 `127.0.0.1`，无需手动设置。 |

Windows 上默认数据目录为 `%LOCALAPPDATA%\SujiStudyAI`，其中包含 SQLite 数据库 `sujistudy.db`、自动生成的本地密钥文件、上传存储目录、索引目录、Java 临时目录 `tmp\` 与 `logs\desktop-backend.log`。后端标准输出与标准错误会追加写入该日志文件，主进程同时保留最近 80 行日志用于启动失败提示。非 Windows 环境未设置覆盖目录时，默认使用 `~/.sujistudy`。

## 打包 Windows 安装包

在 `desktop` 目录安装依赖后执行：

```powershell
npm run pack:win
```

也可以直接调用脚本并传入参数：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\build-desktop.ps1
```

脚本支持的参数：

| 参数 | 作用 |
| --- | --- |
| `-SkipBackend` | 跳过 `server` 目录的 `mvnw.cmd -DskipTests package` 构建，也不覆盖 `desktop/resources/app.jar`。 |
| `-SkipFrontend` | 跳过客户端 `npx.cmd tsc -b` 与 `npx.cmd vite build`，也不覆盖 `desktop/resources/client`。 |
| `-SkipJlink` | 跳过 `jdeps` 模块分析与 `jlink` 精简 JRE 生成。 |
| `-SkipElectron` | 跳过 `electron-builder` 的 Windows NSIS 安装包构建。 |
| `-JavaHome <路径>` | 指定 JDK 17 根目录，优先于 `JAVA_HOME`、Adoptium 默认安装目录与 `where.exe java` 推导结果。 |

只重建精简 JRE 与安装包：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\build-desktop.ps1 -SkipBackend -SkipFrontend
```

指定 JDK 17：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File scripts\build-desktop.ps1 -JavaHome 'C:\Program Files\Eclipse Adoptium\jdk-17.0.21.10002-hotspot'
```

打包脚本按以下顺序解析 JDK 17：`-JavaHome`、`$env:JAVA_HOME`、`C:\Program Files\Eclipse Adoptium\jdk-17*`、`where.exe java`，并校验 `bin\jdeps.exe` 与 `bin\jlink.exe`。脚本会解析 `client` 目录联接的 `.Target` 并在物理目录中执行前端构建与复制；随后对解包后的 `BOOT-INF/classes` 和 `BOOT-INF/lib/*.jar` 运行 `jdeps`，把检测结果与内置必需模块合并后交给 `jlink` 生成 `desktop/resources/jre`。生成完成后脚本输出 JRE 大小，并执行 `jre\bin\java.exe -version` 校验退出码为 0。最终安装包输出到 `desktop/dist/`。

每次打包前必须递增 `package.json` 的 `version`，让安装包按新版本命名。打包结束后脚本自动执行 `scripts/prune-releases.ps1`，`dist` 中保留当前最新版与最近 3 个旧版安装包，更早的 `.exe` 与 `.blockmap` 自动清理。

## 首屏与进程生命周期

主进程在等待后端 `/api/setup/status` 就绪期间显示本地加载页，就绪后加载本机后端地址。关闭窗口或退出应用时，`before-quit` 使用幂等保护先调用 `POST /api/desktop/shutdown` 优雅关停后端；超时后 Windows 使用 `taskkill /PID <pid> /T /F` 结束整个进程树，其他平台使用 `SIGKILL`。

窗口只保留 `sujistudy:pick-video-file` 一个 IPC 处理器，文件选择对话框限制为 `mp4`、`mkv`、`mov`、`avi`、`flv`、`webm`、`m4v`。外部 `http:` 与 `https:` 链接交给系统浏览器打开，应用窗口内禁止导航到外部站点。

## 首次运行与 Windows SmartScreen

安装包未配置代码签名证书，Windows 首次运行会弹出未知发布者提示。弹窗显示「Windows 已保护你的电脑」时，依次选择「更多信息 → 仍要运行」即可继续安装。

## 运行测试

在 `desktop` 目录执行：

```powershell
npm test
```

测试使用 Node 内置测试运行器，覆盖端口分配、令牌生成、数据目录与资源路径解析、后端启动参数、就绪轮询、优雅关停与强制结束进程树，以及 `preload.js` 与 `main.js` 的安全配置检查。
