import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { deleteMaterial, getAuthConfig, getLlmConfig, getPack, getRun, getVideoSummary, listActiveUploads, listAdminUsers, listMaterials, me, saveModelSlotConfig, setToken, startRun } from '../api';
import type { Material, PackView, RunView, UserProfile } from '../api';
import { copyText } from '../lib/clipboard';
import { readRecentRuns } from '../lib/storage';
import { ToastProvider } from './Toast';
import Workspace from './Workspace';

vi.mock('../api', async (importOriginal) => ({
  ...await importOriginal<typeof import('../api')>(),
  deleteMaterial: vi.fn(),
  getAuthConfig: vi.fn(),
  getLlmConfig: vi.fn(),
  getPack: vi.fn(),
  getRun: vi.fn(),
  getVideoSummary: vi.fn(),
  listActiveUploads: vi.fn(),
  listAdminUsers: vi.fn(),
  listMaterials: vi.fn(),
  me: vi.fn(),
  saveModelSlotConfig: vi.fn(),
  startRun: vi.fn(),
}));
vi.mock('../lib/clipboard', () => ({ copyText: vi.fn().mockResolvedValue(undefined) }));

const profile: UserProfile = {
  id: 11, username: '测试账户', role: 'USER',
  quota: { limit: 12, used: 0, remaining: 12 },
  llm: { configured: false, baseUrl: null, model: null, keyMask: null },
};

const viewFor = (id: string): RunView => ({ run: { runId: id, status: 'DONE', attempts: 1 }, steps: [] });
const packFor = (id: string): PackView => ({
  pack: { id: 7, status: 'DONE', title: `复习笔记 ${id}`, runId: id, structureJson: null },
  points: [], contrasts: [], quickRefs: [], supplements: [],
});

function openWorkspace(user = profile) {
  return render(<ToastProvider><Workspace profile={user} token="test-session" /></ToastProvider>);
}

beforeEach(() => {
  vi.clearAllMocks();
  localStorage.clear();
  setToken('test-session');
  window.history.replaceState(null, '', '/');
  vi.mocked(listActiveUploads).mockResolvedValue([]);
  vi.mocked(listMaterials).mockResolvedValue([{ id: 12, title: '课程课件', materialType: 'SLIDE', status: 'READY' }]);
  vi.mocked(getAuthConfig).mockResolvedValue({
    deployMode: 'cloud', registrationMode: 'off', allowedEmailDomains: [], accountManagementEnabled: false,
  });
  vi.mocked(me).mockResolvedValue(profile);
  vi.mocked(getLlmConfig).mockResolvedValue(profile.llm);
  vi.mocked(getRun).mockImplementation(async (id) => viewFor(id));
  vi.mocked(getPack).mockImplementation(async (id) => packFor(id));
  vi.mocked(getVideoSummary).mockResolvedValue({ status: 'READY', error: null, sentences: [
    { text: '讲解可靠传输', startMs: 0, endMs: 6000 },
  ] });
  vi.mocked(listAdminUsers).mockResolvedValue({ items: [], total: 0, page: 1, size: 20 });
});

describe('工作区模型设置与每日额度', () => {
  it('在顶栏和模型设置显示本地免限额', async () => {
    openWorkspace({ ...profile, quota: { limit: 0, used: 0, remaining: 0, unlimited: true } });
    expect(screen.getByText('本地不限量')).toHaveClass('account-quota');
    const trigger = screen.getByRole('button', { name: '设置' });
    fireEvent.click(trigger);
    const dialog = screen.getByRole('dialog', { name: '模型设置' });
    expect(within(dialog).getByText(/本地部署模式不限制每日使用次数/)).toBeVisible();
    await within(dialog).findByLabelText('模型地址');
    fireEvent.click(within(dialog).getByRole('button', { name: '关闭模型设置' }));
    expect(trigger).toHaveFocus();
  });

  it('保存模型设置后从用户资料刷新顶栏额度', async () => {
    const configured = { configured: true, baseUrl: 'https://chat.example', model: 'text-model', keyMask: '***' };
    vi.mocked(getLlmConfig).mockResolvedValueOnce(configured);
    vi.mocked(saveModelSlotConfig).mockResolvedValueOnce(configured);
    vi.mocked(me).mockResolvedValueOnce({ ...profile, quota: { limit: 12, used: 3, remaining: 9 } });
    openWorkspace();
    expect(screen.getByText('今日剩余 12 ／ 12')).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: '设置' }));
    const dialog = within(screen.getByRole('dialog', { name: '模型设置' }));
    await dialog.findByLabelText('模型地址');
    fireEvent.click(dialog.getByRole('button', { name: '保存配置' }));
    expect(await screen.findByText('今日剩余 9 ／ 12')).toBeVisible();
    expect(dialog.getByText('已保存模型设置。')).toBeVisible();
  });
});

