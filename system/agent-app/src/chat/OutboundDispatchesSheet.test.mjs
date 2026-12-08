import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';

test('ReplyMessage mounts OutboundPaperplaneButton outside the bottom-right corner of the reply bubble', () => {
  const source = readFileSync(new URL('../components/AgentChatScreen.tsx', import.meta.url), 'utf8');
  const start = source.indexOf('\nfunction ReplyMessage(');
  assert.ok(start >= 0, 'ReplyMessage exists');
  const reply = source.slice(start + 1, source.indexOf('\n}\n', start) + 2);

  assert.match(reply, /styles\.replyBodyRow/);
  assert.match(reply, /<OutboundPaperplaneButton count=\{outboundDispatches\.length\}/);
  assert.match(reply, /testID=\{`outbound-dispatches-btn-\$\{block\.id\}`\}/);
});

test('AgentChatScreen mounts OutboundDispatchesSheet and JumpHighlightRow for cross-session message jumps', () => {
  const source = readFileSync(new URL('../components/AgentChatScreen.tsx', import.meta.url), 'utf8');
  assert.match(source, /extractOutboundDispatches\(block\.activity/);
  assert.match(source, /findTargetMessage\(visibleBlocks, pendingJump\.dispatch\)/);
  assert.match(source, /<OutboundDispatchesSheet dispatches=\{outboundSheet\.dispatches\}/);
  assert.match(source, /<JumpHighlightRow highlighted=\{highlightedBlockId === block\.id\}/);
});

test('OutboundDispatchesSheet renders paperplane SVG, count pill only for >1, and light/dark badge tones', () => {
  const source = readFileSync(new URL('./OutboundDispatchesSheet.tsx', import.meta.url), 'utf8');
  assert.match(source, /export function OutboundPaperplaneButton/);
  assert.match(source, /if \(count <= 0\) return null/);
  assert.match(source, /count > 1 && styles\.paperplanePill/);
  assert.match(source, /BADGE_TONES_DARK/);
  assert.match(source, /BADGE_TONES_LIGHT/);
  assert.match(source, /export function OutboundDispatchesSheet/);
  assert.match(source, /export function JumpHighlightRow/);
});
