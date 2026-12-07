import type {Language} from './index';

/**
 * Copy for the v2.0 workspace: the sidebar's Single Chat and Projects, the new-project sheet, the Task strip under the
 * title row and the Task run sheet (its prompt, its blocks, the steer box).
 */
const en = {
  // Sidebar.
  singleChat: 'Single Chat', personalAgent: 'Personal Agent', projects: 'Projects', newProject: 'New project',
  noProjects: 'No projects yet. A project keeps its own supervisor conversation and its Tasks.',
  searchProjects: 'Search projects', noMatchingProjects: 'No matching projects',
  localOnly: 'On this phone', running: '{count} running', projectsOlder: 'This system keeps projects on this phone only until HaiPro is updated.',
  // New project.
  projectName: 'Project name', projectNamePlaceholder: 'e.g. Checkout redesign', icon: 'Icon', defaultMac: 'Default computer (optional)',
  anyComputer: 'Any', workingDir: 'Working directory (optional)', workingDirPlaceholder: '~/work/repo', create: 'Create', cancel: 'Cancel',
  createFailed: 'Couldn’t create the project. Try again.',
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
  singleChat: 'Single Chat', personalAgent: '个人助理', projects: '项目', newProject: '新建项目',
  noProjects: '还没有项目。每个项目有自己的总控对话和任务。',
  searchProjects: '搜索项目', noMatchingProjects: '没有匹配的项目',
  localOnly: '仅本机', running: '{count} 个运行中', projectsOlder: '当前系统版本暂不支持云端项目，项目先保存在本机，更新 HaiPro 后同步。',
  projectName: '项目名', projectNamePlaceholder: '例如：结账页改版', icon: '图标', defaultMac: '默认电脑（可选）',
  anyComputer: '不指定', workingDir: '工作目录（可选）', workingDirPlaceholder: '~/work/repo', create: '创建', cancel: '取消',
  createFailed: '项目没有创建成功，请重试。',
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
