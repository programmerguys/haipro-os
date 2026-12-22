// SPDX-License-Identifier: Apache-2.0
// Private JSONL pipe to the editor. Only issue is suitable for feedback or logs.
// When present, prepared is the complete source after the checker's verified edits.
import {once} from 'node:events';
import {performance} from 'node:perf_hooks';
import {createInterface} from 'node:readline';
import {fileURLToPath} from 'node:url';
import {createChecker} from './live-check-worker.cjs';

function feedback(check, line) {
  let request;
  try {
    request = JSON.parse(line);
  } catch {
    return {ok: false, issue: '预检请求需要单行 JSON'};
  }
  if (request?.close === true) return null;
  if (typeof request?.source !== 'string' || typeof request.desktop !== 'boolean' ||
      typeof request.question !== 'boolean') {
    return {ok: false, issue: '预检需要 source 字符串和 desktop、question 布尔值'};
  }
  let prepared;
  const issue = check(request.source, {
    desktop: request.desktop,
    question: request.question,
    review: true,
    prepared: code => { prepared = code; },
  });
  return issue === null ? {ok: true, issue: '', prepared} : {ok: false, issue};
}

async function main() {
  const check = createChecker(fileURLToPath(new URL('../', import.meta.url)));
  const lines = createInterface({input: process.stdin, crlfDelay: Infinity});
  try {
    for await (const line of lines) {
      const started = performance.now();
      const result = feedback(check, line);
      if (!result) break;
      result.ms = Math.round((performance.now() - started) * 100) / 100;
      if (!process.stdout.write(JSON.stringify(result) + '\n')) await once(process.stdout, 'drain');
    }
  } finally {
    lines.close();
    process.stdin.destroy();
  }
}

main().catch(() => {
  console.error('预检进程失败，请检查本地 TypeScript 环境和输入输出管道');
  process.exitCode = 1;
});
