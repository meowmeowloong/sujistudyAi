import { useState } from 'react';
import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import {
  ApiError,
  fetchIlearnCaptchaBlob,
  getIlearnImportJob,
  getIlearnSession,
  getToken,
  listIlearnCourseRecords,
  listIlearnCourses,
  listIlearnTerms,
  loginIlearn,
  logoutIlearn,
  pollIlearnQrLogin,
  requestIlearnWechatCode,
  setToken,
  startIlearnImport,
  startIlearnQrLogin,
  verifyIlearnLogin,
} from '../api';
import type {
  IlearnCourse,
  IlearnImportJobView,
  IlearnRecord,
  IlearnSessionView,
  IlearnTerm,
  Material,
} from '../api';
import IlearnImportModal from './IlearnImportModal';
import { ToastProvider } from './Toast';

vi.mock('../api', async (importOriginal) => ({
  ...await importOriginal<typeof import('../api')>(),
  fetchIlearnCaptchaBlob: vi.fn(),
  getIlearnImportJob: vi.fn(),
  getIlearnSession: vi.fn(),
  listIlearnCourseRecords: vi.fn(),
  listIlearnCourses: vi.fn(),
  listIlearnTerms: vi.fn(),
  loginIlearn: vi.fn(),
  logoutIlearn: vi.fn(),
  pollIlearnQrLogin: vi.fn(),
  requestIlearnWechatCode: vi.fn(),
  startIlearnImport: vi.fn(),
  startIlearnQrLogin: vi.fn(),
  verifyIlearnLogin: vi.fn(),
}));

const disconnected: IlearnSessionView = {
  connected: false,
  studentName: null,
  studentNo: null,
  schoolName: null,
  updatedAt: null,
};

const connected: IlearnSessionView = {
  connected: true,
  studentName: '张同学',
  studentNo: '20220001',
  schoolName: '计算机科学与技术学院',
  updatedAt: '2026-12-02T10:00:00',
};

const sampleTerms: IlearnTerm[] = [
  { id: 't-old', year: '2025-2026', num: '1', name: '2025-2026 第1学期', label: '2025-2026 秋季学期', selected: false },
  { id: 't-cur', year: '2025-2026', num: '2', name: '2025-2026 第2学期', label: '2025-2026 春季学期', selected: true },
];

const sampleCourses: IlearnCourse[] = [
  {
    id: 'c-1',
    classId: 'cls-os',
    courseId: 'os-101',
    courseName: '操作系统原理',
    teacherName: '李教授',
    termId: 't-cur',
    weekTime: '周一 1-2节',
    schoolName: '计算机学院',
  },
  {
    id: 'c-2',
    classId: 'cls-net',
    courseId: 'net-102',
    courseName: '计算机网络',
    teacherName: '王教授',
    termId: 't-cur',
    weekTime: '周三 3-4节',
    schoolName: '计算机学院',
  },
];

const sampleRecords: IlearnRecord[] = [
  {
    id: 'r-1',
    resourceId: 'res-1',
    title: '第1讲 进程与线程',
    teacherName: '李教授',
    courseName: '操作系统原理',
    currentDate: '2026-03-02',
    currentWeek: '第1周',
    timeRange: '1-2节',
    videoTimes: '01:30:00',
    roomName: '逸夫楼A201',
  },
  {
    id: 'r-2',
    resourceId: 'res-2',
    title: '第2讲 内存管理',
    teacherName: '李教授',
    courseName: '操作系统原理',
    currentDate: '2026-03-09',
    currentWeek: '第2周',
    timeRange: '1-2节',
    videoTimes: '01:28:10',
    roomName: '逸夫楼A201',
  },
];

function jobView(patch: Partial<IlearnImportJobView> = {}): IlearnImportJobView {
  return {
    jobId: 'job-1',
    status: 'DOWNLOADING',
    bytesDone: 0,
    bytesTotal: 0,
    speedBytesPerSec: 0,
    message: '正在下载录播视频',
    result: null,
    errorCode: null,
    ...patch,
  };
}

function Harness({
  initialSession,
  onSessionChange = vi.fn(),
  onUploaded = vi.fn(),
}: {
  initialSession: IlearnSessionView | null;
  onSessionChange?: (session: IlearnSessionView) => void;
  onUploaded?: (material: Material) => void;
}) {
  const [trigger, setTrigger] = useState<HTMLElement | null>(null);
  return <ToastProvider>
    <button type="button" onClick={(event) => setTrigger(event.currentTarget)}>打开学在吉大导入</button>
    {trigger && <IlearnImportModal session={initialSession} trigger={trigger}
      onSessionChange={onSessionChange} onUploaded={onUploaded} onClose={() => setTrigger(null)} />}
  </ToastProvider>;
}

function openModal(options: {
  initialSession?: IlearnSessionView | null;
  onSessionChange?: (session: IlearnSessionView) => void;
  onUploaded?: (material: Material) => void;
} = {}) {
  const onSessionChange = options.onSessionChange ?? vi.fn();
  const onUploaded = options.onUploaded ?? vi.fn();
  const initialSession = options.initialSession === undefined ? disconnected : options.initialSession;
  const utils = render(
    <Harness initialSession={initialSession}
      onSessionChange={onSessionChange} onUploaded={onUploaded} />,
  );
  const trigger = screen.getByRole('button', { name: '打开学在吉大导入' });
  fireEvent.click(trigger);
  const dialog = screen.getByRole('dialog', { name: '学在吉大选课导入' });
  return { ...utils, trigger, dialog, onSessionChange, onUploaded };
}