describe('复习笔记工作区', () => {
  it('从编号打开、复制和恢复，移除的只是本地记录', async () => {
    const { unmount } = openWorkspace();
    const input = screen.getByRole('textbox', { name: '复习笔记编号' });
    fireEvent.change(input, { target: { value: '   tcp   ' } });
    fireEvent.click(screen.getByRole('button', { name: '打开' }));
    await screen.findByRole('heading', { name: '复习笔记 tcp' });
    expect(location.search).toBe('?runId=tcp');
    expect(readRecentRuns(profile.id)[0]).toMatchObject({ runId: 'tcp', title: '复习笔记 tcp' });
    fireEvent.click(screen.getByRole('button', { name: '复制编号' }));
    expect(copyText).toHaveBeenCalledWith('tcp');
    expect(await screen.findByText('已复制复习笔记编号。')).toBeVisible();

    unmount();
    openWorkspace();
    expect(await screen.findByRole('heading', { name: '复习笔记 tcp' })).toBeVisible();
    fireEvent.click(within(screen.getByRole('navigation', { name: '工作区' })).getByRole('button', { name: '材料库' }));
    fireEvent.click(screen.getByRole('button', { name: '移除「复习笔记 tcp」的本地记录' }));
    expect(readRecentRuns(profile.id)).toEqual([]);
    expect(location.search).toBe('?runId=tcp');
    fireEvent.click(within(screen.getByRole('navigation', { name: '工作区' })).getByRole('button', { name: '复习笔记' }));
    expect(screen.getByRole('heading', { name: '复习笔记 tcp' })).toBeVisible();
  });

  it('生成成功后同步编号并切换到阅读工作区', async () => {
    vi.mocked(startRun).mockResolvedValueOnce({ runId: 'new', status: 'PENDING' });
    openWorkspace();
    fireEvent.click(await screen.findByRole('button', { name: /^课件 / }));
    fireEvent.click(await screen.findByRole('checkbox', { name: '课程课件' }));
    fireEvent.click(screen.getByRole('button', { name: '生成复习笔记' }));
    expect(await screen.findByRole('heading', { name: '复习笔记 new' })).toBeVisible();
    expect(startRun).toHaveBeenCalledWith([12]);
    expect(await screen.findByText('复习笔记已生成。')).toBeVisible();
    expect(location.search).toBe('?runId=new');
    expect(readRecentRuns(profile.id)).toMatchObject([{ runId: 'new', title: '复习笔记 new' }]);
  });

  it('返回旧笔记时保存迟到的生成编号并保持浏览器当前选择', async () => {
    let receiveStart: (value: Awaited<ReturnType<typeof startRun>>) => void = () => {};
    vi.mocked(startRun).mockImplementationOnce(() => new Promise((resolve) => { receiveStart = resolve; }));
    openWorkspace();
    fireEvent.click(await screen.findByRole('button', { name: /^课件 / }));
    fireEvent.click(await screen.findByRole('checkbox', { name: '课程课件' }));
    fireEvent.click(screen.getByRole('button', { name: '生成复习笔记' }));
    act(() => {
      window.history.replaceState(null, '', '/?runId=old');
      window.dispatchEvent(new PopStateEvent('popstate'));
    });
    expect(await screen.findByRole('heading', { name: '复习笔记 old' })).toBeVisible();
    act(() => receiveStart({ runId: 'pending', status: 'PENDING' }));
    await waitFor(() => expect(readRecentRuns(profile.id)).toEqual(
      expect.arrayContaining([expect.objectContaining({ runId: 'pending' })]),
    ));
    expect(location.search).toBe('?runId=old');
    expect(screen.getByRole('heading', { name: '复习笔记 old' })).toBeVisible();
  });
});

