import type {Language} from './index';

const en = {
  statusUnavailable: 'Account status is unavailable.',
  pageUnavailable: 'The account service returned an invalid authorization page.',
  browserRequired: 'A browser is required to open this page.',
  cancelSignIn: 'Cancel this sign-in',
  refreshStatus: 'Refresh connection status',
  cancel: 'Cancel',
  working: 'Working…',
  errorUser: 'Accounts are unavailable for this Android user.',
  errorGeneric: 'The service is unavailable. Try again.',
  agyTitle: 'Gemini (Antigravity)',
  agyIntro: 'Taku runs the Antigravity CLI (agy acp) on this phone with your own Google subscription and a private sign-in.',
  agyMissing: 'The Antigravity CLI (agy) is not installed on this phone.',
  agyChecking: 'Checking the Gemini sign-in…',
  agyNeedsLogin: 'Sign in with Google to use Gemini.',
  agyReady: 'Signed in. Gemini is ready.',
  agyReadyPlan: 'Signed in · {plan}',
  agyActive: 'The main assistant uses Gemini.',
  agyUnavailable: 'Gemini is unavailable right now. Refresh later.',
  agyStarting: 'Preparing Google sign-in…',
  agyPending: 'Sign in on Google’s page, then paste the code it shows here.',
  agyVerifying: 'Code sent. Confirming the sign-in…',
  agyFailed: 'The sign-in was not completed. Sign in again.',
  agySignIn: 'Sign in with Google',
  agyOpenPage: 'Open Google sign-in page',
  agyCodeField: 'Authorization code',
  agySubmitCode: 'Submit code',
  agyUse: 'Use {model} for the main assistant',
  agyUsed: 'The main assistant now uses Gemini. It applies to the next turn.',
  agyResting: 'Quota used up until {until}.',
  errorAgy: 'Gemini could not complete this step. Refresh and try again.',
  errorInvalidCode: 'Paste the complete authorization code Google showed, without spaces.',
  errorAgySignIn: 'Sign in with Google first.',
  errorAgyChecking: 'Still checking the sign-in. Try again in a moment.',
  errorAgyModel: 'This Gemini model is not offered by the ACP session. Refresh and pick another.',
  errorAgyUntrusted: 'agy is not at a trusted system path.',
  agyPath: 'Path · {value}',
  agyVersion: 'Version · {value}',
  agyAcp: 'Protocol · {value}',
  agyModels: 'Models offered by the session',
  agyEfforts: 'Thinking levels · {value}',
  agyNoModels: 'The session has not listed its models yet. Refresh after signing in.',
  errorTasksRunning: 'Tasks are still running or queued. Switch after they finish.',
} as const;

export type AccountTextKey = keyof typeof en;

const zh: Record<AccountTextKey, string> = {
  statusUnavailable: '暂时无法读取账号状态。',
  pageUnavailable: '账号服务返回的授权页面无效。',
  browserRequired: '需要浏览器才能打开此页面。',
  cancelSignIn: '取消本次登录',
  refreshStatus: '刷新连接状态',
  cancel: '取消',
  working: '处理中…',
  errorUser: '当前 Android 用户无法使用账号功能。',
  errorGeneric: '服务暂不可用，请重试。',
  agyTitle: 'Gemini（Antigravity）',
  agyIntro: 'Taku 在本机运行 Antigravity CLI（agy acp），使用你自己的 Google 订阅和独立的私有登录。',
  agyMissing: '这台手机尚未安装 Antigravity CLI（agy）。',
  agyChecking: '正在检查 Gemini 登录状态…',
  agyNeedsLogin: '请使用 Google 登录以使用 Gemini。',
  agyReady: '已登录，Gemini 可以使用。',
  agyReadyPlan: '已登录 · {plan}',
  agyActive: '主助手正在使用 Gemini。',
  agyUnavailable: 'Gemini 暂不可用，请稍后刷新。',
  agyStarting: '正在准备 Google 登录…',
  agyPending: '请在 Google 页面完成登录，再把页面显示的授权码粘贴到这里。',
  agyVerifying: '授权码已提交，正在确认登录…',
  agyFailed: '登录未完成，请重新登录。',
  agySignIn: '使用 Google 登录',
  agyOpenPage: '打开 Google 登录页面',
  agyCodeField: '授权码',
  agySubmitCode: '提交授权码',
  agyUse: '主助手使用 {model}',
  agyUsed: '主助手已切换为 Gemini，从下一轮开始生效。',
  agyResting: '额度已用完，{until} 后恢复。',
  errorAgy: 'Gemini 未能完成此步骤，请刷新后重试。',
  errorInvalidCode: '请粘贴 Google 显示的完整授权码，不要包含空格。',
  errorAgySignIn: '请先使用 Google 登录。',
  errorAgyChecking: '仍在检查登录状态，请稍后再试。',
  errorAgyModel: 'ACP 会话未提供这个 Gemini 模型，请刷新后另选。',
  errorAgyUntrusted: 'agy 不在受信任的系统路径。',
  agyPath: '路径 · {value}',
  agyVersion: '版本 · {value}',
  agyAcp: '协议 · {value}',
  agyModels: '会话提供的模型',
  agyEfforts: '思考档位 · {value}',
  agyNoModels: '会话尚未列出模型，登录后请刷新。',
  errorTasksRunning: '仍有任务在运行或排队，请完成后再切换。',
};

export type AccountText = (key: AccountTextKey, values?: Record<string, string>) => string;

export function accountTextFor(language: Language): AccountText {
  const table = language === 'zh' ? zh : en;
  return (key, values) => {
    let text: string = table[key];
    if (values) for (const [name, value] of Object.entries(values)) text = text.replace(`{${name}}`, value);
    return text;
  };
}
