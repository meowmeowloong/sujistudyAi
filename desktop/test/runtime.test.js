'use strict';

const test = require('node:test');
const assert = require('node:assert/strict');
const { EventEmitter } = require('node:events');
const fs = require('node:fs');
const net = require('node:net');
const os = require('node:os');
const path = require('node:path');
const { pathToFileURL } = require('node:url');

const {
  ALLOWED_IPC_CHANNELS,
  ALLOWED_VIDEO_EXTENSIONS,
  buildServerLaunchSpec,
  findAvailablePort,
  generateIpcToken,
  resolveDesktopDataDir,
  resolvePackagedPaths,
  shutdownBackend,
  waitForBackendReady,
} = require('../src/runtime');

function makeFakeChild(overrides = {}) {
  const child = new EventEmitter();
  child.pid = 43210;
  child.exitCode = null;
  child.signalCode = null;
  return Object.assign(child, overrides);
}

test('runtime constants stay on the minimal whitelist', () => {
  assert.deepEqual([...ALLOWED_IPC_CHANNELS], ['sujistudy:pick-video-file', 'sujistudy:pick-material-files']);
  assert.deepEqual([...ALLOWED_VIDEO_EXTENSIONS], ['mp4', 'mkv', 'mov', 'avi', 'flv', 'webm', 'm4v']);
  assert.ok(Object.isFrozen(ALLOWED_IPC_CHANNELS));
  assert.ok(Object.isFrozen(ALLOWED_VIDEO_EXTENSIONS));
});

test('findAvailablePort returns a free loopback port that can be bound again', async () => {
  const port = await findAvailablePort('127.0.0.1');
  assert.ok(Number.isInteger(port));
  assert.ok(port > 0 && port <= 65535);

  const probe = net.createServer();
  await new Promise((resolve, reject) => {
    probe.once('error', reject);
    probe.listen(port, '127.0.0.1', resolve);
  });
  await new Promise((resolve, reject) => {
    probe.close((error) => (error ? reject(error) : resolve()));
  });
});

test('generateIpcToken returns random hex tokens with configurable byte length', () => {
  const token = generateIpcToken();
  assert.match(token, /^[0-9a-f]{64}$/);
  assert.match(generateIpcToken(8), /^[0-9a-f]{16}$/);
  assert.notEqual(token, generateIpcToken());
});

test('resolveDesktopDataDir prioritizes override, Windows LOCALAPPDATA, then home fallback', () => {
  const customDir = path.join(os.tmpdir(), 'sujistudy-custom-data');
  assert.equal(
    resolveDesktopDataDir({
      env: { SUJISTUDY_DESKTOP_DATA_DIR: `  ${customDir}  `, LOCALAPPDATA: path.join(os.tmpdir(), 'ignored') },
      homedir: path.join(os.tmpdir(), 'home'),
      platform: 'win32',
    }),
    customDir,
  );

  const localAppData = path.join(os.tmpdir(), 'AppData', 'Local');
  assert.equal(
    resolveDesktopDataDir({
      env: { LOCALAPPDATA: localAppData },
      homedir: path.join(os.tmpdir(), 'home'),
      platform: 'win32',
    }),
    path.join(localAppData, 'SujiStudyAI'),
  );

  const homeDir = path.join(os.tmpdir(), 'home');
  assert.equal(
    resolveDesktopDataDir({
      env: { SUJISTUDY_DESKTOP_DATA_DIR: '   ', LOCALAPPDATA: localAppData },
      homedir: homeDir,
      platform: 'linux',
    }),
    path.join(homeDir, '.sujistudy'),
  );
  assert.equal(
    resolveDesktopDataDir({
      env: {},
      homedir: homeDir,
      platform: 'win32',
    }),
    path.join(homeDir, '.sujistudy'),
  );
});

