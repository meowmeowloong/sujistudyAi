'use strict';

const crypto = require('node:crypto');
const fs = require('node:fs');
const net = require('node:net');
const os = require('node:os');
const path = require('node:path');
const { spawnSync } = require('node:child_process');
const { pathToFileURL } = require('node:url');

const ALLOWED_IPC_CHANNELS = Object.freeze(['sujistudy:pick-video-file', 'sujistudy:pick-material-files']);
const ALLOWED_VIDEO_EXTENSIONS = Object.freeze(['mp4', 'mkv', 'mov', 'avi', 'flv', 'webm', 'm4v']);
const ALLOWED_MATERIAL_EXTENSIONS = Object.freeze([
  'pdf', 'ppt', 'pptx', 'doc', 'docx', 'md', 'markdown', 'txt',
  'png', 'jpg', 'jpeg', 'webp', 'gif', 'bmp', 'zip',
]);

function findAvailablePort(host = '127.0.0.1') {
  return new Promise((resolve, reject) => {
    const server = net.createServer();

    const onError = (error) => {
      server.removeListener('listening', onListening);
      reject(error);
    };

    const onListening = () => {
      server.removeListener('error', onError);
      const address = server.address();
      const port = typeof address === 'object' && address !== null ? address.port : null;
      if (!Number.isInteger(port)) {
        server.close();
        reject(new Error('无法获取本机空闲端口'));
        return;
      }
      server.close((closeError) => {
        if (closeError) {
          reject(closeError);
          return;
        }
        resolve(port);
      });
    };

    server.once('error', onError);
    server.once('listening', onListening);
    server.listen({ host, port: 0 });
  });
}

function generateIpcToken(bytes = 32) {
  return crypto.randomBytes(bytes).toString('hex');
}

function resolveDesktopDataDir({ env = process.env, homedir = os.homedir(), platform = process.platform } = {}) {
  const configured = env && typeof env.SUJISTUDY_DESKTOP_DATA_DIR === 'string'
    ? env.SUJISTUDY_DESKTOP_DATA_DIR.trim()
    : '';
  if (configured) {
    return configured;
  }

  const localAppData = env && typeof env.LOCALAPPDATA === 'string'
    ? env.LOCALAPPDATA.trim()
    : '';
  if (platform === 'win32' && localAppData) {
    return path.join(localAppData, 'SujiStudyAI');
  }

  return path.join(homedir, '.sujistudy');
}

