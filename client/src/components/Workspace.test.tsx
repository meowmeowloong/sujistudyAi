import { act, fireEvent, render, screen, waitFor, within } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { checkAppUpdate, deleteMaterial, getAuthConfig, getLlmConfig, getPack, getRun, getVideoSummary, listActiveUploads, listAdminUsers, listMaterials, listNotes, loadSamplePack, me, saveModelSlotConfig, setToken, startRun } from '../api';
import type { Material, NoteSummary, PackView, RunView, UserProfile } from '../api';
import { copyText } from '../lib/clipboard';
import { readRecentRuns, rememberRun } from '../lib/storage';
import { ToastProvider } from './Toast';
import Workspace from './Workspace';

vi.mock('../api', async (importOriginal) => ({
  ...await importOriginal<typeof import('../api')>(),
  checkAppUpdate: vi.fn(),
  deleteMaterial: vi.fn(),
  getAuthConfig: vi.fn(),
  getLlmConfig: vi.fn(),
  getPack: vi.fn(),
  getRun: vi.fn(),
  getVideoSummary: vi.fn(),
  listActiveUploads: vi.fn(),
  listAdminUsers: vi.fn(),
  listMaterials: vi.fn(),
  listNotes: vi.fn(),
  loadSamplePack: vi.fn(),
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
  vi.mocked(listNotes).mockResolvedValue([]);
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
  vi.mocked(checkAppUpdate).mockResolvedValue({
    currentVersion: '1.0.19',
    latestVersion: '1.0.19',
    hasUpdate: false,
    status: 'UP_TO_DATE',
    releaseUrl: null,
    installerUrl: null,
    portableUrl: null,
    publishedAt: null,
    releaseNotes: null,
    checkedAt: '2026-12-26T00:00:00Z',
    message: '当前已是最新版本',
  });
});

describe('工作区模型设置与每日额度', () => {
  it('顶栏是一条玻璃胶囊，主题切换与账户信息都在胶囊内', () => {
    openWorkspace();
    const bar = document.querySelector('.app-header > .app-bar');
    expect(bar).toHaveClass('glass', 'app-bar');
    const blur = document.querySelector('.app-header > .app-header-blur');
    expect(blur).toHaveAttribute('aria-hidden', 'true');
    expect(blur?.querySelectorAll(':scope > span')).toHaveLength(5);
    expect(bar).toContainElement(document.querySelector('.brand'));
    expect(bar).toContainElement(screen.getByText('测试账户'));
    expect(bar).toContainElement(screen.getByLabelText('外观主题'));
    const meta = screen.getByText('测试账户').closest('.account-meta');
    expect(meta).toContainElement(screen.getByText('今日剩余 12 ／ 12'));
  });

  it('在顶栏和模型设置显示本地免限额，紧凑侧栏的设置入口可恢复焦点', async ({ onTestFinished }) => {
    const originalMatchMedia = window.matchMedia;
    const matchMedia = vi.spyOn(window, 'matchMedia').mockImplementation((query) => ({
      ...originalMatchMedia(query), matches: query.includes('(max-width: 1100px)'),
    }));
    onTestFinished(() => { matchMedia.mockRestore(); });
    openWorkspace({ ...profile, quota: { limit: 0, used: 0, remaining: 0, unlimited: true } });
    expect(screen.getByText('本地不限量')).toHaveClass('account-quota');
    const rail = screen.getByRole('navigation', { name: '工作区' });
    act(() => within(rail).getByRole('button', { name: '锁定侧栏' }).focus());
    const trigger = within(rail).getByRole('button', { name: '设置' });
    fireEvent.click(trigger);
    const dialog = screen.getByRole('dialog', { name: '模型设置' });
    expect(within(dialog).getByText(/本地部署模式不限制每日使用次数/)).toBeVisible();
    await within(dialog).findByLabelText('模型地址');
    fireEvent.keyDown(within(dialog).getByRole('button', { name: '关闭模型设置' }), { key: 'Escape' });
    expect(rail).toHaveAttribute('data-open', 'true');
    fireEvent(dialog, new Event('cancel', { cancelable: true }));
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
  const note: NoteSummary = {
    runId: 'tcp', title: '传输层复习笔记', updatedAt: '2026-12-06T08:30:00Z', pointCount: 3,
  };

  it('没有编号时加载服务端笔记列表，切换视图会取消旧请求', async () => {
    rememberRun(profile.id, 'local', '本地笔记');
    let resolveCancelled!: (items: NoteSummary[]) => void;
    vi.mocked(listNotes).mockImplementationOnce(() => new Promise((resolve) => { resolveCancelled = resolve; }))
      .mockResolvedValueOnce([note, { ...note, runId: 'http', title: '应用层复习笔记' }]);
    openWorkspace();
    const rail = within(screen.getByRole('navigation', { name: '工作区' }));
    const notesButton = rail.getByRole('button', { name: '复习笔记' });
    expect(notesButton).toHaveAccessibleDescription('1');
    expect(listNotes).not.toHaveBeenCalled();

    fireEvent.click(notesButton);
    expect(screen.getByText('正在加载笔记列表…')).toBeVisible();
    const [signal] = vi.mocked(listNotes).mock.calls[0];
    expect(signal?.aborted).toBe(false);
    fireEvent.click(rail.getByRole('button', { name: '材料库' }));
    expect(signal?.aborted).toBe(true);

    fireEvent.click(notesButton);
    const list = within(await screen.findByRole('list', { name: '复习笔记列表' }));
    const row = within(list.getByRole('button', { name: /传输层复习笔记/ }));
    expect(row.getByText('传输层复习笔记')).toBeVisible();
    expect(row.getByText('3 个考点')).toBeVisible();
    expect(row.getByText(/更新于/).querySelector('time')).toHaveAttribute('datetime', note.updatedAt);
    expect(list.getByRole('button', { name: /应用层复习笔记/ })).toBeVisible();
    expect(notesButton).toHaveAccessibleDescription('2');
    expect(listNotes).toHaveBeenCalledTimes(2);
    expect(location.search).toBe('');

    await act(async () => { resolveCancelled([{ ...note, runId: 'stale', title: '已取消的笔记' }]); });
    expect(list.queryByRole('button', { name: /已取消的笔记/ })).toBeNull();
    expect(notesButton).toHaveAccessibleDescription('2');
  });

  it('点笔记列表行会写入 URL 并读取正文，阅读时沿用已加载的复习包', async () => {
    vi.mocked(listNotes).mockResolvedValueOnce([note]);
    openWorkspace();
    const rail = within(screen.getByRole('navigation', { name: '工作区' }));
    const notesButton = rail.getByRole('button', { name: '复习笔记' });
    fireEvent.click(notesButton);
    fireEvent.click(await screen.findByRole('button', { name: /传输层复习笔记/ }));
    expect(location.search).toBe('?runId=tcp');
    expect(await screen.findByRole('heading', { name: '复习笔记 tcp' })).toBeVisible();
    expect(getRun).toHaveBeenCalledWith(note.runId, expect.any(AbortSignal));
    expect(getPack).toHaveBeenCalledWith(note.runId, expect.any(AbortSignal));

    fireEvent.click(rail.getByRole('button', { name: '材料库' }));
    fireEvent.click(notesButton);
    expect(screen.getByRole('heading', { name: '复习笔记 tcp' })).toBeVisible();
    expect(listNotes).toHaveBeenCalledTimes(1);
  });

  it('空列表支持刷新，并在生成首份笔记后更新服务端计数', async () => {
    rememberRun(profile.id, 'local', '本地笔记');
    let resolveRefresh!: (items: NoteSummary[]) => void;
    vi.mocked(listNotes).mockResolvedValueOnce([])
      .mockImplementationOnce(() => new Promise((resolve) => { resolveRefresh = resolve; }));
    vi.mocked(startRun).mockResolvedValueOnce({ runId: 'new', status: 'PENDING' });
    const generated = packFor('new');
    vi.mocked(getPack).mockResolvedValueOnce({
      ...generated,
      pack: { ...generated.pack, createdAt: '2026-12-06T09:00:00' },
    });
    openWorkspace();
    const rail = within(screen.getByRole('navigation', { name: '工作区' }));
    const notesButton = rail.getByRole('button', { name: '复习笔记' });
    fireEvent.click(notesButton);
    expect(await screen.findByText('打开一份最近的复习笔记，或从材料库生成新笔记。')).toBeVisible();
    expect(notesButton).toHaveAccessibleDescription('0');
    fireEvent.click(screen.getByRole('button', { name: '前往材料库' }));
    expect(rail.getByRole('button', { name: '材料库' })).toHaveAttribute('aria-current', 'page');

    fireEvent.click(notesButton);
    expect(screen.getByText('正在加载笔记列表…')).toBeVisible();
    expect(screen.queryByRole('button', { name: '前往材料库' })).toBeNull();
    await act(async () => { resolveRefresh([]); });
    fireEvent.click(screen.getByRole('button', { name: '前往材料库' }));

    expect(await screen.findByRole('button', { name: '例题：课程课件' })).toBeEnabled();
    fireEvent.click(screen.getByRole('checkbox', { name: '课程课件' }));
    fireEvent.click(screen.getByRole('button', { name: '生成复习笔记' }));
    expect(await screen.findByRole('heading', { name: '复习笔记 new' })).toBeVisible();
    expect(notesButton).toHaveAccessibleDescription('1');
    expect(listNotes).toHaveBeenCalledTimes(2);
  });

  it('空列表可载入示例课程包并打开示例笔记', async () => {
    const sample: NoteSummary = {
      runId: 'sample-11', title: '示例课程包', updatedAt: '2026-12-06T10:00:00Z', pointCount: 2,
    };
    vi.mocked(loadSamplePack).mockResolvedValueOnce(sample);
    vi.mocked(getPack).mockResolvedValueOnce({
      ...packFor('sample-11'),
      pack: { ...packFor('sample-11').pack, title: '示例课程包' },
    });
    openWorkspace();
    const rail = within(screen.getByRole('navigation', { name: '工作区' }));
    const notesButton = rail.getByRole('button', { name: '复习笔记' });
    fireEvent.click(notesButton);
    expect(await screen.findByText('打开一份最近的复习笔记，或从材料库生成新笔记。')).toBeVisible();
    expect(screen.getByRole('button', { name: '前往材料库' })).toBeVisible();
    const sampleButton = screen.getByRole('button', { name: '载入示例课程包（免额度体验）' });
    expect(sampleButton).toBeVisible();
    fireEvent.click(sampleButton);
    expect(await screen.findByRole('heading', { name: '示例课程包' })).toBeVisible();
    expect(loadSamplePack).toHaveBeenCalledTimes(1);
    expect(notesButton).toHaveAccessibleDescription('1');
    expect(location.search).toBe('?runId=sample-11');
    expect(readRecentRuns(profile.id)).toMatchObject([{ runId: 'sample-11', title: '示例课程包' }]);
  });

  it('载入示例课程包失败时显示错误提示', async () => {
    vi.mocked(loadSamplePack).mockRejectedValueOnce(new Error('示例课程包暂时不可用'));
    openWorkspace();
    fireEvent.click(within(screen.getByRole('navigation', { name: '工作区' })).getByRole('button', { name: '复习笔记' }));
    expect(await screen.findByText('打开一份最近的复习笔记，或从材料库生成新笔记。')).toBeVisible();
    fireEvent.click(screen.getByRole('button', { name: '载入示例课程包（免额度体验）' }));
    const alert = await screen.findByRole('alert');
    expect(alert).toHaveTextContent('示例课程包暂时不可用');
    expect(screen.getByText('打开一份最近的复习笔记，或从材料库生成新笔记。')).toBeVisible();
    expect(loadSamplePack).toHaveBeenCalledTimes(1);
  });

  it('列表请求失败时显示错误并保留本地计数，重试后显示服务端笔记', async () => {
    rememberRun(profile.id, 'local', '本地笔记');
    vi.mocked(listNotes).mockRejectedValueOnce(new Error()).mockResolvedValueOnce([note]);
    openWorkspace();
    const notesButton = within(screen.getByRole('navigation', { name: '工作区' }))
      .getByRole('button', { name: '复习笔记' });
    fireEvent.click(notesButton);
    const alert = await screen.findByRole('alert');
    expect(alert).toHaveTextContent('加载笔记列表失败，请重试。');
    const emptyText = screen.getByText('打开一份最近的复习笔记，或从材料库生成新笔记。');
    expect(alert.compareDocumentPosition(emptyText)).toBe(Node.DOCUMENT_POSITION_FOLLOWING);
    expect(notesButton).toHaveAccessibleDescription('1');

    fireEvent.click(screen.getByRole('button', { name: '重试' }));
    expect(await screen.findByRole('button', { name: /传输层复习笔记/ })).toBeVisible();
    expect(listNotes).toHaveBeenCalledTimes(2);
    expect(screen.queryByRole('alert')).toBeNull();
  });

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
    const rail = within(screen.getByRole('navigation', { name: '工作区' }));
    const notes = rail.getByRole('button', { name: '复习笔记' });
    expect(notes).toHaveAccessibleDescription('1');
    fireEvent.click(rail.getByRole('button', { name: '材料库' }));
    fireEvent.click(screen.getByRole('button', { name: '移除「复习笔记 tcp」的本地记录' }));
    expect(readRecentRuns(profile.id)).toEqual([]);
    expect(notes).toHaveAccessibleDescription('0');
    expect(location.search).toBe('?runId=tcp');
    fireEvent.click(notes);
    expect(screen.getByRole('heading', { name: '复习笔记 tcp' })).toBeVisible();
  });

  it('生成成功后同步编号并切换到阅读工作区', async () => {
    vi.mocked(startRun).mockResolvedValueOnce({ runId: 'new', status: 'PENDING' });
    openWorkspace();
    expect(await screen.findByRole('button', { name: '例题：课程课件' })).toBeEnabled();
    fireEvent.click(screen.getByRole('checkbox', { name: '课程课件' }));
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
    expect(await screen.findByRole('button', { name: '例题：课程课件' })).toBeEnabled();
    fireEvent.click(screen.getByRole('checkbox', { name: '课程课件' }));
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

  it('三栏对照按钮停靠原文对照面板，关闭预览后收起并恢复原布局', async () => {
    window.history.replaceState(null, '', '/?runId=tcp');
    openWorkspace();
    expect(await screen.findByRole('heading', { name: '复习笔记 tcp' })).toBeVisible();
    const main = screen.getByRole('main');
    const toggle = screen.getByRole('button', { name: '三栏对照' });
    expect(toggle).toHaveAttribute('aria-pressed', 'false');
    expect(main).not.toHaveClass('has-preview');
    expect(screen.queryByRole('complementary', { name: '原文对照' })).toBeNull();

    fireEvent.click(toggle);
    expect(toggle).toHaveAttribute('aria-pressed', 'true');
    const preview = screen.getByRole('complementary', { name: '原文对照' });
    expect(preview).toBeVisible();
    expect(preview).toHaveTextContent('已开启三栏对照阅读。点击左侧讲义中的证据胶囊、老师课堂叮嘱或历年原题，即可在此并排对照原文、课件与录像。');
    expect(main).toHaveClass('has-preview');

    fireEvent.click(within(preview).getByRole('button', { name: '关闭预览' }));
    expect(screen.queryByRole('complementary', { name: '原文对照' })).toBeNull();
    expect(main).not.toHaveClass('has-preview');
    expect(screen.getByRole('button', { name: '三栏对照' })).toHaveAttribute('aria-pressed', 'false');
  });
});

describe('视频总结工作区', () => {
  const video: Material = { id: 5, title: '课程录像', materialType: 'VIDEO', status: 'READY' };

  it('材料库打开视频总结时保留原来布局，关闭后恢复焦点', async () => {
    vi.mocked(listMaterials).mockResolvedValueOnce([video]);
    openWorkspace();
    expect(await screen.findByRole('button', { name: '预览：课程录像' })).toBeEnabled();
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
    const materials = within(screen.getByRole('navigation', { name: '工作区' })).getByRole('button', { name: '材料库' });
    await screen.findByRole('button', { name: '预览：课程录像' });
    expect(materials).toHaveAccessibleDescription('1');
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
    expect(screen.queryByRole('button', { name: '预览：课程录像' })).toBeNull();
    await act(async () => { resolveRefresh([video]); });
    expect(screen.getByText('还没有材料，上传后会自动显示。')).toBeVisible();
    expect(screen.queryByRole('button', { name: '预览：课程录像' })).toBeNull();
    expect(materials).toHaveAccessibleDescription('0');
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

    expect(await screen.findByRole('button', { name: '删除：中断课件' })).toBeEnabled();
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
    const header = () => document.querySelector<HTMLElement>('.app-header')!;
    expect(within(header()).queryByRole('button', { name: '管理后台' })).toBeNull();
    unmount();

    openWorkspace({ ...profile, role: 'ADMIN' });
    const toggle = within(header()).getByRole('button', { name: '管理后台' });
    expect(within(screen.getByRole('navigation', { name: '工作区' })).getByRole('button', { name: '管理后台（侧栏）' }))
      .toHaveAttribute('aria-pressed', 'false');
    fireEvent.click(toggle);
    expect(await screen.findByRole('heading', { name: '系统与用户管理' })).toBeVisible();
    expect(toggle).toHaveAttribute('aria-pressed', 'true');

    fireEvent.click(screen.getByRole('button', { name: '返回学习工作区' }));
    expect(screen.queryByRole('heading', { name: '系统与用户管理' })).toBeNull();
    expect(toggle).toHaveAttribute('aria-pressed', 'false');
  });
});