test('resolvePackagedPaths selects packaged jre, app.jar and client resources', () => {
  const tempRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'sujistudy-desktop-packaged-'));
  try {
    const resourcesPath = path.join(tempRoot, 'resources');
    const jreBin = path.join(resourcesPath, 'jre', 'bin');
    fs.mkdirSync(jreBin, { recursive: true });
    fs.mkdirSync(path.join(resourcesPath, 'client'), { recursive: true });
    fs.writeFileSync(path.join(resourcesPath, 'app.jar'), 'jar');
    fs.writeFileSync(path.join(jreBin, 'javaw.exe'), '');
    fs.writeFileSync(path.join(jreBin, 'java.exe'), '');

    const paths = resolvePackagedPaths({
      isPackaged: true,
      resourcesPath,
      appDir: path.join(tempRoot, 'app'),
      platform: 'win32',
    });

    assert.equal(paths.javaBin, path.join(jreBin, 'javaw.exe'));
    assert.equal(paths.jarPath, path.join(resourcesPath, 'app.jar'));
    assert.equal(paths.clientDistDir, path.join(resourcesPath, 'client'));

    fs.rmSync(path.join(jreBin, 'javaw.exe'));
    const fallbackJava = resolvePackagedPaths({
      isPackaged: true,
      resourcesPath,
      appDir: path.join(tempRoot, 'app'),
      platform: 'win32',
    });
    assert.equal(fallbackJava.javaBin, path.join(jreBin, 'java.exe'));
  } finally {
    fs.rmSync(tempRoot, { recursive: true, force: true });
  }
});

test('resolvePackagedPaths prefers desktop/resources app.jar in development', () => {
  const repoRoot = path.join(os.tmpdir(), 'sujistudy-dev-resources-repo');
  const desktopDir = path.join(repoRoot, 'desktop');
  const resourcesDir = path.join(desktopDir, 'resources');
  const existing = new Set([
    path.join(resourcesDir, 'app.jar'),
    path.join(resourcesDir, 'jre', 'bin', 'javaw.exe'),
  ]);

  const paths = resolvePackagedPaths({
    isPackaged: false,
    resourcesPath: path.join(repoRoot, 'unused'),
    appDir: desktopDir,
    platform: 'win32',
    env: { JAVA_HOME: path.join(repoRoot, 'jdk17') },
    existsSync: (candidate) => existing.has(candidate),
    readdirSync: () => {
      throw new Error('should not scan server target');
    },
    realpathSync: (candidate) => {
      throw new Error(`should not resolve realpath: ${candidate}`);
    },
  });

  assert.equal(paths.javaBin, path.join(resourcesDir, 'jre', 'bin', 'javaw.exe'));
  assert.equal(paths.jarPath, path.join(resourcesDir, 'app.jar'));
  assert.equal(paths.clientDistDir, path.join(resourcesDir, 'client'));
});

test('resolvePackagedPaths skips desktop/resources when SUJISTUDY_DESKTOP_DEV_MODE is 1', () => {
  const tempRoot = fs.mkdtempSync(path.join(os.tmpdir(), 'sujistudy-desktop-devmode-'));
  try {
    const appDir = path.join(tempRoot, 'desktop');
    const resourcesDir = path.join(appDir, 'resources');
    const serverTargetDir = path.join(tempRoot, 'server', 'target');
    const clientDistDir = path.join(tempRoot, 'client', 'dist');
    const javaBinDir = path.join(tempRoot, 'jdk', 'bin');
    fs.mkdirSync(resourcesDir, { recursive: true });
    fs.mkdirSync(serverTargetDir, { recursive: true });
    fs.mkdirSync(clientDistDir, { recursive: true });
    fs.mkdirSync(javaBinDir, { recursive: true });
    fs.writeFileSync(path.join(resourcesDir, 'app.jar'), 'old-jar');
    fs.writeFileSync(path.join(serverTargetDir, 'sujistudy-server-0.0.1-SNAPSHOT.jar'), 'dev-jar');
    fs.writeFileSync(path.join(javaBinDir, 'javaw.exe'), '');

    const paths = resolvePackagedPaths({
      isPackaged: false,
      appDir,
      platform: 'win32',
      env: { SUJISTUDY_DESKTOP_DEV_MODE: '1', JAVA_HOME: path.join(tempRoot, 'jdk') },
    });

    assert.equal(paths.javaBin, path.join(javaBinDir, 'javaw.exe'));
    assert.equal(paths.jarPath, path.join(serverTargetDir, 'sujistudy-server-0.0.1-SNAPSHOT.jar'));
    assert.equal(paths.clientDistDir, fs.realpathSync(clientDistDir));
  } finally {
    fs.rmSync(tempRoot, { recursive: true, force: true });
  }
});

