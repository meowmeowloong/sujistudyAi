const FULL_HASH_LIMIT = 8 * 1024 * 1024;
const SAMPLE_SIZE = 1024 * 1024;
const SIZE_PREFIX_BYTES = 8;

function toHex(bytes: Uint8Array) {
  let hex = '';
  for (const byte of bytes) hex += byte.toString(16).padStart(2, '0');
  return hex;
}

function toArrayBuffer(bytes: Uint8Array): ArrayBuffer {
  return bytes.buffer.slice(bytes.byteOffset, bytes.byteOffset + bytes.byteLength) as ArrayBuffer;
}

async function readBlob(blob: Blob): Promise<Uint8Array> {
  if (typeof blob.arrayBuffer === 'function') {
    return new Uint8Array(await blob.arrayBuffer());
  }
  return new Promise((resolve, reject) => {
    const reader = new FileReader();
    reader.onload = () => {
      if (reader.result instanceof ArrayBuffer) {
        resolve(new Uint8Array(reader.result));
      } else {
        reject(new Error('读取文件内容失败'));
      }
    };
    reader.onerror = () => reject(reader.error ?? new Error('读取文件内容失败'));
    reader.readAsArrayBuffer(blob);
  });
}

function fallbackDigestHex(bytes: Uint8Array) {
  const seeds = [
    0x811c9dc5,
    0x9e3779b9,
    0x85ebca6b,
    0xc2b2ae35,
    0x27d4eb2f,
    0x165667b1,
    0xd3a2646c,
    0xfd7046c5,
  ];
  const words = seeds.map((seed, wordIndex) => {
    let hash = (seed ^ bytes.length ^ wordIndex) >>> 0;
    for (let index = 0; index < bytes.length; index += 1) {
      hash ^= bytes[index];
      hash = Math.imul(hash, 0x01000193) >>> 0;
      hash = ((hash << 13) | (hash >>> 19)) >>> 0;
      hash = (hash + index + wordIndex) >>> 0;
    }
    hash ^= hash >>> 16;
    hash = Math.imul(hash, 0x85ebca6b) >>> 0;
    hash ^= hash >>> 13;
    hash = Math.imul(hash, 0xc2b2ae35) >>> 0;
    return (hash ^ (hash >>> 16)) >>> 0;
  });
  return words.map((word) => word.toString(16).padStart(8, '0')).join('');
}

async function digestHex(bytes: Uint8Array) {
  const subtle = globalThis.crypto?.subtle;
  if (subtle && typeof subtle.digest === 'function') {
    const digest = await subtle.digest('SHA-256', toArrayBuffer(bytes));
    return toHex(new Uint8Array(digest));
  }
  return fallbackDigestHex(bytes);
}

/**
 * 计算文件 SHA-256 指纹：小文件计算全量摘要，大文件抽样头/中/尾三段并拼入文件总字节数。
 * 全程异步读取与摘要，不阻塞主线程；无 WebCrypto 时退化为确定性降级摘要。
 */
export async function computeFileFingerprint(file: Blob): Promise<string> {
  if (!file || typeof file.size !== 'number' || !Number.isFinite(file.size) || file.size < 0) {
    throw new TypeError('无法计算无效文件的指纹');
  }
  if (file.size <= FULL_HASH_LIMIT) {
    return digestHex(await readBlob(file));
  }
  if (typeof file.slice !== 'function') {
    throw new TypeError('当前文件对象不支持分片抽样');
  }
  const head = await readBlob(file.slice(0, SAMPLE_SIZE));
  const middleStart = Math.max(0, Math.floor((file.size - SAMPLE_SIZE) / 2));
  const middle = await readBlob(file.slice(middleStart, middleStart + SAMPLE_SIZE));
  const tailStart = Math.max(0, file.size - SAMPLE_SIZE);
  const tail = await readBlob(file.slice(tailStart, file.size));

  const merged = new Uint8Array(SIZE_PREFIX_BYTES + head.length + middle.length + tail.length);
  new DataView(merged.buffer).setBigUint64(0, BigInt(file.size), false);
  merged.set(head, SIZE_PREFIX_BYTES);
  merged.set(middle, SIZE_PREFIX_BYTES + head.length);
  merged.set(tail, SIZE_PREFIX_BYTES + head.length + middle.length);
  return digestHex(merged);
}

/** ZIP 最大 100 MB，读取整包计算全量摘要，用于上传前精确去重。 */
export async function computeZipFingerprint(file: Blob): Promise<string> {
  if (file.size > 100 * 1024 * 1024) {
    throw new TypeError('压缩包不能超过 100 MB');
  }
  return digestHex(await readBlob(file));
}

export const fileFingerprintConfig = {
  fullHashLimit: FULL_HASH_LIMIT,
  sampleSize: SAMPLE_SIZE,
} as const;
