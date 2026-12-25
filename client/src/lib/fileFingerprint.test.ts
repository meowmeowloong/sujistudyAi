import { describe, expect, it, vi } from 'vitest';
import { computeFileFingerprint, computeZipFingerprint, fileFingerprintConfig } from './fileFingerprint';

function bytes(size: number, fill = 1) {
  return new Uint8Array(size).fill(fill);
}

describe('文件 SHA-256 指纹', () => {
  it('小文件计算全量摘要，内容相同则指纹一致且格式稳定', async () => {
    const first = await computeFileFingerprint(new File(['hello 速吉'], 'a.txt'));
    const second = await computeFileFingerprint(new File(['hello 速吉'], 'b.txt'));
    const different = await computeFileFingerprint(new File(['hello 速吉!'], 'a.txt'));

    expect(first).toMatch(/^[0-9a-f]{64}$/);
    expect(first).toBe(second);
    expect(first).not.toBe(different);
  });

  it('大文件按头/中/尾抽样并拼入总字节数，可区分同大小不同内容的文件', async () => {
    const partSize = fileFingerprintConfig.sampleSize;
    const size = fileFingerprintConfig.fullHashLimit + partSize;
    const base = bytes(size, 7);
    const middleStart = Math.floor((size - partSize) / 2);
    const changedMiddle = new Uint8Array(base);
    changedMiddle[middleStart + 16] = 99;

    const baseFingerprint = await computeFileFingerprint(new File([base], 'base.mp4'));
    const middleFingerprint = await computeFileFingerprint(new File([changedMiddle], 'middle.mp4'));
    const tailChanged = new Uint8Array(base);
    tailChanged[size - 1] = 42;
    const tailFingerprint = await computeFileFingerprint(new File([tailChanged], 'tail.mp4'));

    expect(baseFingerprint).toMatch(/^[0-9a-f]{64}$/);
    expect(middleFingerprint).not.toBe(baseFingerprint);
    expect(tailFingerprint).not.toBe(baseFingerprint);
    expect(baseFingerprint).toBe(await computeFileFingerprint(new File([base], 'same.mp4')));
  });

  it('ZIP 计算全量摘要，相同内容与不同内容可稳定区分', async () => {
    const first = await computeZipFingerprint(new File(['zip-a'], '资料.zip'));
    const second = await computeZipFingerprint(new File(['zip-a'], '副本.zip'));
    const different = await computeZipFingerprint(new File(['zip-b'], '资料.zip'));

    expect(first).toMatch(/^[0-9a-f]{64}$/);
    expect(first).toBe(second);
    expect(first).not.toBe(different);
  });

  it('无 WebCrypto 时退回确定性摘要，同一内容保持稳定', async () => {
    vi.stubGlobal('crypto', {});
    try {
      const first = await computeFileFingerprint(new File(['fallback content'], 'a.txt'));
      const second = await computeFileFingerprint(new File(['fallback content'], 'b.txt'));
      const different = await computeFileFingerprint(new File(['other content'], 'a.txt'));
      expect(first).toMatch(/^[0-9a-f]{64}$/);
      expect(first).toBe(second);
      expect(first).not.toBe(different);
    } finally {
      vi.unstubAllGlobals();
    }
  });
});