test('resolvePackagedPaths falls back to JAVA_HOME, server target jar and real client dist', () => {
  const repoRoot = path.join(os.tmpdir(), 'sujistudy-dev-fallback-repo');
  const desktopDir = path.join(repoRoot, 'desktop');
  const jdkHome = path.join(repoRoot, 'jdk17');
  const javaBin = path.join(jdkHome, 'bin', 'javaw.exe');
  const serverTarget = path.join(repoRoot, 'server', 'target');
  const serverJar = path.join(serverTarget, 'sujistudy-server-0.0.1-SNAPSHOT.jar');
  const clientDist = path.join(repoRoot, 'client', 'dist');
  const physicalClientDist = path.join(repoRoot, 'physical-client', 'dist');
  const existing = new Set([javaBin, serverJar, clientDist]);

  const paths = resolvePackagedPaths({
    isPackaged: false,
    resourcesPath: path.join(repoRoot, 'unused'),
    appDir: desktopDir,
    platform: 'win32',
    env: { JAVA_HOME: jdkHome },
    existsSync: (candidate) => existing.has(candidate),
    readdirSync: (directory) => {
      assert.equal(directory, serverTarget);
      return ['sujistudy-server-0.0.1-SNAPSHOT.jar.original', 'sujistudy-server-0.0.1-SNAPSHOT.jar'];
    },
    realpathSync: (candidate) => {
      assert.equal(candidate, clientDist);
      return physicalClientDist;
    },
  });

  assert.equal(paths.javaBin, javaBin);
  assert.equal(paths.jarPath, serverJar);
  assert.equal(paths.clientDistDir, physicalClientDist);

  const fallback = resolvePackagedPaths({
    isPackaged: false,
    appDir: desktopDir,
    platform: 'win32',
    env: {},
    existsSync: () => false,
    readdirSync: () => {
      throw new Error('missing target directory');
    },
    realpathSync: (candidate) => candidate,
  });
  assert.equal(fallback.javaBin, 'javaw');
  assert.equal(fallback.jarPath, path.join(desktopDir, '..', 'server', 'target', 'sujistudy-server-0.0.1-SNAPSHOT.jar'));
  assert.equal(fallback.clientDistDir, path.join(desktopDir, '..', 'client', 'dist'));

  const linuxFallback = resolvePackagedPaths({
    isPackaged: false,
    appDir: desktopDir,
    platform: 'linux',
    env: {},
    existsSync: () => false,
    readdirSync: () => [],
    realpathSync: (candidate) => candidate,
  });
  assert.equal(linuxFallback.javaBin, 'java');
});

