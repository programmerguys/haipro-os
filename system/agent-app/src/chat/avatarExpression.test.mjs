import test from 'node:test';
import assert from 'node:assert/strict';
import {
  AVATAR_EXPRESSIONS, CONFUSED, CONFUSED_MS, HAPPY, HAPPY_MS, IDLE, MIN_DWELL_MS, SUBJECT_MAX,
  avatarLanguage, avatarLineText, createMoodDriver, commandLine, commandMood, dwellDelay, expressionForBotState, liveMood, namedToolMood,
  sameMood, settleMood, shortFileName, toolMood,
} from './avatarExpression.ts';
import {BLINK, FACE_POSES, MOTION, blinkGap} from './avatarFace.ts';

const tool = (fields) => ({type: 'mcpToolCall', titleKey: 'tool', name: '', text: '', ...fields});
const cmd = (command) => tool({type: 'commandExecution', titleKey: 'command', text: `${command}\nsome output`});
const reply = (fields = {}) => ({role: 'assistant', active: true, status: 'running', activity: [], parts: [], ...fields});
const running = (activity) => ({...activity, status: 'running'});

test('twelve expressions, each with its own pose', () => {
  assert.deepEqual([...AVATAR_EXPRESSIONS], ['idle', 'thinking', 'reading', 'writing', 'running', 'phone', 'computer',
    'searching', 'recalling', 'noticing', 'happy', 'confused']);
  const poses = AVATAR_EXPRESSIONS.map(name => JSON.stringify(FACE_POSES[name]));
  assert.equal(new Set(poses).size, 12, 'no two expressions look the same');
  for (const name of AVATAR_EXPRESSIONS) {
    const pose = FACE_POSES[name];
    assert.ok(MOTION[pose.motion], `${name} has a known motion`);
    for (const eye of [pose.left, pose.right]) {
      assert.ok(eye.open > 0.5 && eye.open < 1.25, `${name} keeps its eyes open enough to read`);
      assert.ok(eye.lidTop >= 0 && eye.lidTop + eye.lidBottom < 0.9, `${name} never closes an eye with its lids`);
    }
    assert.ok(Math.abs(pose.gaze.x) <= 12 && Math.abs(pose.gaze.y) <= 12, `${name} keeps its eyes on the face`);
  }
  // The signature shapes.
  assert.ok(FACE_POSES.happy.left.lidBottom > 0.4, 'happy eyes are crescents');
  assert.notDeepEqual(FACE_POSES.confused.left, FACE_POSES.confused.right, 'confused is asymmetric');
  assert.ok(FACE_POSES.confused.tilt !== 0);
  assert.ok(FACE_POSES.phone.gaze.y > 0, 'phone looks down');
  assert.ok(FACE_POSES.computer.gaze.x > 0 && FACE_POSES.computer.gaze.y < 0, 'computer looks up and right');
  assert.ok(FACE_POSES.recalling.gaze.x < 0 && FACE_POSES.recalling.gaze.y < 0, 'recalling looks up and left');
  assert.ok(FACE_POSES.thinking.gaze.y < -8, 'thinking looks up');
  assert.equal(FACE_POSES.thinking.blink, true, 'thinking blinks naturally');
  assert.ok(MOTION[FACE_POSES.thinking.motion].period >= 3000, 'thinking micro-motion is calm and unhurried');
  assert.ok(MOTION[FACE_POSES.thinking.motion].amount <= 4, 'thinking gaze shift stays restrained');
  assert.deepEqual(FACE_POSES.writing.gaze, {x: -10, y: 2}, 'writing keeps 0-0’s look down at the work');
  assert.deepEqual(FACE_POSES.idle.gaze, {x: 11, y: -8}, 'idle keeps 0-1’s upward gaze');
  assert.ok(FACE_POSES.searching.left.open > 1 && FACE_POSES.noticing.left.open > 1, 'searching and noticing open wide');
});

