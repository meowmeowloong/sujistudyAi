function isEscaped(source: string, index: number) {
  let slashes = 0;
  for (let cursor = index - 1; source[cursor] === '\\'; cursor -= 1) slashes += 1;
  return slashes % 2 !== 0;
}

function lineBounds(source: string, start: number, end: number) {
  const lineStart = source.lastIndexOf('\n', start - 1) + 1;
  const newline = source.indexOf('\n', end);
  return [lineStart, newline === -1 ? source.length : newline];
}

function displayMath(source: string, start: number, end: number, math: string) {
  const [lineStart, lineEnd] = lineBounds(source, start, end);
  const leading = source.slice(lineStart, start);
  const trailing = source.slice(end, lineEnd);
  const indent = /^[ \t]*(?:>[ \t]*)*$/.test(leading) ? leading : '';
  const before = leading.trim() && !indent ? '\n\n' : '';
  const after = trailing.trim() ? '\n\n' : '';
  const indentedMath = math.split(/\r?\n/).map((line) => `${indent}${line.trimStart()}`).join('\n');
  return `${before}$$\n${indentedMath}\n${indent}$$${after}`;
}

export function normalizeMath(source: string) {
  const tokens = /^[ \t]{0,3}(?:> ?[ \t]{0,3})*(`{3,}|~{3,})[^\r\n]*|(`+)|\\+([([])|\$+/gm;
  const chunks: string[] = [];
  let written = 0;

  let token: RegExpExecArray | null;
  while ((token = tokens.exec(source)) !== null) {
    const start = token.index;
    const [value, fence, ticks, bracket] = token;
    const end = start + value.length;
    if (fence) {
      const close = new RegExp(`^[ \\t]{0,3}(?:> ?[ \\t]{0,3})*${fence[0]}{${fence.length},}[ \\t]*\\r?$`, 'gm');
      close.lastIndex = end;
      close.exec(source);
      chunks.push(source.slice(written, close.lastIndex || source.length));
      written = close.lastIndex || source.length;
      tokens.lastIndex = written;
      continue;
    }
    if (ticks && !isEscaped(source, start)) {
      const close = new RegExp('(?<!`)' + ticks + '(?!`)', 'g');
      close.lastIndex = end;
      const closing = close.exec(source);
      if (closing && !/\n[ \t\r]*\n/.test(source.slice(end, closing.index))) {
        chunks.push(source.slice(written, close.lastIndex));
        written = close.lastIndex;
        tokens.lastIndex = written;
      }
      continue;
    }

    if (bracket && value.length === 2) {
      const block = bracket === '[';
      const close = block ? /\\+\]/g : /\\+\)/g;
      close.lastIndex = end;
      let closing = close.exec(source);
      while (closing && closing[0].length !== 2) closing = close.exec(source);
      if (!closing) continue;
      const math = source.slice(end, closing.index).trim();
      if (!math || (!block && /\r|\n/.test(math))) continue;
      chunks.push(source.slice(written, start), block ? displayMath(source, start, close.lastIndex, math) : `$${math}$`);
      written = close.lastIndex;
      tokens.lastIndex = written;
    } else if (value === '$$' && !isEscaped(source, start)) {
      const [lineStart, lineEnd] = lineBounds(source, start, end);
      const closing = source.indexOf('$$', end);
      if (closing === -1 || closing >= lineEnd || isEscaped(source, closing)
        || source.slice(lineStart, start).trim() || source.slice(closing + 2, lineEnd).trim()) continue;
      const math = source.slice(end, closing).trim();
      if (!math) continue;
      chunks.push(source.slice(written, start), displayMath(source, start, closing + 2, math));
      written = closing + 2;
      tokens.lastIndex = written;
    }
  }

  return chunks.join('') + source.slice(written);
}