test('buildServerLaunchSpec builds backend args, static locations and secure env', () => {
  const clientDistDir = path.join(os.tmpdir(), 'sujistudy client dist');
  const javaBin = path.join(os.tmpdir(), 'jdk17', 'bin', 'javaw.exe');
  const jarPath = path.join(os.tmpdir(), 'desktop', 'resources', 'app.jar');
  const dataDir = path.join(os.tmpdir(), 'SujiStudyAI');

  const spec = buildServerLaunchSpec({
    javaBin,
    jarPath,
    port: 45678,
    dataDir,
    ipcToken: 'ipc-token-value',
    clientDistDir,
    appVersion: '1.0.19',
    extraEnv: { EXTRA_FLAG: 'yes', SUJISTUDY_SERVER_ADDRESS: '0.0.0.0' },
    baseEnv: { BASE_FLAG: 'keep', SUJISTUDY_DESKTOP_IPC_TOKEN: 'stale', SUJISTUDY_APP_VERSION: '0.9.0' },
  });

  assert.equal(spec.command, javaBin);
  const expectedFileUrl = pathToFileURL(path.resolve(clientDistDir)).href;
  const expectedStaticLocations = `${expectedFileUrl.replace(/\/?$/, '/')},classpath:/static/`;
  assert.deepEqual(spec.args, [
    '-Xms128m',
    '-Xmx1024m',
    '-Dfile.encoding=UTF-8',
    '-Djava.io.tmpdir=' + path.join(dataDir, 'tmp'),
    '-jar',
    jarPath,
    '--spring.profiles.active=desktop',
    '--server.port=45678',
    '--server.address=127.0.0.1',
    `--spring.web.resources.static-locations=${expectedStaticLocations}`,
  ]);
  const staticArg = spec.args.find((arg) => arg.startsWith('--spring.web.resources.static-locations='));
  assert.ok(staticArg.includes('file:'));
  assert.ok(staticArg.endsWith('/,classpath:/static/'));

  assert.equal(spec.env.BASE_FLAG, 'keep');
  assert.equal(spec.env.EXTRA_FLAG, 'yes');
  assert.equal(spec.env.SUJISTUDY_APP_VERSION, '1.0.19');
  assert.equal(spec.env.SUJISTUDY_DESKTOP_DATA_DIR, dataDir);
  assert.equal(spec.env.SUJISTUDY_DESKTOP_IPC_TOKEN, 'ipc-token-value');
  assert.equal(spec.env.SUJISTUDY_SERVER_ADDRESS, '127.0.0.1');

  const withoutClient = buildServerLaunchSpec({
    javaBin,
    jarPath,
    port: 4000,
    dataDir,
    ipcToken: 'token',
    clientDistDir: '   ',
    baseEnv: {},
  });
  assert.ok(withoutClient.args.includes('--spring.web.resources.static-locations=classpath:/static/'));
});

test('waitForBackendReady retries with X-Desktop-Token until the status endpoint succeeds', async () => {
  const child = makeFakeChild();
  const calls = [];

  await waitForBackendReady({
    origin: 'http://127.0.0.1:4321',
    ipcToken: 'test-ipc-token',
    timeoutMs: 500,
    intervalMs: 5,
    childProcess: child,
    fetchImpl: async (url, init) => {
      calls.push({ url, init });
      if (calls.length === 1) {
        throw new Error('connect ECONNREFUSED');
      }
      if (calls.length === 2) {
        return { ok: false, status: 503 };
      }
      return { ok: true, status: 200 };
    },
    getLogs: () => '',
  });

  assert.equal(calls.length, 3);
  for (const call of calls) {
    assert.equal(call.url, 'http://127.0.0.1:4321/api/setup/status');
    assert.equal(call.init.headers['X-Desktop-Token'], 'test-ipc-token');
  }
  assert.equal(child.listenerCount('exit'), 0);
});

test('waitForBackendReady fails immediately for an already exited backend with log tail', async () => {
  const child = makeFakeChild({ exitCode: 137, signalCode: 'SIGKILL' });
  let fetchCalled = false;

  await assert.rejects(
    waitForBackendReady({
      origin: 'http://127.0.0.1:4321',
      ipcToken: 'token',
      timeoutMs: 2000,
      intervalMs: 10,
      childProcess: child,
      fetchImpl: async () => {
        fetchCalled = true;
        return { ok: true };
      },
      getLogs: () => '启动日志第一行\n日志尾部：数据库初始化失败',
    }),
    (error) => {
      assert.match(error.message, /退出/);
      assert.match(error.message, /exitCode=137/);
      assert.match(error.message, /signalCode=SIGKILL/);
      assert.match(error.message, /日志尾部：数据库初始化失败/);
      return true;
    },
  );
  assert.equal(fetchCalled, false);
});

