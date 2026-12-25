'use strict';

const fs = require('node:fs');
const path = require('node:path');
const { spawn } = require('node:child_process');
const { app, BrowserWindow, dialog, ipcMain, session, shell } = require('electron');
const {
  ALLOWED_IPC_CHANNELS,
  ALLOWED_VIDEO_EXTENSIONS,
  ALLOWED_MATERIAL_EXTENSIONS,
  buildServerLaunchSpec,
  findAvailablePort,
  generateIpcToken,
  resolveDesktopDataDir,
  resolvePackagedPaths,
  shutdownBackend,
  waitForBackendReady,
} = require('./runtime');

const MAX_BACKEND_LOG_LINES = 80;
const PICK_VIDEO_FILE_CHANNEL = 'sujistudy:pick-video-file';
const PICK_MATERIAL_FILES_CHANNEL = 'sujistudy:pick-material-files';

const LOADING_HTML = `<!doctype html>
<html lang="zh-CN">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width,initial-scale=1">
  <title>速吉学习 SujiStudyAI</title>
  <style>
    :root { color-scheme: light; }
    * { box-sizing: border-box; }
    body {
      margin: 0;
      min-height: 100vh;
      display: grid;
      place-items: center;
      font-family: "Microsoft YaHei UI", "Segoe UI", sans-serif;
      background: radial-gradient(circle at 20% 20%, #c8dcff, #f4f7fa 55%, #9bbcff);
      color: #172033;
    }
    main {
      width: min(460px, calc(100vw - 48px));
      padding: 40px 36px;
      border-radius: 28px;
      background: rgba(255, 255, 255, 0.78);
      border: 1px solid rgba(255, 255, 255, 0.9);
      box-shadow: 0 24px 60px rgba(35, 58, 102, 0.14);
      backdrop-filter: blur(18px);
      text-align: center;
    }
    .spinner {
      width: 44px;
      height: 44px;
      margin: 0 auto 22px;
      border-radius: 50%;
      border: 4px solid rgba(48, 108, 255, 0.16);
      border-top-color: #306cff;
      animation: spin 0.9s linear infinite;
    }
    h1 { margin: 0 0 12px; font-size: 24px; letter-spacing: 0.02em; }
    p { margin: 8px 0 0; font-size: 14px; line-height: 1.7; color: #4a5874; }
    .hint { color: #7a879e; }
    @keyframes spin { to { transform: rotate(360deg); } }
  </style>
</head>
<body>
  <main>
    <div class="spinner" aria-hidden="true"></div>
    <h1>速吉学习 SujiStudyAI</h1>
    <p>正在启动本地学习服务，请稍候…</p>
    <p class="hint">首次启动可能需要几秒完成数据初始化。</p>
  </main>
</body>
</html>`;

let mainWindow = null;
let backendProcess = null;
let backendLogStream = null;
const backendLogLines = [];
let ipcToken = null;
let origin = null;
let ipcHandlersRegistered = false;
let shutdownStarted = false;
let shutdownCompleted = false;

function writeBackendLog(chunk) {
  const text = Buffer.isBuffer(chunk) ? chunk.toString('utf8') : String(chunk);
  if (backendLogStream) {
    backendLogStream.write(text);
  }
  for (const line of text.split(/\r?\n/)) {
    if (line === '') {
      continue;
    }
    backendLogLines.push(line);
    while (backendLogLines.length > MAX_BACKEND_LOG_LINES) {
      backendLogLines.shift();
    }
  }
}