describe('视频总结工作区', () => {
  const video: Material = { id: 5, title: '课程录像', materialType: 'VIDEO', status: 'READY' };

  it('材料库打开视频总结时保留原来布局，关闭后恢复焦点', async () => {
    vi.mocked(listMaterials).mockResolvedValueOnce([video]);
    openWorkspace();
    fireEvent.click(await screen.findByRole('button', { name: /^视频 / }));
    const trigger = screen.getByRole('button', { name: '视频总结：课程录像' });
    fireEvent.click(trigger);
    const dialog = within(screen.getByRole('dialog', { name: '视频总结' }));
    expect(await dialog.findByText('讲解可靠传输')).toBeVisible();
    expect(screen.getByRole('main')).not.toHaveClass('has-preview');
    expect(screen.queryByRole('complementary', { name: '出处预览' })).toBeNull();
    fireEvent.click(dialog.getByRole('button', { name: '关闭视频总结' }));
    expect(screen.queryByRole('dialog')).toBeNull();
    expect(trigger).toHaveFocus();
  });

  it('从笔记的出处预览打开视频总结，关闭后仍能定位原出处', async () => {
    window.history.replaceState(null, '', '/?runId=course');
    vi.mocked(getPack).mockResolvedValueOnce({ ...packFor('course'), points: [{
      point: { id: 11, packId: 7, section: '传输层', pointName: '可靠传输',
        conclusion: '可靠连接。', status: 'DONE', orderIndex: 1 },
      evidences: [{ id: 1, evType: 'VIDEO_ASR', locatorJson: '{"materialId":5,"startMs":5000}',
        snippet: '可靠连接的证据', status: 'DONE', reason: null }],
    }] });
    openWorkspace();
    fireEvent.click(await screen.findByRole('button', { name: /视频语音/ }));
    const preview = screen.getByRole('complementary', { name: '出处预览' });
    const trigger = within(preview).getByRole('button', { name: '视频总结' });
    fireEvent.click(trigger);
    const dialog = screen.getByRole('dialog', { name: '视频总结' });
    expect(await within(dialog).findByText('讲解可靠传输')).toBeVisible();
    fireEvent(dialog, new Event('cancel', { cancelable: true }));
    expect(screen.queryByRole('dialog')).toBeNull();
    expect(preview).toBeVisible();
    expect(trigger).toHaveFocus();
    expect(within(preview).getByRole('button', { name: '播放起点 00:05' })).toBeVisible();
  });

  it('删除未完成时可以预览，成功后关闭总结且晚到的刷新不会恢复材料', async () => {
    let resolveRefresh!: (materials: Material[]) => void;
    let resolveDelete!: () => void;
    vi.mocked(listMaterials).mockResolvedValueOnce([video])
      .mockImplementationOnce(() => new Promise((resolve) => { resolveRefresh = resolve; }));
    vi.mocked(deleteMaterial).mockImplementationOnce(() => new Promise((resolve) => { resolveDelete = resolve; }));
    openWorkspace();
    fireEvent.click(await screen.findByRole('button', { name: /^视频 / }));
    fireEvent.click(screen.getByRole('button', { name: '刷新材料' }));
    fireEvent.click(screen.getByRole('button', { name: '删除：课程录像' }));
    const confirmation = within(screen.getByRole('alertdialog'));
    fireEvent.click(confirmation.getByRole('button', { name: '确认删除' }));
    fireEvent.click(confirmation.getByRole('button', { name: '关闭' }));
    fireEvent.click(screen.getByRole('button', { name: '视频总结：课程录像' }));
    expect(await screen.findByText('讲解可靠传输')).toBeVisible();

    await act(async () => { resolveDelete(); });
    expect(vi.mocked(deleteMaterial).mock.calls).toEqual([[5]]);
    expect(screen.queryByRole('dialog')).toBeNull();
    expect(screen.queryByRole('button', { name: /^视频 / })).toBeNull();
    await act(async () => { resolveRefresh([video]); });
    expect(screen.getByText('还没有材料，上传后会自动显示。')).toBeVisible();
    expect(screen.queryByRole('button', { name: /^视频 / })).toBeNull();
  });

  it('在材料库删除未完成上传材料后同步移除左侧中断任务卡片与本地记录', async () => {
    const created: Material = { id: 19, title: '中断课件', materialType: 'SLIDE', status: 'CREATED' };
    localStorage.setItem('sujistudy.pendingUploads', JSON.stringify([{
      userId: profile.id, materialId: 19, uploadId: 'active-19', filename: '中断课件.pptx', title: '中断课件',
      type: 'SLIDE', totalParts: 2, fileSize: 1024,
    }]));
    vi.mocked(listMaterials).mockResolvedValue([created]);
    vi.mocked(listActiveUploads).mockResolvedValue([{
      uploadId: 'active-19', materialId: 19, materialTitle: '中断课件', materialType: 'SLIDE',
      totalParts: 2, doneParts: 1, uploadedParts: [1], createdAt: '2026-12-03T10:00:00',
    }]);
    vi.mocked(deleteMaterial).mockResolvedValue();

    openWorkspace();
    expect(await screen.findByText(/已上传 1／2 片/)).toBeVisible();

    fireEvent.click(screen.getByRole('button', { name: /^课件 / }));
    fireEvent.click(screen.getByRole('button', { name: '删除：中断课件' }));
    fireEvent.click(within(screen.getByRole('alertdialog', { name: '删除材料' })).getByRole('button', { name: '确认删除' }));

    await waitFor(() => expect(vi.mocked(deleteMaterial)).toHaveBeenCalledWith(19));
    await waitFor(() => expect(screen.queryByText(/已上传 1／2 片/)).toBeNull());
    expect(localStorage.getItem('sujistudy.pendingUploads')).toBeNull();
  });
});