function resolvePackagedPaths({
  isPackaged,
  resourcesPath,
  appDir,
  existsSync = fs.existsSync,
  readdirSync = fs.readdirSync,
  readlinkSync = fs.readlinkSync,
  realpathSync = fs.realpathSync,
  platform = process.platform,
  env = process.env,
} = {}) {
  const currentPlatform = platform || process.platform;
  const environment = env || {};
  const appDirectory = appDir || '';

  const exists = (candidate) => {
    try {
      return Boolean(existsSync(candidate));
    } catch {
      return false;
    }
  };

  const resolveResourcesPaths = (root) => {
    const binDir = path.join(root, 'jre', 'bin');
    const javaNames = currentPlatform === 'win32'
      ? ['javaw.exe', 'java.exe', 'java']
      : ['java', 'javaw.exe', 'java.exe'];
    let javaBin = path.join(binDir, javaNames[0]);
    for (const name of javaNames) {
      const candidate = path.join(binDir, name);
      if (exists(candidate)) {
        javaBin = candidate;
        break;
      }
    }
    return {
      javaBin,
      jarPath: path.join(root, 'app.jar'),
      clientDistDir: path.join(root, 'client'),
    };
  };

  if (isPackaged) {
    const packagedRoot = resourcesPath || process.resourcesPath || path.join(appDirectory, 'resources');
    return resolveResourcesPaths(packagedRoot);
  }

  const forceDevBuild = !isPackaged && environment.SUJISTUDY_DESKTOP_DEV_MODE === '1';
  const devResourcesRoot = path.join(appDirectory, 'resources');
  const devResourcesJar = path.join(devResourcesRoot, 'app.jar');
  if (!forceDevBuild && exists(devResourcesJar)) {
    return resolveResourcesPaths(devResourcesRoot);
  }

  const javaHome = typeof environment.JAVA_HOME === 'string' ? environment.JAVA_HOME.trim() : '';
  let javaBin = currentPlatform === 'win32' ? 'javaw' : 'java';
  if (javaHome) {
    const binDir = path.join(javaHome, 'bin');
    const javaNames = currentPlatform === 'win32' ? ['javaw.exe', 'java.exe'] : ['java'];
    for (const name of javaNames) {
      const candidate = path.join(binDir, name);
      if (exists(candidate)) {
        javaBin = candidate;
        break;
      }
    }
  }

  const serverTargetDir = path.join(appDirectory, '..', 'server', 'target');
  let jarPath = path.join(serverTargetDir, 'sujistudy-server-0.0.1-SNAPSHOT.jar');
  try {
    const entries = readdirSync(serverTargetDir) || [];
    const jarNames = entries
      .map((entry) => String(entry))
      .filter((name) => /^sujistudy-server-.*\.jar$/.test(name) && !name.endsWith('.original'))
      .sort()
      .reverse();
    if (jarNames.length > 0) {
      jarPath = path.join(serverTargetDir, jarNames[0]);
    }
  } catch {
    jarPath = path.join(serverTargetDir, 'sujistudy-server-0.0.1-SNAPSHOT.jar');
  }

  const clientDistPath = path.join(appDirectory, '..', 'client', 'dist');
  let clientDistDir = clientDistPath;
  if (exists(clientDistPath)) {
    try {
      clientDistDir = realpathSync(clientDistPath);
    } catch {
      try {
        const linkTarget = typeof readlinkSync === 'function' ? readlinkSync(clientDistPath) : '';
        if (linkTarget) {
          const linkedPath = path.resolve(path.dirname(clientDistPath), String(linkTarget));
          if (exists(linkedPath)) {
            clientDistDir = linkedPath;
          }
        }
      } catch {
        clientDistDir = clientDistPath;
      }
    }
  }

  return { javaBin, jarPath, clientDistDir };
}

function buildServerLaunchSpec({
  javaBin,
  jarPath,
  port,
  dataDir,
  ipcToken,
  clientDistDir,
  appVersion,
  extraEnv = {},
  baseEnv = process.env,
}) {
  let staticLocations = 'classpath:/static/';
  if (typeof clientDistDir === 'string' && clientDistDir.trim() !== '') {
    const fileUrl = pathToFileURL(path.resolve(clientDistDir)).href;
    staticLocations = `${fileUrl.replace(/\/?$/, '/')},classpath:/static/`;
  }
  const tmpDir = path.join(dataDir, 'tmp');
  const normalizedVersion = typeof appVersion === 'string' ? appVersion.trim() : '';

  return {
    command: javaBin,
    args: [
      '-Xms128m',
      '-Xmx1024m',
      '-Dfile.encoding=UTF-8',
      '-Djava.io.tmpdir=' + tmpDir,
      '-jar',
      jarPath,
      '--spring.profiles.active=desktop',
      `--server.port=${String(port)}`,
      '--server.address=127.0.0.1',
      `--spring.web.resources.static-locations=${staticLocations}`,
    ],
    env: {
      ...baseEnv,
      ...extraEnv,
      ...(normalizedVersion ? { SUJISTUDY_APP_VERSION: normalizedVersion } : {}),
      SUJISTUDY_DESKTOP_DATA_DIR: dataDir,
      SUJISTUDY_DESKTOP_IPC_TOKEN: ipcToken,
      SUJISTUDY_SERVER_ADDRESS: '127.0.0.1',
    },
  };
}

function hasExited(childProcess) {
  return Boolean(childProcess)
    && (childProcess.exitCode != null || childProcess.signalCode != null);
}