test('waitForBackendReady fails immediately when the backend exits during polling', async () => {
  const child = makeFakeChild({ pid: 7777 });
  let fetchCount = 0;
  const startedAt = Date.now();

  const waitPromise = waitForBackendReady({
    origin: 'http://127.0.0.1:4321',
    ipcToken: 'token',
    timeoutMs: 5000,
    intervalMs: 1000,
    childProcess: child,
    fetchImpl: async () => {
      fetchCount += 1;
      return { ok: false, status: 503 };
    },
    getLogs: () => '最近日志尾部：Java 进程崩溃',
  });

  setTimeout(() => {
    child.exitCode = 1;
    child.emit('exit', 1, null);
  }, 15);

  await assert.rejects(waitPromise, (error) => {
    assert.match(error.message, /退出/);
    assert.match(error.message, /exitCode=1/);
    assert.match(error.message, /Java 进程崩溃/);
    return true;
  });
  assert.equal(fetchCount, 1);
  assert.ok(Date.now() - startedAt < 1000);
  assert.equal(child.listenerCount('exit'), 0);
});

test('shutdownBackend prefers graceful HTTP shutdown and waits for exit event', async () => {
  const child = makeFakeChild({ pid: 24680 });
  let captured = null;
  let killCalled = false;

  const result = await shutdownBackend({
    origin: 'http://127.0.0.1:4567',
    ipcToken: 'shutdown-token',
    childProcess: child,
    timeoutMs: 500,
    fetchImpl: async (url, init) => {
      captured = { url, init };
      setTimeout(() => {
        child.exitCode = 0;
        child.emit('exit', 0, null);
      }, 10);
      return { ok: true };
    },
    killTreeImpl: () => {
      killCalled = true;
    },
  });

  assert.deepEqual(result, { graceful: true, forced: false });
  assert.equal(killCalled, false);
  assert.equal(captured.url, 'http://127.0.0.1:4567/api/desktop/shutdown');
  assert.equal(captured.init.method, 'POST');
  assert.equal(captured.init.headers['X-Desktop-Token'], 'shutdown-token');
  assert.ok(captured.init.signal);
  assert.equal(child.listenerCount('exit'), 0);

  let fetchCalled = false;
  const alreadyExited = await shutdownBackend({
    origin: 'http://127.0.0.1:4567',
    ipcToken: 'shutdown-token',
    childProcess: makeFakeChild({ exitCode: 0 }),
    timeoutMs: 50,
    fetchImpl: async () => {
      fetchCalled = true;
      return { ok: true };
    },
    killTreeImpl: () => {},
  });
  assert.deepEqual(alreadyExited, { graceful: true, forced: false });
  assert.equal(fetchCalled, false);
});

test('shutdownBackend forces the process tree after the exit timeout', async () => {
  const child = makeFakeChild({ pid: 13579 });
  let killedPid = null;

  const result = await shutdownBackend({
    origin: 'http://127.0.0.1:4567',
    ipcToken: 'shutdown-token',
    childProcess: child,
    timeoutMs: 60,
    fetchImpl: async () => ({ ok: true }),
    killTreeImpl: (pid) => {
      killedPid = pid;
    },
  });

  assert.deepEqual(result, { graceful: false, forced: true });
  assert.equal(killedPid, 13579);
  assert.equal(child.listenerCount('exit'), 0);
});

