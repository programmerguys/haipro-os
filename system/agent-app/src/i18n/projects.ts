import type {Language} from './index';

/**
 * Copy for the v2.0 workspace: the sidebar's Single Chat and Bots (the gateway's projects), the new-Bot form, the Task strip under the
 * title row and the Task run sheet (its prompt, its blocks, the steer box).
 */
const en = {
  // Sidebar: every project is a Bot of its own, talked to one on one (never a group).
  singleChat: 'Single Chat', personalAgent: 'Personal Agent', bots: 'Bots', newBot: 'New Bot',
  noBots: 'No Bots yet. Each Bot keeps its own memory and its own conversation, one on one, like texting a friend.',
  searchBots: 'Search Bots', noMatchingBots: 'No matching Bots',
  localOnly: 'On this phone', running: '{count} running', botsOlder: 'This system keeps Bots on this phone only until HaiPro is updated.',
  noMessages: 'No messages yet',
  activityThinking: 'Thinking…', activityReading: 'Reading files…', activityWriting: 'Editing files…',
  activityBrowsing: 'Using browser…', activitySearching: 'Searching…', activityComputer: 'Using computer…',
  activityPhone: 'Using phone…', activityRecalling: 'Checking history…', activityRunning: 'Running command…',
  activityWorking: 'Working…', activityNeedsYou: 'Needs you…', activityNoticing: 'Checking new activity…',
  // New Bot.
  botName: 'Name', botNamePlaceholder: 'e.g. TomorrowSee', look: 'Look',
  persona: 'In a sentence, who is it?', personaPlaceholder: 'e.g. Watches TomorrowSee’s releases and keeps it short.',
  linkComputer: 'Computer and folder (optional)', defaultMac: 'Computer',
  anyComputer: 'Any', workingDir: 'Working folder', workingDirPlaceholder: '~/work/repo', create: 'Create', cancel: 'Cancel',
  createFailed: 'Couldn’t create the Bot. Try again.',
  lookSparkle: 'Sparkle', lookGlasses: 'Glasses', lookAntenna: 'Antenna', lookBeret: 'Beret',
  lookShades: 'Shades', lookHeadphones: 'Headphones', lookCap: 'Cap', lookSprout: 'Sprout',
  // Strip.
  tasksHere: 'Tasks in this conversation', thisPhone: 'This phone',
  // All Tasks sheet.
  allTasks: 'All Tasks', allTasksCount: '{open} running · {count} in all', noTasks: 'No Tasks in this conversation yet.', imported: 'Imported',
  // Sheet.
  close: 'Close', prompt: 'PROMPT', steerLabel: '↳ Steer · added mid-run', steerPending: 'sending', steerPlaceholder: 'Steer this Task…',
  send: 'Send', stop: 'Stop', stopping: 'Stopping…', showMore: 'Show full output', showLess: 'Collapse',
  statusRunning: 'Running', statusNeedsYou: 'Needs you', statusDone: 'Done', statusFailed: 'Failed', statusStopped: 'Stopped',
  loadingRun: 'Reading the run…', runUnavailable: 'This run’s record could not be read right now.', noBlocks: 'No steps recorded yet.',
  waitingOutput: 'Waiting for output…', promptExpand: 'Show all', promptCollapse: 'Show less',
  noPrompt: 'The original instruction was not recorded.', steerFailed: 'Couldn’t send the instruction. It is back in the box.',
  steerUnsupported: 'This Task can’t take instructions from here.',
  steerBusy: 'This computer’s run takes the next instruction once its current turn ends.',
  kindThinking: 'Thinking', kindCommand: 'Command', kindFile: 'Files', kindSearch: 'Search', kindTool: 'Tool', kindResult: 'Result',
};

const zh: typeof en = {
  singleChat: 'Single Chat', personalAgent: '个人助理', bots: '我的 Bots', newBot: '新建 Bot',
  noBots: '还没有 Bot。每个 Bot 都有独立的记忆和专属对话，像跟朋友一对一聊天。',
  searchBots: '搜索 Bot', noMatchingBots: '没有匹配的 Bot',
  localOnly: '仅本机', running: '{count} 个运行中', botsOlder: '当前系统版本暂不支持云端 Bot，Bot 先保存在本机，更新 HaiPro 后同步。',
  noMessages: '还没有消息',
  activityThinking: '正在思考…', activityReading: '正在查看文件…', activityWriting: '正在编辑文件…',
  activityBrowsing: '正在操作浏览器…', activitySearching: '正在查资料…', activityComputer: '正在操作电脑…',
  activityPhone: '正在操作手机…', activityRecalling: '正在翻找记录…', activityRunning: '正在运行命令…',
  activityWorking: '正在处理…', activityNeedsYou: '等你处理…', activityNoticing: '正在查看新动静…',
  botName: '名字', botNamePlaceholder: '例如：TomorrowSee', look: '头像',
  persona: '一句话介绍它', personaPlaceholder: '例如：帮我盯着 TomorrowSee 的发布，说话简短直接。',
  linkComputer: '关联电脑与目录（可选）', defaultMac: '电脑',
  anyComputer: '不指定', workingDir: '工作目录', workingDirPlaceholder: '~/work/repo', create: '创建', cancel: '取消',
  createFailed: 'Bot 没有创建成功，请重试。',
  lookSparkle: '星芒', lookGlasses: '眼镜', lookAntenna: '天线', lookBeret: '贝雷帽',
  lookShades: '墨镜', lookHeadphones: '耳机', lookCap: '鸭舌帽', lookSprout: '嫩芽',
  tasksHere: '当前会话的任务', thisPhone: '本机',
  allTasks: '全部任务', allTasksCount: '{open} 个进行中 · 共 {count} 个', noTasks: '这个会话还没有任务。', imported: '外部导入',
  close: '关闭', prompt: 'PROMPT', steerLabel: '↳ 中途补充指令 · Steer', steerPending: '发送中', steerPlaceholder: '中途补充指令（Steer）…',
  send: '发送', stop: '停止', stopping: '正在停止…', showMore: '展开完整输出', showLess: '收起',
  statusRunning: '运行中', statusNeedsYou: '等你处理', statusDone: '已完成', statusFailed: '失败', statusStopped: '已停止',
  loadingRun: '正在读取执行记录…', runUnavailable: '暂时读不到这次执行的记录。', noBlocks: '还没有执行记录。',
  waitingOutput: '正在等待执行输出…', promptExpand: '展开全部', promptCollapse: '收起',
  noPrompt: '没有记录到原始指令。', steerFailed: '补充指令没有发出去，已放回输入框。',
  steerUnsupported: '这个任务暂不支持从这里补充指令。',
  steerBusy: '这台电脑上的任务要等当前这一轮结束后才能接收补充指令。',
  kindThinking: '思考', kindCommand: '命令', kindFile: '文件改动', kindSearch: '搜索', kindTool: '工具', kindResult: '结果',
};

export type ProjectsText = typeof en;
export const projectsTextFor = (language: Language): ProjectsText => language === 'zh' ? zh : en;