function readLogTail(getLogs) {
  if (typeof getLogs !== 'function') {
    return '';
  }
  try {
    const value = getLogs();
    if (Array.isArray(value)) {
      return value.join('\n').split('\n').slice(-80).join('\n').trim();
    }
    if (value == null) {
      return '';
    }
    return String(value).trim().split('\n').slice(-80).join('\n');
  } catch {
    return '';
  }
}

function createBackendExitError(childProcess, getLogs, eventCode, eventSignal) {
  const exitCode = eventCode !== undefined ? eventCode : (childProcess ? childProcess.exitCode : null);
  const signalCode = eventSignal !== undefined ? eventSignal : (childProcess ? childProcess.signalCode : null);
  const logTail = readLogTail(getLogs);
  const details = `exitCode=${exitCode == null ? 'null' : String(exitCode)}, signalCode=${signalCode == null ? 'null' : String(signalCode)}`;
  const message = `桌面后端进程在就绪前退出（${details}）`;
  return new Error(logTail ? `${message}\n最近日志：\n${logTail}` : message);
}

function createBackendTimeoutError(timeoutMs, getLogs) {
  const logTail = readLogTail(getLogs);
  const message = `等待桌面后端就绪超时（${timeoutMs}ms）`;
  return new Error(logTail ? `${message}\n最近日志：\n${logTail}` : message);
}

function removeExitListener(childProcess, listener) {
  if (!childProcess || !listener) {
    return;
  }
  if (typeof childProcess.removeListener === 'function') {
    childProcess.removeListener('exit', listener);
  } else if (typeof childProcess.off === 'function') {
    childProcess.off('exit', listener);
  }
}

function waitForBackendReady({
  origin,
  ipcToken,
  timeoutMs = 45000,
  intervalMs = 250,
  childProcess,
  fetchImpl = fetch,
  getLogs,
}) {
  return new Promise((resolve, reject) => {
    if (hasExited(childProcess)) {
      reject(createBackendExitError(childProcess, getLogs));
      return;
    }

    let settled = false;
    let timer = null;
    let exitListener = null;
    const deadline = Date.now() + Math.max(0, Number(timeoutMs) || 0);
    const pollInterval = Math.max(0, Number(intervalMs) || 0);

    const finish = (error) => {
      if (settled) {
        return;
      }
      settled = true;
      if (timer !== null) {
        clearTimeout(timer);
        timer = null;
      }
      removeExitListener(childProcess, exitListener);
      if (error) {
        reject(error);
      } else {
        resolve();
      }
    };

    if (childProcess && typeof childProcess.once === 'function') {
      exitListener = (code, signal) => {
        finish(createBackendExitError(childProcess, getLogs, code, signal));
      };
      childProcess.once('exit', exitListener);
    } else if (childProcess && typeof childProcess.on === 'function') {
      exitListener = (code, signal) => {
        finish(createBackendExitError(childProcess, getLogs, code, signal));
      };
      childProcess.on('exit', exitListener);
    }

    const scheduleNext = () => {
      if (settled) {
        return;
      }
      if (hasExited(childProcess)) {
        finish(createBackendExitError(childProcess, getLogs));
        return;
      }
      const remaining = deadline - Date.now();
      if (remaining <= 0) {
        finish(createBackendTimeoutError(timeoutMs, getLogs));
        return;
      }
      timer = setTimeout(() => {
        timer = null;
        void poll();
      }, Math.min(pollInterval, remaining));
    };

    const poll = async () => {
      if (settled) {
        return;
      }
      if (hasExited(childProcess)) {
        finish(createBackendExitError(childProcess, getLogs));
        return;
      }
      if (Date.now() >= deadline) {
        finish(createBackendTimeoutError(timeoutMs, getLogs));
        return;
      }

      try {
        const response = await fetchImpl(`${origin}/api/setup/status`, {
          headers: { 'X-Desktop-Token': ipcToken },
        });
        if (settled) {
          return;
        }
        if (hasExited(childProcess)) {
          finish(createBackendExitError(childProcess, getLogs));
          return;
        }
        if (response && response.ok) {
          finish();
          return;
        }
      } catch {
        if (settled) {
          return;
        }
        if (hasExited(childProcess)) {
          finish(createBackendExitError(childProcess, getLogs));
          return;
        }
      }
      scheduleNext();
    };

    void poll();
  });
}

