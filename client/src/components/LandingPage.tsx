import { ArrowRight, BookOpen, CloudUpload, Download, FileQuestion, FileText, GraduationCap, LibraryBig, Link2, MessageCircle, PanelLeft, Settings2, Video } from 'lucide-react';
import { formatStars, GitHubMark, useGitHubStars } from './GitHubBadge';
import { Brand } from './Ui';

const repositoryUrl = 'https://github.com/meowmeowloong/sujistudyAi';
const releasesUrl = `${repositoryUrl}/releases/latest`;
const repositorySlug = 'meowmeowloong/sujistudyAi';

const sampleMaterials = [
  { name: '数据结构课程录像.mp4', icon: Video, status: 'processing' },
  { name: '计算机网络讲义.pdf', icon: FileText, status: 'ready' },
  { name: '操作系统历年真题.pdf', icon: FileQuestion, status: 'ready' },
] as const;

const features = [
  {
    title: '材料进来就会自己读完',
    description: '上传后自动转写课程录像、解析文档，处理进度在材料库里随时可查。',
    icon: CloudUpload,
  },
  {
    title: '笔记每条都能回溯到原处',
    description: '复习笔记附有材料出处，点击即可回到对应页码或视频片段。',
    icon: Link2,
  },
  {
    title: '追问只回答这批材料里的东西',
    description: '围绕本批材料继续提问，沿着引用回看支持答案的原文。',
    icon: MessageCircle,
  },
];

export default function LandingPage({ onLogin, onEnter, deployMode, icpNumber }: {
  /** Receives the button that triggered the action so a dialog can return focus to it. */
  onLogin: (trigger: HTMLButtonElement) => void;
  onEnter: (trigger: HTMLButtonElement) => void;
  deployMode?: 'local' | 'cloud' | 'desktop';
  icpNumber?: string;
}) {
  const stars = useGitHubStars(repositorySlug);
  const trimmedIcp = icpNumber?.trim();
  return <div className="landing-page paper-bg">
    {/* 登录与进入按钮都把触发按钮交给调用方，弹窗关闭后焦点回到原按钮。 */}
    <div className="landing-aura" aria-hidden="true" />
    <div className="landing-aura second" aria-hidden="true" />
    <header className="landing-header">
      <Brand />
      <div className="landing-header-actions">
        <a className="landing-github" href={repositoryUrl} target="_blank" rel="noreferrer"
          aria-label={stars === null ? 'GitHub 仓库' : `GitHub 仓库，${stars} 个星标`}>
          <GitHubMark size={17} />
          <span className="landing-github-label">Star</span>
          {stars !== null && <span className="landing-github-count">{formatStars(stars)}</span>}
        </a>
        <button type="button" className="landing-login" onClick={(event) => onLogin(event.currentTarget)}>登录</button>
      </div>
    </header>

    <main className="landing-main">
      {deployMode === 'cloud' && <section className="landing-notice glass" aria-labelledby="landing-notice-title">
        <h2 id="landing-notice-title">演示站说明</h2>
        <ul>
          <li>本站仅作演示体验，数据可能随时清空，建议从 GitHub 拉取到本地使用，或直接下载 Windows 桌面端（免登录、支持本地视频与文档免拷贝引用、内置离线示例包）。</li>
          <li>请勿在演示站填写不限额、不限期的 API Key，避免被他人滥用。</li>
        </ul>
        <div className="landing-notice-actions">
          <a className="landing-notice-download" href={releasesUrl} target="_blank" rel="noreferrer">
            <Download size={16} aria-hidden="true" />下载桌面端
          </a>
          <a className="landing-notice-link" href={repositoryUrl} target="_blank" rel="noreferrer"
            aria-label="在 GitHub 上打开仓库">
            <GitHubMark size={18} />
          </a>
        </div>
      </section>}
      <section className="landing-hero" aria-labelledby="landing-title">
        <h1 id="landing-title">把一学期的材料变成能追问的笔记</h1>
        <p>登录后上传课程录像、讲义和真题，生成带出处的复习笔记，随时回看原文或继续追问。</p>
        <div className="landing-actions">
          <button type="button" className="landing-primary primary" onClick={(event) => onEnter(event.currentTarget)}>
            <CloudUpload aria-hidden="true" />上传第一份材料
          </button>
          <button type="button" className="landing-secondary" onClick={(event) => onEnter(event.currentTarget)}>
            看看材料库<ArrowRight aria-hidden="true" />
          </button>
        </div>
      </section>

      <div className="landing-preview">
        <section className="landing-materials glass" aria-labelledby="landing-materials-title">
          <div className="landing-panel-heading">
            <CloudUpload size={22} aria-hidden="true" />
            <h2 id="landing-materials-title">材料库示例</h2>
          </div>
          <ul className="landing-material-list">
            {sampleMaterials.map(({ name, icon: Icon, status }) => <li className="landing-material-row" key={name}>
              <Icon size={18} aria-hidden="true" />
              <span className="landing-material-name">{name}</span>
              <span className="landing-material-status" data-status={status}>
                {status === 'processing' ? '处理中' : '已就绪'}
              </span>
            </li>)}
          </ul>
        </section>

        {deployMode === 'cloud' && <section className="landing-ilearn glass" aria-labelledby="landing-ilearn-title">
          <GraduationCap size={22} aria-hidden="true" />
          <div>
            <h2 id="landing-ilearn-title">本地版可从学在吉大导入</h2>
            <p>可直接导入课程与录播，无需手动下载上传。</p>
          </div>
        </section>}

        <aside className="landing-rail-preview glass" aria-labelledby="landing-rail-title">
          <h2 className="landing-rail-title" id="landing-rail-title">
            <PanelLeft size={19} aria-hidden="true" />浮动侧栏
          </h2>
          <ul className="landing-rail-items">
            <li className="landing-rail-item" data-current="true">
              <LibraryBig size={16} aria-hidden="true" />材料库
            </li>
            <li className="landing-rail-item"><BookOpen size={16} aria-hidden="true" />复习笔记</li>
            <li className="landing-rail-item"><Settings2 size={16} aria-hidden="true" />设置</li>
          </ul>
          <p>收起时只留图标，展开即可切换工作区或打开设置。</p>
        </aside>
      </div>

      <div className="landing-features">
        {features.map(({ title, description, icon: Icon }) => <article className="landing-feature" key={title}>
          <Icon size={22} aria-hidden="true" />
          <h2>{title}</h2>
          <p>{description}</p>
        </article>)}
      </div>
    </main>

    <footer className="landing-footer">
      <Brand />
      <a className="landing-footer-link" href={repositoryUrl} target="_blank" rel="noreferrer">
        <GitHubMark size={16} />
        在 GitHub 上查看源码
      </a>
    </footer>
    {deployMode === 'cloud' && trimmedIcp && <div className="landing-icp" aria-label="网站备案信息">
      <a href="https://beian.miit.gov.cn/" target="_blank" rel="noreferrer">{trimmedIcp}</a>
    </div>}
  </div>;
}
