import { render, screen, waitFor } from '@testing-library/react';
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { formatStars, GitHubMark, useGitHubStars } from './GitHubBadge';

const fetchMock = vi.fn<typeof fetch>();

function jsonResponse(body: unknown, status = 200) {
  return new Response(JSON.stringify(body), {
    status,
    headers: { 'Content-Type': 'application/json' },
  });
}

function StarsProbe({ repo = 'meowmeowloong/sujistudyAi' }: { repo?: string }) {
  const stars = useGitHubStars(repo);
  return <span data-testid="stars">{stars === null ? 'none' : formatStars(stars)}</span>;
}

beforeEach(() => {
  fetchMock.mockReset();
  localStorage.clear();
  vi.stubGlobal('fetch', fetchMock);
});

afterEach(() => {
  vi.unstubAllGlobals();
});

describe('formatStars', () => {
  it.each([
    [0, '0'],
    [7, '7'],
    [999, '999'],
    [1000, '1k'],
    [1200, '1.2k'],
    [15400, '15.4k'],
  ])('%s 显示为 %s', (input, expected) => {
    expect(formatStars(input)).toBe(expected);
  });
});

describe('GitHubMark', () => {
  it('渲染 GitHub 官方标志并按 size 输出宽高', () => {
    const { container } = render(<GitHubMark size={18} />);
    const svg = container.querySelector('svg');

    expect(svg).toHaveAttribute('viewBox', '0 0 16 16');
    expect(svg).toHaveAttribute('width', '18');
    expect(svg).toHaveAttribute('height', '18');
    expect(svg).toHaveAttribute('aria-hidden', 'true');
    expect(svg?.querySelector('path')).toBeTruthy();
  });
});

describe('useGitHubStars', () => {
  it('取到星数后显示并写入本地缓存', async () => {
    fetchMock.mockResolvedValueOnce(jsonResponse({ stargazers_count: 1234 }));

    render(<StarsProbe />);

    expect(screen.getByTestId('stars')).toHaveTextContent('none');
    await waitFor(() => expect(screen.getByTestId('stars')).toHaveTextContent('1.2k'));
    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(String(fetchMock.mock.calls[0][0])).toBe('https://api.github.com/repos/meowmeowloong/sujistudyAi');
    expect(JSON.parse(localStorage.getItem('sujistudy.github.stars') ?? '{}').stars).toBe(1234);
  });

  it('命中缓存时直接显示且不再请求接口', () => {
    localStorage.setItem('sujistudy.github.stars', JSON.stringify({ stars: 88, at: Date.now() }));

    render(<StarsProbe />);

    expect(screen.getByTestId('stars')).toHaveTextContent('88');
    expect(fetchMock).not.toHaveBeenCalled();
  });

  it('缓存过期后重新请求', async () => {
    localStorage.setItem('sujistudy.github.stars', JSON.stringify({ stars: 88, at: Date.now() - 31 * 60 * 1000 }));
    fetchMock.mockResolvedValueOnce(jsonResponse({ stargazers_count: 99 }));

    render(<StarsProbe />);

    await waitFor(() => expect(screen.getByTestId('stars')).toHaveTextContent('99'));
    expect(fetchMock).toHaveBeenCalledTimes(1);
  });

  it('接口返回非 200 时不显示数字', async () => {
    fetchMock.mockResolvedValueOnce(jsonResponse({ message: 'rate limit' }, 403));

    render(<StarsProbe />);

    await waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(1));
    expect(screen.getByTestId('stars')).toHaveTextContent('none');
  });

  it('网络异常时不显示数字且不抛错', async () => {
    fetchMock.mockRejectedValueOnce(new Error('offline'));

    render(<StarsProbe />);

    await waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(1));
    expect(screen.getByTestId('stars')).toHaveTextContent('none');
  });

  it('响应缺少星数字段时保持无数字', async () => {
    fetchMock.mockResolvedValueOnce(jsonResponse({ full_name: 'meowmeowloong/sujistudyAi' }));

    render(<StarsProbe />);

    await waitFor(() => expect(fetchMock).toHaveBeenCalledTimes(1));
    expect(screen.getByTestId('stars')).toHaveTextContent('none');
  });
});