function switchToPasswordTab(dialog: HTMLElement) {
  fireEvent.click(within(dialog).getByRole('tab', { name: '密码登录' }));
}

let objectUrlSeq = 0;
const createObjectURLMock = vi.fn(() => `blob:captcha-${++objectUrlSeq}`);
const revokeObjectURLMock = vi.fn();
const originalCreateObjectURL = URL.createObjectURL;
const originalRevokeObjectURL = URL.revokeObjectURL;

beforeEach(() => {
  vi.resetAllMocks();
  objectUrlSeq = 0;
  localStorage.clear();
  setToken('suji-jwt-token');
  createObjectURLMock.mockImplementation(() => `blob:captcha-${++objectUrlSeq}`);
  revokeObjectURLMock.mockImplementation(() => {});
  Object.defineProperty(URL, 'createObjectURL', { configurable: true, writable: true, value: createObjectURLMock });
  Object.defineProperty(URL, 'revokeObjectURL', { configurable: true, writable: true, value: revokeObjectURLMock });
  vi.mocked(listIlearnTerms).mockResolvedValue(sampleTerms);
  vi.mocked(listIlearnCourses).mockResolvedValue(sampleCourses);
  vi.mocked(listIlearnCourseRecords).mockResolvedValue(sampleRecords);
  vi.mocked(startIlearnQrLogin).mockResolvedValue({
    uuid: 'qr-default',
    qrUrl: 'https://cas.jlu.edu.cn/tpass/qyQrLogin?uuid=qr-default&service=https%3A%2F%2Fjwcidentity.jlu.edu.cn',
    expiresInSeconds: 180,
  });
  vi.mocked(pollIlearnQrLogin).mockResolvedValue({
    status: 'PENDING',
    message: '等待扫码',
    session: null,
  });
});

afterEach(() => {
  vi.useRealTimers();
  vi.restoreAllMocks();
  if (originalCreateObjectURL) {
    Object.defineProperty(URL, 'createObjectURL', { configurable: true, writable: true, value: originalCreateObjectURL });
  } else {
    delete (URL as unknown as Record<string, unknown>).createObjectURL;
  }
  if (originalRevokeObjectURL) {
    Object.defineProperty(URL, 'revokeObjectURL', { configurable: true, writable: true, value: originalRevokeObjectURL });
  } else {
    delete (URL as unknown as Record<string, unknown>).revokeObjectURL;
  }
});