test('blinks come every few seconds, inside the configured window', () => {
  assert.equal(blinkGap(0), BLINK.minGap);
  assert.equal(blinkGap(1), BLINK.maxGap);
  assert.equal(blinkGap(-3), BLINK.minGap);
  assert.ok(blinkGap(0.5) > BLINK.minGap && blinkGap(0.5) < BLINK.maxGap);
});

test('phone, memory, runtime, web and file tools map by their chat title key', () => {
  for (const titleKey of ['tap', 'openApp', 'observeScreen', 'screenshot', 'swipe', 'typeText', 'phoneTool', 'handOverScreen']) {
    assert.deepEqual(toolMood(tool({titleKey})), {expression: 'phone', line: 'phone'}, titleKey);
  }
  assert.deepEqual(toolMood(tool({titleKey: 'runtimeExec', node: 'macmini'})), {expression: 'computer', line: 'computer'});
  assert.deepEqual(toolMood(tool({titleKey: 'runtimeRunPrompt'})), {expression: 'computer', line: 'delegate'});
  assert.deepEqual(toolMood(tool({titleKey: 'memorySearch'})), {expression: 'recalling', line: 'recall'});
  assert.deepEqual(toolMood(tool({titleKey: 'memoryRead'})), {expression: 'recalling', line: 'recall'});
  assert.deepEqual(toolMood(tool({titleKey: 'memoryCapture'})), {expression: 'writing', line: 'note'});
  assert.deepEqual(toolMood(tool({type: 'webSearch', titleKey: 'webSearch'})), {expression: 'searching', line: 'search'});
  assert.deepEqual(toolMood(tool({type: 'fileChange', titleKey: 'fileChange', text: 'src/chat/avatarExpression.ts'})),
    {expression: 'writing', line: 'write', subject: 'avatarExpressi….ts'});
  assert.deepEqual(toolMood(tool({type: 'fileChange', titleKey: 'fileChange', text: ''})), {expression: 'writing', line: 'write'});
  assert.deepEqual(toolMood(tool({titleKey: 'compaction'})), {expression: 'thinking', line: 'tidy'});
  assert.deepEqual(toolMood(tool({titleKey: 'review'})), {expression: 'reading', line: 'check'});
  assert.deepEqual(toolMood(tool({titleKey: 'collaboration'})), {expression: 'computer', line: 'helper'});
});

test('content call methods: delegate/*, sessions/*, assets/*, ambient/*', () => {
  const call = (method) => cmd(`content call --uri content://org.agentos.haipro.control --method ${method} --arg '{}'`);
  assert.deepEqual(toolMood(call('delegate/start')), {expression: 'computer', line: 'delegate'});
  assert.deepEqual(toolMood(call('delegate/status')), {expression: 'computer', line: 'delegateCheck'});
  assert.deepEqual(toolMood(call('delegate/list')), {expression: 'computer', line: 'delegateCheck'});
  assert.deepEqual(toolMood(call('projects/list')), {expression: 'reading', line: 'check'});
  assert.deepEqual(toolMood(call('remote/run')), {expression: 'computer', line: 'computer'});
  assert.deepEqual(toolMood(call('sessions/list')), {expression: 'recalling', line: 'recall'});
  assert.deepEqual(toolMood(call('sessions/read')), {expression: 'recalling', line: 'recall'});
  assert.deepEqual(toolMood(call('assets/facts')), {expression: 'recalling', line: 'recall'});
  assert.deepEqual(toolMood(call('assets/facts/set')), {expression: 'writing', line: 'note'});
  assert.deepEqual(toolMood(call('assets/cards/delete')), {expression: 'writing', line: 'note'});
  assert.deepEqual(toolMood(call('ambient/recent')), {expression: 'noticing', line: 'notice'});
  assert.deepEqual(toolMood(call('heartbeat/tick')), {expression: 'running', line: 'run'});
  assert.deepEqual(commandMood('content call --user "$U" --uri "$N" --method recall --arg \'{"limit":1}\''), {expression: 'recalling', line: 'recall'});
  // Wrapped by the shell, as Codex records it.
  assert.deepEqual(commandMood(`/bin/bash -lc 'content call --uri "$O" --method sessions/list'`), {expression: 'recalling', line: 'recall'});
});