function registerIpcHandlers() {
  if (ipcHandlersRegistered) {
    return;
  }
  if (ALLOWED_IPC_CHANNELS.length !== 2
    || ALLOWED_IPC_CHANNELS[0] !== PICK_VIDEO_FILE_CHANNEL
    || ALLOWED_IPC_CHANNELS[1] !== PICK_MATERIAL_FILES_CHANNEL) {
    throw new Error('ALLOWED_IPC_CHANNELS 与主进程 IPC 注册不一致');
  }
  ipcHandlersRegistered = true;

  ipcMain.handle('sujistudy:pick-video-file', async () => {
    const options = {
      title: '选择视频文件',
      properties: ['openFile', 'multiSelections'],
      filters: [
        {
          name: '视频文件',
          extensions: ALLOWED_VIDEO_EXTENSIONS,
        },
      ],
    };
    const result = mainWindow && !mainWindow.isDestroyed()
      ? await dialog.showOpenDialog(mainWindow, options)
      : await dialog.showOpenDialog(options);
    return result.filePaths || [];
  });

  ipcMain.handle('sujistudy:pick-material-files', async (_event, kind) => {
    const extensions = kind === 'video' ? ALLOWED_VIDEO_EXTENSIONS : ALLOWED_MATERIAL_EXTENSIONS;
    const filterName = kind === 'video' ? '视频文件' : '课程文档与图片';
    const options = {
      title: kind === 'video' ? '选择视频文件' : '选择本地材料（免拷贝）',
      properties: ['openFile', 'multiSelections'],
      filters: [{ name: filterName, extensions }],
    };
    const result = mainWindow && !mainWindow.isDestroyed()
      ? await dialog.showOpenDialog(mainWindow, options)
      : await dialog.showOpenDialog(options);
    return result.filePaths || [];
  });
}

function isAppOriginUrl(rawUrl) {
  if (!origin) {
    return false;
  }
  try {
    return new URL(rawUrl).origin === origin;
  } catch {
    return false;
  }
}

function openExternalHttpUrl(rawUrl) {
  try {
    const parsed = new URL(rawUrl);
    if (parsed.protocol === 'http:' || parsed.protocol === 'https:') {
      void shell.openExternal(rawUrl);
      return true;
    }
  } catch {
    return false;
  }
  return false;
}

function configureWindowNavigation(window) {
  window.webContents.setWindowOpenHandler(({ url }) => {
    if (!isAppOriginUrl(url)) {
      openExternalHttpUrl(url);
    }
    return { action: 'deny' };
  });

  window.webContents.on('will-navigate', (event, url) => {
    if (isAppOriginUrl(url)) {
      return;
    }
    event.preventDefault();
    openExternalHttpUrl(url);
  });
}

function createMainWindow() {
  const iconPath = path.join(__dirname, '..', 'build', 'icon.ico');
  mainWindow = new BrowserWindow({
    width: 1280,
    height: 860,
    minWidth: 960,
    minHeight: 640,
    title: '速吉学习 SujiStudyAI',
    backgroundColor: '#f4f7fa',
    autoHideMenuBar: true,
    icon: fs.existsSync(iconPath) ? iconPath : undefined,
    webPreferences: {
      contextIsolation: true,
      nodeIntegration: false,
      sandbox: true,
      preload: path.join(__dirname, 'preload.js'),
    },
  });

  mainWindow.on('closed', () => {
    mainWindow = null;
  });

  configureWindowNavigation(mainWindow);
  const loadingUrl = `data:text/html;charset=utf-8,${encodeURIComponent(LOADING_HTML)}`;
  void mainWindow.loadURL(loadingUrl).catch(() => {});
  return mainWindow;
}

function startBackend(paths, port, dataDir) {
  fs.mkdirSync(path.join(dataDir, 'tmp'), { recursive: true });
  const spec = buildServerLaunchSpec({
    javaBin: paths.javaBin,
    jarPath: paths.jarPath,
    port,
    dataDir,
    ipcToken,
    clientDistDir: paths.clientDistDir,
    appVersion: app.getVersion(),
  });

  backendProcess = spawn(spec.command, spec.args, {
    env: spec.env,
    windowsHide: true,
    stdio: ['ignore', 'pipe', 'pipe'],
  });

  if (backendProcess.stdout) {
    backendProcess.stdout.on('data', writeBackendLog);
  }
  if (backendProcess.stderr) {
    backendProcess.stderr.on('data', writeBackendLog);
  }
  backendProcess.on('error', (error) => {
    writeBackendLog(`[desktop] 启动 Java 后端失败：${error.message}\n`);
    if (backendProcess && backendProcess.exitCode === null && backendProcess.signalCode === null) {
      backendProcess.exitCode = -1;
    }
  });
  backendProcess.on('exit', (code, signal) => {
    writeBackendLog(`[desktop] Java 后端退出：code=${code}, signal=${signal}\n`);
  });

  return backendProcess;
}

