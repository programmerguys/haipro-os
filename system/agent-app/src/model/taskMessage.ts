import type {Language} from '../i18n';

/**
 * Taku's own task messages in the user's language (BUG-0057). The broker writes each one as
 * English `message` text, which the Agent and CLI read, plus a stable `messageCode`. A message
 * without a known code (a model's own task result, or an older broker) is shown as written.
 */
const MESSAGES: Record<string, [string, string]> = {
  TURN_FAILED: ['This turn failed. Please retry.', '本轮请求失败，请重试。'],
  TURN_TIMED_OUT: ['Execution timed out. Check the results of any actions.', '执行超时，请检查已执行操作的结果。'],
  TURN_STOPPED: ['Stopped. Completed actions will not be automatically undone.', '已停止。已完成的操作不会自动撤销。'],
  STOP_UNCONFIRMED: ['The conversation was interrupted, but the underlying process has not confirmed stopping. Check the results of any actions.',
    '对话已中断，但底层进程尚未确认停止，请检查已执行操作的结果。'],
  TURN_ENDED: ['This turn has ended. See the reply for the actual results.', '本轮已结束，实际结果请查看回复。'],
  BROKER_RESTARTED: ['The background service restarted without confirming this turn completed. Check any actions already taken before resubmitting.',
    '后台服务已重启，未能确认本轮是否完成。重新提交前，请检查已执行的操作。'],
  BACKGROUND_FAILED: ['Background execution failed. Check the results before retrying.', '后台执行失败，请先检查结果再重试。'],
  NETWORK_FAILED: ['Assistant network connection failed. Check the phone network and local proxy.', '助手网络连接失败，请检查手机网络和本地代理。'],
  CANCELLED_BEFORE_START: ['Cancelled before execution.', '已在开始执行前取消。'],
  WORKING: ['Taku is working. You can continue using your phone.', 'Taku 正在处理，你可以继续使用手机。'],
  STOPPING: ['Stopping. Completed actions will not be automatically undone.', '正在停止。已完成的操作不会自动撤销。'],
  PREPARING_SCREEN: ['Preparing the independent execution screen…', '正在准备独立执行屏幕…'],
  NO_ACCOUNT: ['This device has no connected account. Connect an account to start a conversation; your message draft remains on the phone.',
    '此设备尚未连接账号。连接账号后即可开始对话，消息草稿仍保留在手机上。'],
  RECORD_DAMAGED: ['The local task record is damaged. It was preserved and this turn was stopped. Check the results before resubmitting.',
    '本地任务记录已损坏，已保留原记录并停止本轮。重新提交前请检查结果。'],
};

/** Notes the broker appends after a message (`messageNotes`), in the order written. */
const NOTES: Record<string, [string, string]> = {
  HISTORY_UNSYNCED: ['History has not fully synchronized. Reopen the conversation to refresh.', '会话记录尚未完全同步，请重新打开会话以刷新。'],
  HARNESS_INCOMPLETE: ['Some Harness receipts have not been saved; native execution results are unchanged.', '部分 Harness 回执尚未保存，原生执行结果不受影响。'],
};

export function taskMessage(language: Language, code: string | undefined, message: string, notes: readonly string[] = []): string {
  const known = code ? MESSAGES[code] : undefined;
  // An unknown code or note (a newer broker) shows the broker's own text rather than part of it.
  if (!known || notes.some(note => !NOTES[note])) return message;
  const index = language === 'zh' ? 1 : 0;
  return [known[index], ...notes.map(note => NOTES[note][index])].join(index ? '' : ' ');
}