describe('学在吉大选课导入弹窗', () => {
  it('直登成功后进入选课态，默认选中当前学期并拉取课程', async () => {
    vi.mocked(loginIlearn).mockResolvedValue({
      status: 'SUCCESS',
      message: '登录成功',
      session: connected,
    });
    const { dialog, onSessionChange } = openModal({ initialSession: disconnected });

    expect(within(dialog).getByText(/不保存明文密码/)).toBeVisible();
    switchToPasswordTab(dialog);
    fireEvent.change(within(dialog).getByLabelText('学号／校园网账号'), { target: { value: '20220001' } });
    fireEvent.change(within(dialog).getByLabelText('密码'), { target: { value: 'secret123' } });
    fireEvent.click(within(dialog).getByRole('button', { name: '登录学在吉大' }));

    await waitFor(() => expect(onSessionChange).toHaveBeenCalledWith(connected));
    expect(loginIlearn).toHaveBeenCalledWith('20220001', 'secret123');
    expect(await within(dialog).findByText(/张同学 · 20220001/)).toBeVisible();
    await waitFor(() => expect(within(dialog).getByRole('button', { name: '学期' })).toHaveTextContent(/2025-2026/));
    expect(listIlearnCourses).toHaveBeenCalledWith('2025-2026', '2', expect.any(AbortSignal));
    expect(await within(dialog).findByRole('button', { name: /操作系统原理/ })).toBeVisible();
  });

  it('密码错误时展示提示并停留在登录表单', async () => {
    vi.mocked(loginIlearn).mockResolvedValue({
      status: 'WRONG_PASSWORD',
      message: '用户名或密码有误',
      session: null,
    });
    const { dialog } = openModal({ initialSession: disconnected });
    switchToPasswordTab(dialog);
    fireEvent.change(within(dialog).getByLabelText('学号／校园网账号'), { target: { value: '20220001' } });
    fireEvent.change(within(dialog).getByLabelText('密码'), { target: { value: 'wrong' } });
    fireEvent.click(within(dialog).getByRole('button', { name: '登录学在吉大' }));

    expect(await within(dialog).findByRole('alert')).toHaveTextContent('用户名或密码有误');
    expect(within(dialog).getByLabelText('密码')).toBeVisible();
  });

  it('触发微信二次认证时管理图形验证码 ObjectURL 并完成验证登录', async () => {
    vi.mocked(loginIlearn).mockResolvedValue({
      status: 'NEED_WECHAT_CODE',
      message: '需要微信二次验证',
      session: null,
    });
    vi.mocked(fetchIlearnCaptchaBlob).mockResolvedValue(new Blob(['img'], { type: 'image/png' }));
    vi.mocked(requestIlearnWechatCode)
      .mockResolvedValueOnce({ status: 'CAPTCHA_ERROR', message: '图形验证码错误' })
      .mockResolvedValueOnce({ status: 'SUCCESS', message: '微信验证码已发送' });
    vi.mocked(verifyIlearnLogin).mockResolvedValue({
      status: 'SUCCESS',
      message: '验证通过',
      session: connected,
    });

    const { dialog, onSessionChange } = openModal({ initialSession: disconnected });
    switchToPasswordTab(dialog);
    fireEvent.change(within(dialog).getByLabelText('学号／校园网账号'), { target: { value: '20220001' } });
    fireEvent.change(within(dialog).getByLabelText('密码'), { target: { value: 'secret123' } });
    fireEvent.click(within(dialog).getByRole('button', { name: '登录学在吉大' }));

    const img = await within(dialog).findByAltText('图形验证码');
    expect(img).toHaveAttribute('src', 'blob:captcha-1');

    // 手动刷新验证码应释放旧 ObjectURL
    fireEvent.click(within(dialog).getByRole('button', { name: '刷新验证码' }));
    await waitFor(() => expect(within(dialog).getByAltText('图形验证码')).toHaveAttribute('src', 'blob:captcha-2'));
    expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:captcha-1');

    // 第一次图形码错误，自动刷新
    fireEvent.change(within(dialog).getByLabelText('图形验证码'), { target: { value: 'bad1' } });
    fireEvent.click(within(dialog).getByRole('button', { name: '获取微信验证码' }));
    expect(await within(dialog).findByRole('alert')).toHaveTextContent('图形验证码错误');
    await waitFor(() => expect(within(dialog).getByAltText('图形验证码')).toHaveAttribute('src', 'blob:captcha-3'));
    expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:captcha-2');

    // 重新输入图形验证码并获取微信验证码
    fireEvent.change(within(dialog).getByLabelText('图形验证码'), { target: { value: 'ok99' } });
    fireEvent.click(within(dialog).getByRole('button', { name: '获取微信验证码' }));
    expect(await within(dialog).findByText('微信验证码已发送')).toBeVisible();

    // 提交二次验证
    fireEvent.change(within(dialog).getByLabelText('微信验证码'), { target: { value: '654321' } });
    fireEvent.click(within(dialog).getByRole('button', { name: '完成验证' }));

    await waitFor(() => expect(verifyIlearnLogin).toHaveBeenCalledWith('ok99', '654321'));
    await waitFor(() => expect(onSessionChange).toHaveBeenCalledWith(connected));
    expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:captcha-3');
    expect(await within(dialog).findByRole('button', { name: /操作系统原理/ })).toBeVisible();
  });

  it('二次验证加载验证码收到 409 会话过期时切回账号密码页', async () => {
    vi.mocked(loginIlearn).mockResolvedValue({
      status: 'NEED_WECHAT_CODE',
      message: '请完成微信二次验证',
      session: null,
    });
    vi.mocked(fetchIlearnCaptchaBlob).mockRejectedValue(
      new ApiError('验证码会话已超时，请重新登录', 409, 'ILEARN_SESSION_EXPIRED'),
    );

    const { dialog } = openModal({ initialSession: disconnected });
    switchToPasswordTab(dialog);
    fireEvent.change(within(dialog).getByLabelText('学号／校园网账号'), { target: { value: '20220001' } });
    fireEvent.change(within(dialog).getByLabelText('密码'), { target: { value: 'secret123' } });
    fireEvent.click(within(dialog).getByRole('button', { name: '登录学在吉大' }));

    expect(await within(dialog).findByRole('alert')).toHaveTextContent('验证码会话已超时，请重新登录');
    expect(within(dialog).getByLabelText('学号／校园网账号')).toBeVisible();
    expect(getToken()).toBe('suji-jwt-token');
  });

  it('支持课程与录播搜索、全选多选、透传机位与字幕开关，顺序导入并处理部分失败', async () => {
    let resolveJob1!: (value: IlearnImportJobView) => void;
    const pendingJob1 = new Promise<IlearnImportJobView>((resolve) => {
      resolveJob1 = resolve;
    });
    const importedMaterial: Material = {
      id: 101,
      title: '第1讲 进程与线程',
      materialType: 'VIDEO',
      status: 'PROCESSING',
    };
    vi.mocked(startIlearnImport)
      .mockResolvedValueOnce({ jobId: 'job-1' })
      .mockResolvedValueOnce({ jobId: 'job-2' });
    vi.mocked(getIlearnImportJob)
      .mockReturnValueOnce(pendingJob1)
      .mockResolvedValueOnce(jobView({
        jobId: 'job-2',
        status: 'FAILED',
        message: '视频源暂不可用',
        errorCode: 'IMPORT_FAILED',
      }));

    const { dialog, onUploaded } = openModal({ initialSession: connected });
    const osCourse = await within(dialog).findByRole('button', { name: /操作系统原理/ });

    // 搜索课程
    fireEvent.change(within(dialog).getByLabelText('搜索课程'), { target: { value: '操作系统' } });
    expect(within(dialog).queryByRole('button', { name: /计算机网络/ })).toBeNull();
    fireEvent.click(osCourse);

    expect(await within(dialog).findByText('第1讲 进程与线程')).toBeVisible();
    expect(within(dialog).getByText(/2026-03-02 · 第1周 1-2节 · 01:30:00 · 李教授 · 逸夫楼A201/)).toBeVisible();

    // 全选并验证机位与字幕开关默认值及切换
    const selectAll = within(dialog).getByRole('button', { name: '全选' });
    fireEvent.click(selectAll);
    expect(within(dialog).getByRole('button', { name: '取消全选' })).toBeVisible();
    expect(within(dialog).getByRole('button', { name: '导入已选（2）' })).toBeEnabled();

    const hdmiRadio = within(dialog).getByLabelText('HDMI 课件屏（推荐）');
    const teacherRadio = within(dialog).getByLabelText('教师画面');
    const subtitleCheckbox = within(dialog).getByLabelText('优先使用平台自带字幕（跳过语音转写）');
    expect(hdmiRadio).toBeChecked();
    expect(subtitleCheckbox).toBeChecked();

    fireEvent.click(teacherRadio);
    fireEvent.click(subtitleCheckbox);
    expect(teacherRadio).toBeChecked();
    expect(subtitleCheckbox).not.toBeChecked();

    // 发起批量导入
    fireEvent.click(within(dialog).getByRole('button', { name: '导入已选（2）' }));

    expect(await within(dialog).findByText('正在导入第 1 ／ 2 节：第1讲 进程与线程')).toBeVisible();
    expect(startIlearnImport).toHaveBeenCalledTimes(1);
    expect(startIlearnImport).toHaveBeenNthCalledWith(1, {
      resourceId: 'res-1',
      title: '第1讲 进程与线程',
      perspective: 'TEACHER',
      usePlatformSubtitle: false,
    });
    await waitFor(() => expect(getIlearnImportJob).toHaveBeenCalledWith('job-1', expect.any(AbortSignal)));

    // 导入进行中禁止 Esc 或遮罩误关
    fireEvent(dialog, new Event('cancel', { cancelable: true }));
    expect(screen.getByRole('dialog')).toBeVisible();
    expect(within(dialog).getByRole('button', { name: '关闭学在吉大导入' })).toBeDisabled();

    // 第 1 节完成，应立即回调 onUploaded 并继续导入第 2 节
    resolveJob1(jobView({
      jobId: 'job-1',
      status: 'DONE',
      bytesDone: 1024,
      bytesTotal: 1024,
      message: '导入完成',
      result: { materialId: 101, subtitleImported: false, perspective: 'TEACHER' },
    }));
    await waitFor(() => expect(onUploaded).toHaveBeenCalledWith(importedMaterial));

    await waitFor(() => expect(startIlearnImport).toHaveBeenCalledTimes(2));
    expect(startIlearnImport).toHaveBeenNthCalledWith(2, {
      resourceId: 'res-2',
      title: '第2讲 内存管理',
      perspective: 'TEACHER',
      usePlatformSubtitle: false,
    });

    // 部分失败汇总与失败项明细展示，仅保留失败节次勾选
    expect(await within(dialog).findByText('导入结束：成功 1 节，失败 1 节。')).toBeVisible();
    expect(within(dialog).getByText(/视频源暂不可用/)).toBeVisible();
    expect(within(dialog).getByRole('checkbox', { name: /第1讲 进程与线程/ })).not.toBeChecked();
    expect(within(dialog).getByRole('checkbox', { name: /第2讲 内存管理/ })).toBeChecked();
    expect(await screen.findByText('已导入 1 节录播，1 节失败。')).toBeVisible();
  });

  it('已登录态接口返回 409 会话过期时自动切回登录态且不清除 SpeedJiJi token', async () => {
    vi.mocked(listIlearnCourses).mockRejectedValueOnce(
      new ApiError('学在吉大会话已失效，请重新登录', 409, 'ILEARN_SESSION_EXPIRED'),
    );
    const { dialog, onSessionChange } = openModal({ initialSession: connected });

    expect(await within(dialog).findByRole('alert')).toHaveTextContent('学在吉大会话已失效，请重新登录');
    switchToPasswordTab(dialog);
    expect(within(dialog).getByLabelText('学号／校园网账号')).toBeVisible();
    expect(within(dialog).getByRole('alert')).toHaveTextContent('学在吉大会话已失效，请重新登录');
    expect(onSessionChange).toHaveBeenCalledWith(disconnected);
    expect(getToken()).toBe('suji-jwt-token');
  });

  it('点击退出学在吉大时清除会话并切回登录表单', async () => {
    vi.mocked(logoutIlearn).mockResolvedValue(undefined);
    const { dialog, onSessionChange } = openModal({ initialSession: connected });
    await within(dialog).findByRole('button', { name: /操作系统原理/ });

    fireEvent.click(within(dialog).getByRole('button', { name: '退出学在吉大' }));

    await waitFor(() => expect(logoutIlearn).toHaveBeenCalledOnce());
    expect(onSessionChange).toHaveBeenCalledWith(disconnected);
    expect(await within(dialog).findByRole('tab', { name: '扫码登录' })).toBeVisible();
    switchToPasswordTab(dialog);
    expect(within(dialog).getByLabelText('学号／校园网账号')).toBeVisible();
  });

  it('遮罩点击仅当 mousedown 与 click 均在弹窗外时关闭弹窗并归还焦点', async () => {
    const { dialog, trigger } = openModal({ initialSession: disconnected });
    vi.spyOn(dialog, 'getBoundingClientRect').mockReturnValue(new DOMRect(60, 60, 400, 300));
    const inside = { clientX: 120, clientY: 120 };
    const outside = { clientX: 10, clientY: 10 };

    // 内部按下拖到遮罩不关闭
    fireEvent.mouseDown(dialog, inside);
    fireEvent.mouseUp(dialog, outside);
    fireEvent.click(dialog, outside);
    expect(dialog).toBeVisible();

    // 遮罩按下并在遮罩点击才关闭
    fireEvent.mouseDown(dialog, outside);
    fireEvent.mouseUp(dialog, outside);
    fireEvent.click(dialog, outside);
    expect(screen.queryByRole('dialog')).toBeNull();
    expect(trigger).toHaveFocus();
  });

  it('二次验证时卸载弹窗会释放图形验证码 ObjectURL', async () => {
    vi.mocked(loginIlearn).mockResolvedValue({
      status: 'NEED_WECHAT_CODE',
      message: '请完成微信二次验证',
      session: null,
    });
    vi.mocked(fetchIlearnCaptchaBlob).mockResolvedValue(new Blob(['img'], { type: 'image/png' }));

    const { dialog, unmount } = openModal({ initialSession: disconnected });
    switchToPasswordTab(dialog);
    fireEvent.change(within(dialog).getByLabelText('学号／校园网账号'), { target: { value: '20220001' } });
    fireEvent.change(within(dialog).getByLabelText('密码'), { target: { value: 'secret123' } });
    fireEvent.click(within(dialog).getByRole('button', { name: '登录学在吉大' }));

    await within(dialog).findByAltText('图形验证码');
    unmount();
    expect(URL.revokeObjectURL).toHaveBeenCalledWith('blob:captcha-1');
  });

  it('轮询后台导入任务到 DONE 时展示字节进度、速度并汇总成功节次', async () => {
    vi.mocked(startIlearnImport).mockResolvedValue({ jobId: 'job-done' });
    vi.mocked(getIlearnImportJob)
      .mockResolvedValueOnce(jobView({
        jobId: 'job-done',
        status: 'DOWNLOADING',
        bytesDone: 10 * 1024 * 1024,
        bytesTotal: 100 * 1024 * 1024,
        speedBytesPerSec: 5 * 1024 * 1024,
      }))
      .mockResolvedValueOnce(jobView({
        jobId: 'job-done',
        status: 'FINALIZING',
        bytesDone: 60 * 1024 * 1024,
        bytesTotal: 100 * 1024 * 1024,
        speedBytesPerSec: 4 * 1024 * 1024,
        message: '正在创建材料并加入处理队列',
      }))
      .mockResolvedValueOnce(jobView({
        jobId: 'job-done',
        status: 'DONE',
        bytesDone: 100 * 1024 * 1024,
        bytesTotal: 100 * 1024 * 1024,
        message: '导入完成',
        result: { materialId: 301, subtitleImported: true, perspective: 'HDMI' },
      }));

    const { dialog, onUploaded } = openModal({ initialSession: connected });
    fireEvent.click(await within(dialog).findByRole('button', { name: /操作系统原理/ }));
    await within(dialog).findByText('第1讲 进程与线程');
    fireEvent.click(within(dialog).getByRole('checkbox', { name: /第1讲 进程与线程/ }));

    vi.useFakeTimers();
    await act(async () => {
      fireEvent.click(within(dialog).getByRole('button', { name: '导入已选（1）' }));
    });

    // 第一次查询立即返回 10%，进度条按 bytesDone/bytesTotal 取值
    const firstBar = within(dialog).getByRole('progressbar', { name: '当前节下载进度' });
    expect(firstBar).toHaveAttribute('aria-valuenow', '10');
    expect(within(dialog).getByText('10.0 MB / 100 MB')).toBeVisible();
    expect(within(dialog).getByText('5.0 MB/s')).toBeVisible();
    expect(within(dialog).getByText('正在下载录播视频')).toBeVisible();

    await act(async () => {
      await vi.advanceTimersByTimeAsync(900);
    });
    expect(within(dialog).getByRole('progressbar', { name: '当前节下载进度' })).toHaveAttribute('aria-valuenow', '60');
    expect(within(dialog).getByText('正在创建材料并加入处理队列')).toBeVisible();

    await act(async () => {
      await vi.advanceTimersByTimeAsync(900);
    });
    expect(within(dialog).getByText('已完成导入，共成功 1 节录播（1 节已载入平台字幕）。')).toBeVisible();
    expect(onUploaded).toHaveBeenCalledWith(expect.objectContaining({ id: 301, materialType: 'VIDEO' }));
    expect(getIlearnImportJob).toHaveBeenCalledTimes(3);
    vi.useRealTimers();
  });

  it('后台任务 FAILED 且为普通失败时计入失败明细并保留该节勾选', async () => {
    vi.mocked(startIlearnImport).mockResolvedValue({ jobId: 'job-failed' });
    vi.mocked(getIlearnImportJob).mockResolvedValue(jobView({
      jobId: 'job-failed',
      status: 'FAILED',
      bytesDone: 0,
      bytesTotal: 0,
      message: '视频源暂不可用',
      errorCode: 'IMPORT_FAILED',
    }));

    const { dialog, onSessionChange } = openModal({ initialSession: connected });
    fireEvent.click(await within(dialog).findByRole('button', { name: /操作系统原理/ }));
    await within(dialog).findByText('第1讲 进程与线程');
    fireEvent.click(within(dialog).getByRole('checkbox', { name: /第1讲 进程与线程/ }));
    fireEvent.click(within(dialog).getByRole('button', { name: '导入已选（1）' }));

    expect(await within(dialog).findByText('导入结束：成功 0 节，失败 1 节。')).toBeVisible();
    expect(within(dialog).getByText(/视频源暂不可用/)).toBeVisible();
    expect(within(dialog).getByRole('checkbox', { name: /第1讲 进程与线程/ })).toBeChecked();
    expect(await screen.findByText('所选 1 节录播均导入失败，请查看失败明细。')).toBeVisible();
    expect(onSessionChange).not.toHaveBeenCalledWith(disconnected);
    expect(within(dialog).getByLabelText('学期')).toBeVisible();
  });

  it('后台任务 FAILED 且会话过期时提示重新登录、停止后续节次并计入失败明细', async () => {
    vi.mocked(startIlearnImport).mockResolvedValue({ jobId: 'job-expired' });
    vi.mocked(getIlearnImportJob).mockResolvedValue(jobView({
      jobId: 'job-expired',
      status: 'FAILED',
      message: '学在吉大会话已过期，请重新登录',
      errorCode: 'ILEARN_SESSION_EXPIRED',
    }));

    const { dialog, onSessionChange } = openModal({ initialSession: connected });
    fireEvent.click(await within(dialog).findByRole('button', { name: /操作系统原理/ }));
    await within(dialog).findByText('第1讲 进程与线程');
    fireEvent.click(within(dialog).getByRole('button', { name: '全选' }));
    fireEvent.click(within(dialog).getByRole('button', { name: '导入已选（2）' }));

    expect(await within(dialog).findByRole('alert')).toHaveTextContent('学在吉大会话已过期，请重新登录');
    expect(within(dialog).getByRole('group', { name: '本次导入失败明细' })).toHaveTextContent('第1讲 进程与线程');
    expect(within(dialog).getByRole('group', { name: '本次导入失败明细' })).toHaveTextContent('会话已过期');
    switchToPasswordTab(dialog);
    expect(within(dialog).getByLabelText('学号／校园网账号')).toBeVisible();
    expect(within(dialog).getByRole('group', { name: '本次导入失败明细' })).toHaveTextContent('第1讲 进程与线程');
    // 会话过期后不再提交后续节次
    expect(startIlearnImport).toHaveBeenCalledTimes(1);
    expect(onSessionChange).toHaveBeenCalledWith(disconnected);
    expect(getToken()).toBe('suji-jwt-token');
  });

  it('卸载弹窗后停止轮询，不再发起新的任务查询', async () => {
    vi.mocked(startIlearnImport).mockResolvedValue({ jobId: 'job-unmount' });
    vi.mocked(getIlearnImportJob).mockResolvedValue(jobView({
      jobId: 'job-unmount',
      status: 'DOWNLOADING',
      bytesDone: 1024,
      bytesTotal: 2048,
    }));

    const { dialog, unmount } = openModal({ initialSession: connected });
    fireEvent.click(await within(dialog).findByRole('button', { name: /操作系统原理/ }));
    await within(dialog).findByText('第1讲 进程与线程');
    fireEvent.click(within(dialog).getByRole('checkbox', { name: /第1讲 进程与线程/ }));

    vi.useFakeTimers();
    await act(async () => {
      fireEvent.click(within(dialog).getByRole('button', { name: '导入已选（1）' }));
    });
    expect(startIlearnImport).toHaveBeenCalledTimes(1);
    expect(getIlearnImportJob).toHaveBeenCalledTimes(1);

    await act(async () => {
      await vi.advanceTimersByTimeAsync(900);
    });
    expect(getIlearnImportJob).toHaveBeenCalledTimes(2);

    unmount();
    await act(async () => {
      await vi.advanceTimersByTimeAsync(10_000);
    });
    expect(getIlearnImportJob).toHaveBeenCalledTimes(2);
    vi.useRealTimers();
  });

  it('初始 session 为 null 挂起请求时，父级后续传入已连接或未连接会话应立即解除骨架屏', async () => {
    let pendingSignal: AbortSignal | undefined;
    vi.mocked(getIlearnSession).mockImplementation((signal) => {
      pendingSignal = signal;
      return new Promise<IlearnSessionView>(() => {});
    });

    const { rerender, dialog } = openModal({ initialSession: null });
    expect(within(dialog).getByText('正在检查学在吉大连接状态…')).toBeVisible();
    expect(getIlearnSession).toHaveBeenCalledTimes(1);

    rerender(<Harness initialSession={connected} />);
    expect(pendingSignal?.aborted).toBe(true);
    await waitFor(() => expect(within(dialog).queryByText('正在检查学在吉大连接状态…')).toBeNull());
    expect(within(dialog).getByText(/张同学 · 20220001/)).toBeVisible();
    expect(await within(dialog).findByRole('button', { name: /操作系统原理/ })).toBeVisible();
  });

  it('初始 session 为 null 挂起请求时，父级后续传入未连接会话应立即解除骨架屏进入登录页', async () => {
    vi.mocked(getIlearnSession).mockImplementation(() => new Promise<IlearnSessionView>(() => {}));

    const { rerender, dialog } = openModal({ initialSession: null });
    expect(within(dialog).getByText('正在检查学在吉大连接状态…')).toBeVisible();

    rerender(<Harness initialSession={disconnected} />);
    await waitFor(() => expect(within(dialog).queryByText('正在检查学在吉大连接状态…')).toBeNull());
    expect(within(dialog).getByRole('tab', { name: '扫码登录' })).toHaveAttribute('aria-selected', 'true');
    switchToPasswordTab(dialog);
    expect(within(dialog).getByLabelText('学号／校园网账号')).toBeVisible();
  });

  it('微信验证码发送成功后启用 60 秒冷却倒计时，归零恢复且返回登录时清理状态', async () => {
    vi.useFakeTimers();
    vi.mocked(loginIlearn).mockResolvedValue({
      status: 'NEED_WECHAT_CODE',
      message: '请完成微信二次验证',
      session: null,
    });
    vi.mocked(fetchIlearnCaptchaBlob).mockResolvedValue(new Blob(['img'], { type: 'image/png' }));
    vi.mocked(requestIlearnWechatCode).mockResolvedValue({
      status: 'SUCCESS',
      message: '微信验证码已发送',
    });

    const { dialog } = openModal({ initialSession: disconnected });
    switchToPasswordTab(dialog);
    fireEvent.change(within(dialog).getByLabelText('学号／校园网账号'), { target: { value: '20220001' } });
    fireEvent.change(within(dialog).getByLabelText('密码'), { target: { value: 'secret123' } });
    await act(async () => {
      fireEvent.click(within(dialog).getByRole('button', { name: '登录学在吉大' }));
    });

    expect(within(dialog).getByAltText('图形验证码')).toBeVisible();
    fireEvent.change(within(dialog).getByLabelText('图形验证码'), { target: { value: 'ab12' } });
    await act(async () => {
      fireEvent.click(within(dialog).getByRole('button', { name: '获取微信验证码' }));
    });

    const cooldownBtn = within(dialog).getByRole('button', { name: '60 秒后重发' });
    expect(cooldownBtn).toBeDisabled();

    await act(async () => {
      await vi.advanceTimersByTimeAsync(10_000);
    });
    expect(within(dialog).getByRole('button', { name: '50 秒后重发' })).toBeDisabled();

    await act(async () => {
      await vi.advanceTimersByTimeAsync(50_000);
    });
    const resendBtn = within(dialog).getByRole('button', { name: '获取微信验证码' });
    expect(resendBtn).toBeEnabled();

    // 再次发送进入冷却后点击返回重新输入账号，清理定时器并不报错
    await act(async () => {
      fireEvent.click(resendBtn);
    });
    expect(within(dialog).getByRole('button', { name: '60 秒后重发' })).toBeDisabled();
    fireEvent.click(within(dialog).getByRole('button', { name: '返回重新输入账号' }));
    expect(within(dialog).getByLabelText('学号／校园网账号')).toBeVisible();
    await act(async () => {
      await vi.advanceTimersByTimeAsync(5_000);
    });
  });

  it('未连接时默认展示扫码登录页签并渲染二维码，轮询 SUCCESS 后自动进入选课态', async () => {
    vi.useFakeTimers();
    vi.mocked(startIlearnQrLogin).mockResolvedValueOnce({
      uuid: 'qr-login-1',
      qrUrl: 'https://cas.jlu.edu.cn/tpass/qyQrLogin?uuid=qr-login-1&service=https%3A%2F%2Fjwcidentity.jlu.edu.cn',
      expiresInSeconds: 180,
    });
    vi.mocked(pollIlearnQrLogin)
      .mockResolvedValueOnce({ status: 'PENDING', message: '等待扫码', session: null })
      .mockResolvedValueOnce({ status: 'SUCCESS', message: '登录成功', session: connected });

    const { dialog, onSessionChange } = openModal({ initialSession: disconnected });
    const qrTab = within(dialog).getByRole('tab', { name: '扫码登录' });
    const passwordTab = within(dialog).getByRole('tab', { name: '密码登录' });
    expect(qrTab).toHaveAttribute('aria-selected', 'true');
    expect(qrTab).toHaveClass('is-active');
    expect(passwordTab).toHaveAttribute('aria-selected', 'false');

    await act(async () => {
      await vi.advanceTimersByTimeAsync(0);
    });
    expect(startIlearnQrLogin).toHaveBeenCalledTimes(1);
    expect(startIlearnQrLogin).toHaveBeenCalledWith(expect.any(AbortSignal));
    const qrImage = within(dialog).getByAltText('智慧吉大扫码登录二维码');
    expect(qrImage).toBeVisible();
    expect(qrImage.getAttribute('src')).toMatch(/^data:image\/svg\+xml;charset=utf-8,/);
    expect(pollIlearnQrLogin).not.toHaveBeenCalled();

    // 第一轮 3000 ms 返回 PENDING
    await act(async () => {
      await vi.advanceTimersByTimeAsync(3000);
    });
    expect(pollIlearnQrLogin).toHaveBeenCalledTimes(1);
    expect(pollIlearnQrLogin).toHaveBeenNthCalledWith(1, 'qr-login-1', expect.any(AbortSignal));
    expect(onSessionChange).not.toHaveBeenCalled();

    // 第二轮 3000 ms 返回 SUCCESS，更新会话并自动进入选课界面
    await act(async () => {
      await vi.advanceTimersByTimeAsync(3000);
    });
    expect(pollIlearnQrLogin).toHaveBeenCalledTimes(2);
    expect(onSessionChange).toHaveBeenCalledWith(connected);
    expect(within(dialog).getByText(/张同学 · 20220001/)).toBeVisible();
    expect(within(dialog).getByRole('button', { name: '学期' })).toHaveTextContent(/2025-2026/);
    expect(listIlearnTerms).toHaveBeenCalledTimes(1);
    expect(listIlearnCourses).toHaveBeenCalledWith('2025-2026', '2', expect.any(AbortSignal));
    expect(within(dialog).getByRole('button', { name: /操作系统原理/ })).toBeVisible();
    expect(screen.getByText('扫码登录学在吉大成功。')).toBeVisible();

    // 成功后不再继续轮询
    await act(async () => {
      await vi.advanceTimersByTimeAsync(15_000);
    });
    expect(pollIlearnQrLogin).toHaveBeenCalledTimes(2);
    vi.useRealTimers();
  });

  it('二维码轮询返回 EXPIRED 后停止轮询并展示失效遮罩，点击刷新重新发起扫码', async () => {
    vi.useFakeTimers();
    vi.mocked(startIlearnQrLogin)
      .mockResolvedValueOnce({
        uuid: 'qr-old',
        qrUrl: 'https://cas.jlu.edu.cn/tpass/qyQrLogin?uuid=qr-old',
        expiresInSeconds: 180,
      })
      .mockResolvedValueOnce({
        uuid: 'qr-new',
        qrUrl: 'https://cas.jlu.edu.cn/tpass/qyQrLogin?uuid=qr-new',
        expiresInSeconds: 180,
      });
    vi.mocked(pollIlearnQrLogin)
      .mockResolvedValueOnce({ status: 'EXPIRED', message: '二维码已过期', session: null })
      .mockResolvedValue({ status: 'PENDING', message: '等待扫码', session: null });

    const { dialog } = openModal({ initialSession: disconnected });
    await act(async () => {
      await vi.advanceTimersByTimeAsync(0);
    });
    expect(within(dialog).getByAltText('智慧吉大扫码登录二维码')).toBeVisible();

    await act(async () => {
      await vi.advanceTimersByTimeAsync(3000);
    });
    expect(pollIlearnQrLogin).toHaveBeenCalledTimes(1);
    expect(within(dialog).getByText('二维码已失效')).toBeVisible();
    const refreshBtn = within(dialog).getByRole('button', { name: '刷新二维码' });
    expect(refreshBtn).toBeVisible();

    // 过期后不再发起轮询
    await act(async () => {
      await vi.advanceTimersByTimeAsync(15_000);
    });
    expect(pollIlearnQrLogin).toHaveBeenCalledTimes(1);

    // 点击刷新重新获取二维码并启动新一轮轮询
    await act(async () => {
      fireEvent.click(refreshBtn);
    });
    expect(startIlearnQrLogin).toHaveBeenCalledTimes(2);
    expect(within(dialog).queryByText('二维码已失效')).toBeNull();
    expect(within(dialog).getByAltText('智慧吉大扫码登录二维码')).toBeVisible();

    await act(async () => {
      await vi.advanceTimersByTimeAsync(3000);
    });
    expect(pollIlearnQrLogin).toHaveBeenCalledTimes(2);
    expect(pollIlearnQrLogin).toHaveBeenNthCalledWith(2, 'qr-new', expect.any(AbortSignal));
    vi.useRealTimers();
  });

  it('切换到密码登录页签与卸载弹窗两种场景均立即停止扫码轮询', async () => {
    vi.useFakeTimers();
    const { dialog, unmount } = openModal({ initialSession: disconnected });
    await act(async () => {
      await vi.advanceTimersByTimeAsync(0);
    });
    expect(startIlearnQrLogin).toHaveBeenCalledTimes(1);

    await act(async () => {
      await vi.advanceTimersByTimeAsync(3000);
    });
    expect(pollIlearnQrLogin).toHaveBeenCalledTimes(1);

    // 切到密码登录页签应立即停止扫码轮询
    switchToPasswordTab(dialog);
    expect(within(dialog).getByRole('tab', { name: '密码登录' })).toHaveAttribute('aria-selected', 'true');
    expect(within(dialog).getByLabelText('学号／校园网账号')).toBeVisible();
    await act(async () => {
      await vi.advanceTimersByTimeAsync(15_000);
    });
    expect(pollIlearnQrLogin).toHaveBeenCalledTimes(1);

    // 切回扫码登录重新启动轮询，再卸载关闭弹窗
    await act(async () => {
      fireEvent.click(within(dialog).getByRole('tab', { name: '扫码登录' }));
    });
    expect(startIlearnQrLogin).toHaveBeenCalledTimes(2);
    await act(async () => {
      await vi.advanceTimersByTimeAsync(3000);
    });
    expect(pollIlearnQrLogin).toHaveBeenCalledTimes(2);

    unmount();
    await act(async () => {
      await vi.advanceTimersByTimeAsync(15_000);
    });
    expect(pollIlearnQrLogin).toHaveBeenCalledTimes(2);
    vi.useRealTimers();
  });

  it('扫码轮询返回 FAILED 时显示错误提示，仍可切换密码登录正常提交', async () => {
    vi.useFakeTimers();
    vi.mocked(pollIlearnQrLogin).mockResolvedValueOnce({
      status: 'FAILED',
      message: '智慧吉大认证服务暂不可用',
      session: null,
    });
    vi.mocked(loginIlearn).mockResolvedValueOnce({
      status: 'SUCCESS',
      message: '登录成功',
      session: connected,
    });

    const { dialog, onSessionChange } = openModal({ initialSession: disconnected });
    await act(async () => {
      await vi.advanceTimersByTimeAsync(0);
    });
    await act(async () => {
      await vi.advanceTimersByTimeAsync(3000);
    });

    expect(within(dialog).getByRole('alert')).toHaveTextContent('智慧吉大认证服务暂不可用');
    expect(within(dialog).getByRole('button', { name: '刷新二维码' })).toBeVisible();

    await act(async () => {
      await vi.advanceTimersByTimeAsync(15_000);
    });
    expect(pollIlearnQrLogin).toHaveBeenCalledTimes(1);

    // 切换密码登录可正常输入并登录进入选课界面
    switchToPasswordTab(dialog);
    fireEvent.change(within(dialog).getByLabelText('学号／校园网账号'), { target: { value: '20220001' } });
    fireEvent.change(within(dialog).getByLabelText('密码'), { target: { value: 'secret123' } });
    await act(async () => {
      fireEvent.click(within(dialog).getByRole('button', { name: '登录学在吉大' }));
    });

    expect(loginIlearn).toHaveBeenCalledWith('20220001', 'secret123');
    expect(onSessionChange).toHaveBeenCalledWith(connected);
    expect(within(dialog).getByRole('button', { name: /操作系统原理/ })).toBeVisible();
    vi.useRealTimers();
  });
});