test('shell commands: reading, writing, the web, everything else', () => {
  assert.equal(commandLine(`/bin/zsh -lc "sed -n 1,80p src/app.ts"\nline 1`), 'sed -n 1,80p src/app.ts');
  assert.equal(commandLine(`bash -c 'cat a.txt'`), 'cat a.txt');
  assert.deepEqual(commandMood('/bin/bash -lc "sed -n 1,80p src/app.ts"'), {expression: 'reading', line: 'read', subject: 'app.ts'});
  assert.deepEqual(commandMood('cat README.md'), {expression: 'reading', line: 'read', subject: 'README.md'});
  assert.deepEqual(commandMood('cd system/agent-app && head -40 package.json'), {expression: 'reading', line: 'read', subject: 'package.json'});
  assert.deepEqual(commandMood('rg -n "avatar" src'), {expression: 'reading', line: 'read'});
  assert.deepEqual(commandMood('ls -la'), {expression: 'reading', line: 'read'});
  assert.deepEqual(commandMood("sed -i 's/a/b/' src/x.ts"), {expression: 'writing', line: 'write', subject: 'x.ts'});
  assert.deepEqual(commandMood('echo hi > notes.md'), {expression: 'writing', line: 'write', subject: 'notes.md'});
  assert.deepEqual(commandMood('apply_patch <<EOF'), {expression: 'writing', line: 'write'});
  assert.deepEqual(commandMood('npm test 2>&1 | tail -5'), {expression: 'running', line: 'run'});
  assert.deepEqual(commandMood('make >/dev/null'), {expression: 'running', line: 'run'});
  assert.deepEqual(commandMood('curl -s https://example.com'), {expression: 'searching', line: 'search'});
  assert.deepEqual(commandMood('FOO=1 sudo ls /data'), {expression: 'reading', line: 'read'});
  assert.deepEqual(commandMood('./gradlew assemble'), {expression: 'running', line: 'run'});
  assert.deepEqual(commandMood(''), {expression: 'running', line: 'run'});
});

test('tools known only by name (agy, other MCP servers)', () => {
  assert.equal(namedToolMood('view_file').expression, 'reading');
  assert.equal(namedToolMood('list_dir').expression, 'reading');
  assert.equal(namedToolMood('replace_file_content').expression, 'writing');
  assert.equal(namedToolMood('write_to_file').expression, 'writing');
  assert.equal(namedToolMood('run_command').expression, 'running');
  assert.equal(namedToolMood('search_web').expression, 'searching');
  assert.equal(namedToolMood('read_url_content').expression, 'searching', 'a web page is the web, not a file');
  assert.equal(namedToolMood('taku_memory · memory search').expression, 'recalling');
  assert.equal(namedToolMood('weather · forecast').expression, 'running');
  assert.equal(namedToolMood('weather · forecast').line, 'tool');
  assert.equal(toolMood(tool({type: 'dynamicToolCall', name: 'view_file'})).expression, 'reading');
});

test('file names: short, truncated with their extension, never anything unsafe', () => {
  assert.equal(shortFileName('src/chat/app.ts'), 'app.ts');
  assert.equal(shortFileName('"src/chat/app.ts"'), 'app.ts');
  const long = shortFileName('system/agent-app/src/components/AgentChatScreen.tsx');
  assert.equal(long, 'AgentChatScre….tsx');
  assert.ok([...long].length <= SUBJECT_MAX);
  assert.equal([...shortFileName('一个非常非常非常非常非常非常长的中文文件名.md')].length, SUBJECT_MAX);
  assert.equal(shortFileName('averyveryveryverylongnamewithoutextension'), 'averyveryveryvery…');
  for (const unsafe of ['', '/', '.env', 'config/.npmrc', 'secrets.json', 'api_key.txt', 'release.keystore', 'id.pem',
    'https://example.com/a.ts', 'a;rm x', '$(whoami)', '-n', 'a b.txt', 'credentials.json', 'x\u0007.ts']) {
    assert.equal(shortFileName(unsafe), undefined, JSON.stringify(unsafe));
  }
  assert.equal(shortFileName('keyboard.ts'), 'keyboard.ts', 'only whole key-like words are hidden');
});