test('preload and main keep sandboxed webPreferences and a strict IPC channel whitelist', () => {
  const srcDir = path.join(__dirname, '..', 'src');
  const mainSource = fs.readFileSync(path.join(srcDir, 'main.js'), 'utf8');
  const preloadSource = fs.readFileSync(path.join(srcDir, 'preload.js'), 'utf8');

  assert.match(mainSource, /contextIsolation:\s*true/);
  assert.match(mainSource, /nodeIntegration:\s*false/);
  assert.match(mainSource, /sandbox:\s*true/);
  assert.match(mainSource, /autoHideMenuBar:\s*true/);
  assert.match(mainSource, /windowsHide:\s*true/);
  assert.match(mainSource, /setWindowOpenHandler/);
  assert.match(mainSource, /will-navigate/);
  assert.match(mainSource, /shell\.openExternal/);
  assert.match(mainSource, /before-quit/);
  assert.match(mainSource, /shutdownBackend/);
  assert.match(mainSource, /desktop-backend\.log/);
  assert.match(mainSource, /MAX_BACKEND_LOG_LINES\s*=\s*80/);
  assert.match(mainSource, /ALLOWED_IPC_CHANNELS/);
  assert.doesNotMatch(mainSource, /contextIsolation:\s*false/);
  assert.doesNotMatch(mainSource, /nodeIntegration:\s*true/);
  assert.doesNotMatch(mainSource, /sandbox:\s*false/);
  assert.doesNotMatch(mainSource, /webSecurity:\s*false/);

  const exposedGlobals = [...preloadSource.matchAll(/contextBridge\.exposeInMainWorld\(\s*['"]([^'"]+)['"]/g)]
    .map((match) => match[1]);
  assert.deepEqual(exposedGlobals, ['sujistudyDesktop']);
  assert.match(preloadSource, /Object\.freeze\(/);
  assert.doesNotMatch(preloadSource, /(?:node:fs|node:child_process|require\(['"]fs['"]\)|require\(['"]child_process['"]\))/);
  assert.doesNotMatch(preloadSource, /ipcRenderer\.(?:send|sendSync|on|once|removeListener|removeAllListeners|emit)\(/);
  assert.doesNotMatch(preloadSource, /\b(?:window\.require|globalThis\.|process\.)/);
  const preloadIpcMethods = [...preloadSource.matchAll(/ipcRenderer\.([A-Za-z]+)/g)]
    .map((match) => match[1]);
  assert.deepEqual(preloadIpcMethods, ['invoke', 'invoke']);

  const mainChannels = [...mainSource.matchAll(/ipcMain\.handle\(\s*['"]([^'"]+)['"]/g)]
    .map((match) => match[1]);
  const preloadChannels = [...preloadSource.matchAll(/ipcRenderer\.invoke\(\s*['"]([^'"]+)['"]/g)]
    .map((match) => match[1]);
  assert.deepEqual(mainChannels, [...ALLOWED_IPC_CHANNELS]);
  assert.deepEqual(preloadChannels, [...ALLOWED_IPC_CHANNELS]);
  assert.equal(mainChannels.length, 2);
  assert.equal(preloadChannels.length, 2);
  assert.doesNotMatch(mainSource, /\bipcMain\.(?:on|once|handleOnce|addListener)\(/);
});

test('loading page uses sky-blue gradient without legacy mint tint', () => {
  const mainSource = fs.readFileSync(path.join(__dirname, '..', 'src', 'main.js'), 'utf8');
  assert.match(mainSource, /radial-gradient\(circle at 20% 20%, #c8dcff, #f4f7fa 55%, #9bbcff\)/);
  assert.doesNotMatch(mainSource, /#eef7f3/i);
});

test('pick-video-file dialog supports multi-selection and returns picked paths', () => {
  const mainSource = fs.readFileSync(path.join(__dirname, '..', 'src', 'main.js'), 'utf8');
  assert.match(mainSource, /properties:\s*\['openFile',\s*'multiSelections'\]/);
  assert.match(mainSource, /ALLOWED_VIDEO_EXTENSIONS/);
  assert.match(mainSource, /return result\.filePaths\s*\|\|\s*\[\]/);
});