function defaultKillTree(pid) {
  if (process.platform === 'win32') {
    return spawnSync('taskkill', ['/PID', String(pid), '/T', '/F'], { windowsHide: true });
  }
  return process.kill(pid, 'SIGKILL');
}

function waitForChildExit(childProcess, timeoutMs) {
  return new Promise((resolve) => {
    if (hasExited(childProcess)) {
      resolve(true);
      return;
    }

    let settled = false;
    let timer = null;
    let exitListener = null;

    const cleanup = () => {
      if (timer !== null) {
        clearTimeout(timer);
        timer = null;
      }
      removeExitListener(childProcess, exitListener);
    };

    const complete = (exited) => {
      if (settled) {
        return;
      }
      settled = true;
      cleanup();
      resolve(exited);
    };

    exitListener = () => {
      complete(true);
    };
    if (childProcess && typeof childProcess.once === 'function') {
      childProcess.once('exit', exitListener);
    } else if (childProcess && typeof childProcess.on === 'function') {
      childProcess.on('exit', exitListener);
    }

    if (hasExited(childProcess)) {
      complete(true);
      return;
    }

    const waitMs = Math.max(0, Number(timeoutMs) || 0);
    timer = setTimeout(() => {
      complete(hasExited(childProcess));
    }, waitMs);
  });
}

async function shutdownBackend({
  origin,
  ipcToken,
  childProcess,
  timeoutMs = 4000,
  fetchImpl = fetch,
  killTreeImpl = defaultKillTree,
}) {
  if (!childProcess || hasExited(childProcess)) {
    return { graceful: true, forced: false };
  }

  let exitObserved = false;
  const observeExit = () => {
    exitObserved = true;
  };
  if (typeof childProcess.once === 'function') {
    childProcess.once('exit', observeExit);
  } else if (typeof childProcess.on === 'function') {
    childProcess.on('exit', observeExit);
  }

  const controller = new AbortController();
  const requestTimeoutMs = Math.max(0, Math.min(1500, Number(timeoutMs) || 0));
  let abortTimer = null;
  let onAbort = null;
  const abortPromise = new Promise((_, reject) => {
    onAbort = () => reject(new Error('桌面后端关停请求超时'));
    controller.signal.addEventListener('abort', onAbort, { once: true });
  });

  abortTimer = setTimeout(() => {
    controller.abort();
  }, requestTimeoutMs);

  try {
    await Promise.race([
      Promise.resolve().then(() => fetchImpl(`${origin}/api/desktop/shutdown`, {
        method: 'POST',
        headers: { 'X-Desktop-Token': ipcToken },
        signal: controller.signal,
      })),
      abortPromise,
    ]);
  } catch {
    // 网络错误与请求超时都继续等待进程退出。
  } finally {
    if (abortTimer !== null) {
      clearTimeout(abortTimer);
    }
    if (onAbort) {
      controller.signal.removeEventListener('abort', onAbort);
    }
  }

  const cleanupExitObserver = () => {
    removeExitListener(childProcess, observeExit);
  };

  if (exitObserved || hasExited(childProcess)) {
    cleanupExitObserver();
    return { graceful: true, forced: false };
  }

  const exited = await waitForChildExit(childProcess, timeoutMs);
  cleanupExitObserver();
  if (exited || hasExited(childProcess)) {
    return { graceful: true, forced: false };
  }

  try {
    killTreeImpl(childProcess.pid);
  } catch {
    // 目标进程在强杀前已经退出时忽略错误。
  }
  return { graceful: false, forced: true };
}

module.exports = {
  ALLOWED_IPC_CHANNELS,
  ALLOWED_VIDEO_EXTENSIONS,
  ALLOWED_MATERIAL_EXTENSIONS,
  findAvailablePort,
  generateIpcToken,
  resolveDesktopDataDir,
  resolvePackagedPaths,
  buildServerLaunchSpec,
  waitForBackendReady,
  shutdownBackend,
};
