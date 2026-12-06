import type {Language} from './index';

const en = {
  title: 'Taku AI',
  back: 'Back',
  readingSettings: 'Reading settings…',
  unavailableTitle: 'System AI is temporarily unavailable',
  unavailableBody: 'Check the system service and retry',
  retry: 'Retry',
  refreshFailed: 'Could not refresh. Showing the last settings read. Tap to retry.',
  enableTitle: 'Enable Taku AI',
  enableSubtitle: 'Turning off pauses new AI requests',
  featuresTitle: 'Features',
  featuresSubtitle: 'Every feature runs on Gemini. Pick a model for a feature, or let it follow the default.',
  'scene.assistant': 'Main assistant',
  'scene.ime.vision': 'Input method vision',
  'scene.screen': 'Screen reading',
  'scene.memory.text': 'Memory',
  'scene.org.agentos.assistant.text': 'App text processing',
  unnamedModel: 'Unnamed model',
  followsDefault: 'Default · {model}',
  followsDefaultPlain: 'Follows the default Gemini model',
  modelUnavailable: 'Model not offered right now',
  notSignedIn: 'Sign in to Gemini under Accounts',
  appearanceTitle: 'Chat appearance',
  appearanceDark: 'Dark',
  appearanceDarkSubtitle: 'Default. A dark, translucent background over what is behind the chat',
  appearanceLight: 'Light',
  appearanceLightSubtitle: 'A light, translucent background over what is behind the chat',
  appearanceFailed: 'Could not change the chat appearance. Try again.',
  updated: 'Updated',
  undone: 'Undone',
  undo: 'Undo',
  updateFailed: 'Update failed. Check the current settings and retry',
  cancel: 'Cancel',
  selectModel: 'Choose a Gemini model',
  useDefault: 'Follow the default model',
  appliesImmediately: 'Applies immediately after selection',
  noModelsTitle: 'No Gemini models available',
  noModelsBody: 'Sign in to Gemini under Accounts, then refresh.',
} as const;

export type SystemAiTextKey = keyof typeof en;

const zh: Record<SystemAiTextKey, string> = {
  title: 'Taku AI',
  back: '返回',
  readingSettings: '正在读取设置…',
  unavailableTitle: '系统 AI 暂不可用',
  unavailableBody: '请检查系统服务后重试',
  retry: '重试',
  refreshFailed: '刷新失败，当前显示上次读取的设置。点按重试。',
  enableTitle: '启用 Taku AI',
  enableSubtitle: '关闭后将暂停新的 AI 请求',
  featuresTitle: '功能路由',
  featuresSubtitle: '所有功能均由 Gemini 运行。可为功能单独选择模型，或跟随默认模型。',
  'scene.assistant': '主助手',
  'scene.ime.vision': '输入法视觉',
  'scene.screen': '屏幕阅读',
  'scene.memory.text': '记忆',
  'scene.org.agentos.assistant.text': '应用文本处理',
  unnamedModel: '未命名模型',
  followsDefault: '默认 · {model}',
  followsDefaultPlain: '跟随默认 Gemini 模型',
  modelUnavailable: '该模型当前不可用',
  notSignedIn: '请在「账号」中登录 Gemini',
  appearanceTitle: '聊天外观',
  appearanceDark: '深色',
  appearanceDarkSubtitle: '默认。聊天背后的内容透过深色半透明背景显示',
  appearanceLight: '浅色',
  appearanceLightSubtitle: '聊天背后的内容透过浅色半透明背景显示',
  appearanceFailed: '无法更改聊天外观，请重试。',
  updated: '已更新',
  undone: '已撤销',
  undo: '撤销',
  updateFailed: '更新失败，请检查当前设置后重试',
  cancel: '取消',
  selectModel: '选择 Gemini 模型',
  useDefault: '跟随默认模型',
  appliesImmediately: '选择后立即生效',
  noModelsTitle: '暂无可用的 Gemini 模型',
  noModelsBody: '请在「账号」中登录 Gemini 后刷新。',
};

export type SystemAiScene =
  | 'assistant'
  | 'ime.vision'
  | 'screen'
  | 'memory.text'
  | 'org.agentos.assistant.text';

export type SystemAiText = ((key: SystemAiTextKey, values?: Record<string, string>) => string) & {
  scene: (scene: SystemAiScene) => string;
};

export function systemAiTextFor(language: Language): SystemAiText {
  const table = language === 'zh' ? zh : en;
  const t = ((key: SystemAiTextKey, values?: Record<string, string>) => {
    let text: string = table[key];
    if (values) for (const [name, value] of Object.entries(values)) text = text.replace(`{${name}}`, value);
    return text;
  }) as SystemAiText;
  t.scene = scene => t(`scene.${scene}`);
  return t;
}