describe('未配置模型引导与管理后台入口', () => {
  it('当 hasChatModel 为 false 时展示引导条并支持前往配置或忽略，配置生效后自动隐藏', async () => {
    const configured = { configured: true, baseUrl: 'https://chat.example/v1', model: 'text-model', keyMask: '***' };
    vi.mocked(getLlmConfig).mockResolvedValueOnce(configured);
    vi.mocked(saveModelSlotConfig).mockResolvedValueOnce(configured);
    vi.mocked(me).mockResolvedValueOnce({ ...profile, hasChatModel: true });

    openWorkspace({ ...profile, hasChatModel: false });
    expect(screen.getByText(/尚未配置文本对话模型/)).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: '前往配置' }));

    const dialog = within(screen.getByRole('dialog', { name: '模型设置' }));
    await dialog.findByLabelText('模型地址');
    expect(dialog.getByRole('tab', { name: '文本对话' })).toHaveAttribute('aria-selected', 'true');
    fireEvent.click(dialog.getByRole('button', { name: '保存配置' }));

    await waitFor(() => expect(screen.queryByText(/尚未配置文本对话模型/)).toBeNull());
    fireEvent.click(dialog.getByRole('button', { name: '关闭模型设置' }));

    openWorkspace({ ...profile, hasChatModel: false });
    fireEvent.click(screen.getByRole('button', { name: '忽略未配置模型提示' }));
    expect(screen.queryByText(/尚未配置文本对话模型/)).toBeNull();
  });

  it('仅管理员显示管理后台按钮并可往返切换工作区', async () => {
    const { unmount } = openWorkspace();
    expect(screen.queryByRole('button', { name: '管理后台' })).toBeNull();
    unmount();

    openWorkspace({ ...profile, role: 'ADMIN' });
    const toggle = screen.getByRole('button', { name: '管理后台' });
    fireEvent.click(toggle);
    expect(await screen.findByRole('heading', { name: '系统与用户管理' })).toBeVisible();
    expect(toggle).toHaveAttribute('aria-pressed', 'true');

    fireEvent.click(screen.getByRole('button', { name: '返回学习工作区' }));
    expect(screen.queryByRole('heading', { name: '系统与用户管理' })).toBeNull();
    expect(toggle).toHaveAttribute('aria-pressed', 'false');
  });
});