async function startDesktop() {
  try {
    const dataDir = resolveDesktopDataDir();
    const port = await findAvailablePort('127.0.0.1');
    ipcToken = generateIpcToken();
    origin = `http://127.0.0.1:${port}`;
    const paths = resolvePackagedPaths({
      isPackaged: app.isPackaged,
      resourcesPath: process.resourcesPath,
      appDir: path.resolve(__dirname, '..'),
    });

    const logPath = path.join(dataDir, 'logs', 'desktop-backend.log');
    fs.mkdirSync(path.dirname(logPath), { recursive: true });
    backendLogStream = fs.createWriteStream(logPath, { flags: 'a' });
    backendLogStream.on('error', () => {});
    writeBackendLog(`[desktop] 日志文件：${logPath}\n`);
    writeBackendLog(`[desktop] Java：${paths.javaBin}\n`);
    writeBackendLog(`[desktop] JAR：${paths.jarPath}\n`);

    session.defaultSession.webRequest.onBeforeSendHeaders(
      { urls: [`${origin}/*`] },
      (details, callback) => {
        details.requestHeaders['X-Desktop-Token'] = ipcToken;
        callback({ requestHeaders: details.requestHeaders });
      },
    );

    registerIpcHandlers();
    startBackend(paths, port, dataDir);
    createMainWindow();

    await waitForBackendReady({
      origin,
      ipcToken,
      childProcess: backendProcess,
      getLogs: () => backendLogLines.join('\n'),
    });

    if (shutdownStarted) {
      return;
    }
    if (!mainWindow || mainWindow.isDestroyed()) {
      return;
    }
    await mainWindow.loadURL(origin);
  } catch (error) {
    const message = error instanceof Error ? error.message : String(error);
    writeBackendLog(`[desktop] 启动失败：${message}\n`);
    if (!shutdownStarted) {
      dialog.showErrorBox('速吉学习 SujiStudyAI 启动失败', message);
      app.quit();
    }
  }
}

async function shutdownBackendRuntime() {
  try {
    if (origin && ipcToken) {
      await shutdownBackend({
        origin,
        ipcToken,
        childProcess: backendProcess,
      });
    }
  } catch (error) {
    writeBackendLog(`[desktop] 关闭 Java 后端失败：${error instanceof Error ? error.message : String(error)}\n`);
  } finally {
    backendProcess = null;
    if (backendLogStream) {
      const stream = backendLogStream;
      backendLogStream = null;
      stream.end();
    }
  }
}

function handleBeforeQuit(event) {
  if (shutdownCompleted) {
    return;
  }
  event.preventDefault();
  if (shutdownStarted) {
    return;
  }
  shutdownStarted = true;
  void shutdownBackendRuntime().finally(() => {
    shutdownCompleted = true;
    app.quit();
  });
}

const hasSingleInstanceLock = app.requestSingleInstanceLock();

if (!hasSingleInstanceLock) {
  app.quit();
} else {
  app.on('second-instance', () => {
    if (!mainWindow) {
      return;
    }
    if (mainWindow.isMinimized()) {
      mainWindow.restore();
    }
    mainWindow.show();
    mainWindow.focus();
  });

  app.on('window-all-closed', () => {
    if (process.platform !== 'darwin') {
      app.quit();
    }
  });

  app.on('before-quit', handleBeforeQuit);

  app.whenReady().then(startDesktop).catch((error) => {
    const message = error instanceof Error ? error.message : String(error);
    dialog.showErrorBox('速吉学习 SujiStudyAI 启动失败', message);
    app.quit();
  });
}