test('first-person lines in Chinese and English, with a file name when there is one', () => {
  const zh = (mood) => avatarLineText(mood, 'zh'), en = (mood) => avatarLineText(mood, 'en');
  assert.equal(zh({expression: 'reading', line: 'read'}), '我在看这个文件');
  assert.equal(zh({expression: 'reading', line: 'read', subject: 'app.ts'}), '我在看 app.ts');
  assert.equal(zh({expression: 'writing', line: 'write'}), '我在改这个文件');
  assert.equal(zh({expression: 'writing', line: 'write', subject: 'app.ts'}), '我在改 app.ts');
  assert.equal(zh({expression: 'running', line: 'run'}), '我在跑命令');
  assert.equal(zh({expression: 'phone', line: 'phone'}), '我在操作手机');
  assert.equal(zh({expression: 'computer', line: 'computer'}), '我在操作电脑');
  assert.equal(zh({expression: 'computer', line: 'delegate'}), '我在让 Mac 干活');
  assert.equal(zh({expression: 'searching', line: 'search'}), '我在上网查资料');
  assert.equal(zh({expression: 'recalling', line: 'recall'}), '我在翻之前的记录');
  assert.equal(zh({expression: 'noticing', line: 'notice'}), '我刚注意到条新动静');
  assert.equal(zh({expression: 'thinking', line: 'think'}), '我想一下…');
  assert.equal(zh(HAPPY), '搞定啦');
  assert.equal(zh(CONFUSED), '这儿卡了下，我再看看');
  assert.equal(en({expression: 'reading', line: 'read'}), 'I’m reading this file');
  assert.equal(en({expression: 'reading', line: 'read', subject: 'app.ts'}), 'I’m reading app.ts');
  assert.equal(en({expression: 'computer', line: 'computer'}), 'I’m working on the computer');
  assert.equal(en(HAPPY), 'All done');
  assert.equal(zh(IDLE), '', 'idle folds the bubble away');
  assert.equal(zh({expression: 'thinking'}), '', 'no line, no bubble');
  // A subject on a line without a file form is ignored.
  assert.equal(zh({expression: 'running', line: 'run', subject: 'x.ts'}), '我在跑命令');
  // Every line in both languages, all spoken by Taku itself.
  const lines = ['read', 'write', 'note', 'run', 'phone', 'computer', 'delegate', 'delegateCheck', 'search', 'recall', 'notice',
    'think', 'tidy', 'check', 'helper', 'tool', 'done', 'stuck'];
  for (const line of lines) {
    const chinese = zh({expression: 'idle', line}), english = en({expression: 'idle', line});
    assert.ok(chinese && english, line);
    assert.ok(!/正在|Agent|执行中|读取/.test(chinese), `${line}: no machine voice in Chinese (${chinese})`);
    assert.ok(!/^(Reading|Running|Executing|Agent)\b/.test(english), `${line}: no machine voice in English (${english})`);
    if (!['think', 'done', 'stuck'].includes(line)) {
      assert.ok(chinese.startsWith('我'), `${line}: Chinese speaks as 我`);
      assert.ok(/^I([’']m)? /.test(english), `${line}: English speaks as I`);
    }
    assert.ok([...chinese].length <= 12, `${line}: one short line (${chinese})`);
  }
});

test('the live mood follows the reply: tool, stumble, thinking, an event, streaming words', () => {
  assert.equal(liveMood({running: false, reply: reply()}), null);
  assert.deepEqual(liveMood({running: true, reply: reply({thinking: {id: 't', text: '', active: true}})}), {expression: 'thinking', line: 'think'});
  assert.deepEqual(liveMood({running: true, reply: null}), {expression: 'thinking', line: 'think'});
  const reading = running(cmd('cat app.ts'));
  assert.deepEqual(liveMood({running: true, reply: reply({activity: [reading]})}), {expression: 'reading', line: 'read', subject: 'app.ts'});
  // The newest running call wins over older finished ones.
  const done = {...cmd('ls'), status: 'completed'};
  assert.equal(liveMood({running: true, reply: reply({activity: [done, running(tool({titleKey: 'tap'}))]})}).expression, 'phone');
  // A failed call with nothing after it: a small stumble.
  assert.deepEqual(liveMood({running: true, reply: reply({activity: [{...cmd('npm test'), status: 'failed'}]})}), CONFUSED);
  // An event woke this turn and no tool has run yet.
  assert.deepEqual(liveMood({running: true, reply: reply(), wokenByEvent: true}), {expression: 'noticing', line: 'notice'});
  assert.equal(liveMood({running: true, reply: reply({activity: [done]}), wokenByEvent: true}).expression, 'thinking');
  // While its words stream into the chat, the face stays thoughtful and the bubble folds.
  const speaking = liveMood({running: true, reply: reply({parts: [{id: 'p', text: 'Hi', active: true}]})});
  assert.deepEqual(speaking, {expression: 'thinking'});
});

test('the turn ending: a short smile, a puzzled look on failure, quiet when stopped', () => {
  const working = {expression: 'reading', line: 'read'};
  assert.deepEqual(settleMood(working, null, 'completed'), {mood: HAPPY, holdMs: HAPPY_MS});
  assert.deepEqual(settleMood(working, null, 'running'), {mood: HAPPY, holdMs: HAPPY_MS});
  assert.deepEqual(settleMood(working, null, 'failed'), {mood: CONFUSED, holdMs: CONFUSED_MS});
  assert.deepEqual(settleMood(working, null, 'stopped'), {mood: IDLE});
  assert.deepEqual(settleMood({expression: 'thinking'}, null, 'completed'), {mood: HAPPY, holdMs: HAPPY_MS});
  assert.deepEqual(settleMood(null, null), {mood: IDLE});
  assert.deepEqual(settleMood(IDLE, null, 'completed'), {mood: IDLE}, 'no smile without work');
  assert.deepEqual(settleMood(working, {expression: 'phone', line: 'phone'}), {mood: {expression: 'phone', line: 'phone'}});
  assert.ok(HAPPY_MS >= 1500 && HAPPY_MS <= 2000, 'the smile lasts 1.5–2 s');
});

test('quick tools are held a moment; the end of a turn is shown at once', () => {
  const reading = {expression: 'reading', line: 'read'}, writing = {expression: 'writing', line: 'write'};
  assert.equal(dwellDelay(reading, writing, 1000, 1100), MIN_DWELL_MS - 100);
  assert.equal(dwellDelay(reading, writing, 1000, 1000 + MIN_DWELL_MS + 1), 0);
  assert.equal(dwellDelay(reading, {...reading, subject: 'b.ts'}, 1000, 1100), 0, 'same face: just new words');
  assert.equal(dwellDelay(IDLE, writing, 1000, 1001), 0, 'starting work shows at once');
  assert.equal(dwellDelay(reading, HAPPY, 1000, 1001), 0);
  assert.equal(dwellDelay(reading, CONFUSED, 1000, 1001), 0);
  assert.ok(sameMood({expression: 'reading', line: 'read'}, {expression: 'reading', line: 'read'}));
  assert.ok(!sameMood({expression: 'reading', line: 'read'}, {expression: 'reading', line: 'read', subject: 'a.ts'}));
});

test('the coarse state alone: working looks down at the work, an unread reply is noticed', () => {
  assert.equal(expressionForBotState('working'), 'writing');
  assert.equal(expressionForBotState('idle'), 'idle');
  assert.equal(expressionForBotState('message'), 'noticing');
});

/** A fake clock: timers run when time is advanced past them. */
function fakeClock() {
  let now = 0, next = 1;
  const timers = new Map();
  return {
    now: () => now,
    setTimer: (run, ms) => { const id = next++; timers.set(id, {run, at: now + ms}); return id; },
    clearTimer: id => timers.delete(id),
    advance(ms) {
      const end = now + ms;
      for (;;) {
        const due = [...timers].filter(([, t]) => t.at <= end).sort((a, b) => a[1].at - b[1].at)[0];
        if (!due) break;
        timers.delete(due[0]); now = due[1].at; due[1].run();
      }
      now = end;
    },
    pending: () => timers.size,
  };
}

test('over time: work, a held burst, the smile, then idle again', () => {
  const clock = fakeClock(), seen = [];
  const driver = createMoodDriver(null, mood => seen.push(mood.expression), clock);
  assert.equal(driver.mood.expression, 'idle');
  driver.update({expression: 'thinking', line: 'think'}, 'running');
  assert.deepEqual(seen, ['thinking'], 'work shows at once');
  clock.advance(100);
  driver.update({expression: 'reading', line: 'read'}, 'running');
  driver.update({expression: 'writing', line: 'write'}, 'running');
  assert.equal(driver.mood.expression, 'thinking', 'a quick burst waits its turn');
  clock.advance(MIN_DWELL_MS);
  assert.deepEqual(seen, ['thinking', 'writing'], 'the burst lands on its newest tool, skipping the one in between');
  driver.update(null, 'completed');
  assert.equal(driver.mood.expression, 'happy', 'the end of a turn shows at once');
  clock.advance(HAPPY_MS - 1);
  assert.equal(driver.mood.expression, 'happy');
  driver.update(null, 'completed');
  clock.advance(1);
  assert.equal(driver.mood.expression, 'idle', 'a late status update does not restart the smile');
  assert.deepEqual(seen, ['thinking', 'writing', 'happy', 'idle']);
  assert.equal(clock.pending(), 0);
});

test('over time: a failed turn looks puzzled, then settles; a stopped one goes quiet', () => {
  const clock = fakeClock();
  const failed = createMoodDriver({expression: 'running', line: 'run'}, () => {}, clock);
  failed.update(null, 'failed');
  assert.deepEqual(failed.mood, CONFUSED);
  clock.advance(CONFUSED_MS);
  assert.deepEqual(failed.mood, IDLE);
  const stopped = createMoodDriver({expression: 'running', line: 'run'}, () => {}, clock);
  stopped.update(null, 'stopped');
  assert.deepEqual(stopped.mood, IDLE);
});

test('over time: a new turn during the smile takes over, and dispose clears every timer', () => {
  const clock = fakeClock();
  const driver = createMoodDriver({expression: 'reading', line: 'read'}, () => {}, clock);
  driver.update(null, 'completed');
  assert.deepEqual(driver.mood, HAPPY);
  clock.advance(500);
  driver.update({expression: 'phone', line: 'phone'}, 'running');
  assert.equal(driver.mood.expression, 'phone');
  clock.advance(HAPPY_MS * 2);
  assert.equal(driver.mood.expression, 'phone', 'the old smile timer no longer fires');
  driver.update({expression: 'searching', line: 'search'}, 'running');
  assert.ok(clock.pending() > 0 || driver.mood.expression === 'searching');
  driver.dispose();
  assert.equal(clock.pending(), 0);
});

test('dwell: only working faces replacing each other wait', () => {
  const reading = {expression: 'reading', line: 'read'};
  assert.equal(dwellDelay(reading, IDLE, 1000, 1001), 0, 'the turn ending (stopped) shows at once');
  assert.equal(dwellDelay(HAPPY, reading, 1000, 1001), 0, 'a new turn takes over the smile');
  assert.equal(dwellDelay(CONFUSED, reading, 1000, 1001), 0);
});

test('language: the bubble speaks the conversation’s language before the phone’s', () => {
  const msg = (role, text, parts = []) => ({role, text, parts});
  const zhChat = [msg('user', '帮我看看 app.ts 有什么问题'), msg('assistant', '')];
  // An English phone chatting in Chinese hears Chinese: 「我想一下…」, not "Let me think…".
  assert.equal(avatarLanguage(zhChat, 'en'), 'zh');
  assert.equal(avatarLineText({expression: 'thinking', line: 'think'}, avatarLanguage(zhChat, 'en')), '我想一下…');
  assert.equal(avatarLineText({expression: 'reading', line: 'read'}, avatarLanguage(zhChat, 'en')), '我在看这个文件');
  // Chinese in the newest reply alone (or only in its parts) is enough.
  assert.equal(avatarLanguage([msg('user', 'ok'), msg('assistant', '', [{text: '好的，我来处理'}])], 'en'), 'zh');
  // Only the newest message and the newest reply count: older Chinese does not hold an English chat.
  assert.equal(avatarLanguage([msg('user', '你好'), msg('assistant', '你好！'), msg('user', 'Check the build'), msg('assistant', 'Sure')], 'en'), 'en');
  // An empty running reply or an event wake (no text) is skipped to the latest one with words.
  assert.equal(avatarLanguage([msg('assistant', '已经改好了'), msg('user', ''), msg('assistant', '')], 'en'), 'zh');
  // No Chinese anywhere, or no messages: the phone's language.
  assert.equal(avatarLanguage([msg('user', 'Check the build'), msg('assistant', 'On it')], 'en'), 'en');
  assert.equal(avatarLanguage([msg('user', 'Check the build')], 'zh'), 'zh');
  assert.equal(avatarLanguage([], 'en'), 'en');
});

test('bubble: a solid themed capsule beside the face in the title row, taking no row of its own', async () => {
  const {readFile} = await import('node:fs/promises');
  const bubble = await readFile(new URL('./TakuHeaderFace.tsx', import.meta.url), 'utf8');
  const theme = await readFile(new URL('./chatTheme.ts', import.meta.url), 'utf8');
  const screen = await readFile(new URL('../components/AgentChatScreen.tsx', import.meta.url), 'utf8');
  // Its fill is the dedicated solid token, never the translucent glass, with a hairline edge and a layer above the list.
  assert.match(bubble, /backgroundColor: chatColors\.avatarBubble\b/);
  assert.match(bubble, /borderColor: chatColors\.avatarBubbleEdge/);
  assert.doesNotMatch(bubble, /backgroundColor: chatColors\.glass/);
  assert.match(bubble, /zIndex: 2/);
  const fills = [...theme.matchAll(/avatarBubble: '([^']+)'/g)].map(match => match[1]);
  assert.deepEqual(fills, ['#262626', '#FFFFFF'], 'dark and light each have an opaque fill');
  for (const fill of fills) assert.match(fill, /^#[0-9A-F]{6}$/i, `${fill} is opaque`);
  // The line lives beside the face, so the conversation no longer starts lower for it; it speaks the chat's language.
  assert.match(screen, /listTopPadding = contentTop \+ \(banner \? Math\.max\(errorHeight, 56\) : 0\)/);
  assert.doesNotMatch(screen, /AVATAR_BUBBLE_ROOM|bubbleRoom|<AvatarBubble\b/);
  assert.match(screen, /avatarLanguage\(blocks, language\)/);
  assert.match(screen, /<TakuHeaderFace state=\{mainBotState\} mood=\{banner \? \{expression: takuMood\.expression\} : takuMood\} language=\{bubbleLanguage\}/);
});
