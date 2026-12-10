import type {MessageBlock, MessageQuote, SessionView} from './session.ts';

export const FIRST_RESPONSE_TIMEOUT_MS = 60_000;
export type ResponseErrorKey = 'replyTimeout' | 'replyFailed';
export interface OptimisticSubmission {
  threadId: string;
  requestId: string;
  text: string;
  action: 'sendMessage' | 'steer';
  expectedTurnId?: string;
  startedAt: number;
  baselineBlockIds: string[];
  baselineTurnIds: string[];
  state: 'sending' | 'accepted' | 'failed' | 'timedOut' | 'settled' | 'stopped';
  correlationPending?: boolean;
  nonDeliverable?: boolean;
  taskId?: string;
  turnId?: string;
  userBlockId?: string;
  assistantBlockId?: string;
  error?: string;
  /** Code of a task message in `error`, localized when shown. */
  errorCode?: string;
  errorKey?: ResponseErrorKey;
  /** The quote the message was sent with, shown under it until the native record carries it. */
  quote?: MessageQuote;
  /**
   * Its delivery could not be confirmed and the request stays pending: the pending-send card is the
   * one place that says so (with Check delivery), so the message shows no error of its own.
   */
  deliveryUnconfirmed?: boolean;
  /**
   * Sent while a turn ran on a runtime that takes no input mid-turn (agy, the T3 Engine): accepted as the
   * conversation's next turn. It shows as the user's message with a quiet "Queued" until that turn starts,
   * and is not timed out as unanswered while it waits.
   */
  queued?: boolean;
  /**
   * How a message sent while a turn ran reached it (the gateway receipt's `steerMode`): `live` (injected into
   * the running turn, Codex), `boundary` (the turn yields at its next safe tool step and this runs next in the
   * same session, agy), `queued` (runs after the turn ends; `steerFallbackReason` says why) or `newTurn` (the
   * turn had already ended).
   */
  steerMode?: SteerMode;
  steerFallbackReason?: string;
}

export type SteerMode = 'live' | 'boundary' | 'queued' | 'newTurn';
const STEER_MODES: readonly string[] = ['live', 'boundary', 'queued', 'newTurn'];

/** Accepted and still waiting for the turn it was queued behind; its own turn has not started yet. */
export const waitingInQueue = (request: OptimisticSubmission) => Boolean(request.queued && request.state === 'accepted' && !request.userBlockId);

export function beginOptimisticSubmission(
  request: Pick<OptimisticSubmission, 'threadId' | 'requestId' | 'text' | 'action' | 'expectedTurnId'>,
  session: SessionView | null, now = Date.now(),
): OptimisticSubmission {
  return {...request, startedAt: now, baselineBlockIds: session?.blocks.map(block => block.id) || [],
    // Every earlier turn, blockless ones included: none of them can be this request's turn.
    baselineTurnIds: [...new Set([...(session?.turnIds || []), ...(session?.blocks.map(block => block.turnId) || [])])], state: 'sending'};
}

/** Reasoning counts: a model that is thinking has answered the request, so it never times out as unanswered. */
export const hasResponse = (block: MessageBlock | undefined) => Boolean(block && (block.text.trim() || block.parts?.some(part => part.card || part.menuAppPackage || part.replyState) || block.activity.length || block.attachments.length || block.thinking));

/** A rejected steer may have been published as a new, independently identified task. */
export function acceptOptimisticReceipt(request: OptimisticSubmission, receipt: Record<string, unknown>): OptimisticSubmission {
  const result = receipt.result !== null && typeof receipt.result === 'object' && !Array.isArray(receipt.result)
    ? receipt.result as Record<string, unknown> : null;
  const fallback = request.action === 'steer' && result?.queuedAfterTurn === true
    && typeof receipt.taskId === 'string' && /^[0-9]+$/.test(receipt.taskId);
  const reported = typeof result?.steerMode === 'string' && STEER_MODES.includes(result.steerMode) ? result.steerMode as SteerMode : undefined;
  // An older Assistant reports only queuedAfterTurn: that was always a wait for the turn's end.
  const steerMode = request.action !== 'steer' ? request.steerMode : fallback ? (reported && reported !== 'live' ? reported : 'queued') : reported || request.steerMode;
  const reason = typeof result?.steerFallbackReason === 'string' ? result.steerFallbackReason : undefined;
  return {...request, state: ['settled', 'stopped'].includes(request.state) ? request.state : 'accepted',
    taskId: typeof receipt.taskId === 'string' && receipt.taskId ? receipt.taskId : request.taskId,
    ...(steerMode ? {steerMode} : {}), ...(reason ? {steerFallbackReason: reason} : {}),
    ...(fallback ? {action: 'sendMessage' as const, expectedTurnId: undefined, queued: true} : {}), error: undefined, errorCode: undefined, errorKey: undefined, deliveryUnconfirmed: undefined};
}

/**
 * An accepted message whose turn will carry it without holding the next one back: a live steer (the running
 * turn takes it) or one queued as its own next task. Several can be sent in a row while a turn runs.
 */
export const carriedByRunningTurn = (request: OptimisticSubmission) => request.state === 'accepted'
  && (request.steerMode === 'live' || waitingInQueue(request) && Boolean(request.taskId));

/** Correlate only this request's new native records; receipts remain the delivery authority. */
export function reconcileOptimisticSubmission(request: OptimisticSubmission, session: SessionView | null, now = Date.now()): OptimisticSubmission {
  if (request.nonDeliverable) return (request.state === 'sending' || request.state === 'accepted')
    && now - request.startedAt >= FIRST_RESPONSE_TIMEOUT_MS
    ? {...request, state: 'timedOut', errorKey: 'replyTimeout'} : request;
  if (session && session.id !== request.threadId) return request;
  const blocks = session?.blocks || [];
  const taskMatches = Boolean(request.taskId && request.taskId === session?.taskId);
  const runtimeTurn = taskMatches ? session?.taskTurnId : '';
  const user = blocks.find(block => block.id === request.userBlockId) || blocks.find(block => block.role === 'user'
    && (!request.baselineBlockIds.includes(block.id) || Boolean(runtimeTurn)) && block.text.trim() === request.text
    && (!request.correlationPending || Boolean(runtimeTurn))
    && (request.action !== 'steer' || block.turnId === request.expectedTurnId)
    && (!runtimeTurn || block.turnId === runtimeTurn));
  const turnId = user?.turnId || runtimeTurn || request.turnId || (request.action === 'sendMessage' && !request.correlationPending && !request.queued
    ? blocks.find(block => block.role === 'assistant' && !request.baselineTurnIds.includes(block.turnId))?.turnId : '');
  const userIndex = user ? blocks.indexOf(user) : -1;
  const nextUserIndex = userIndex >= 0
    ? blocks.findIndex((block, index) => index > userIndex && block.role === 'user' && block.turnId === turnId)
    : -1;
  const segmentAssistant = userIndex >= 0 && blocks[userIndex + 1]?.role === 'assistant' && blocks[userIndex + 1].turnId === turnId
    ? blocks[userIndex + 1]
    : undefined;
  const assistant = blocks.find(block => block.id === request.assistantBlockId)
    || segmentAssistant
    || blocks.find((block, index) => block.role === 'assistant' && block.turnId === turnId
      && !request.baselineBlockIds.includes(block.id)
      && (request.action === 'steer' ? userIndex >= 0 && index > userIndex : (userIndex < 0 || index > userIndex))
      && (nextUserIndex < 0 || index < nextUserIndex));
  // Several messages of one turn (consecutive steers, or steers folded into one continuation) answered by a
  // single reply after the last of them: that reply answers this one too. Not claimed as its own block.
  const sharedReply = !assistant && nextUserIndex >= 0
    ? blocks.find((block, index) => index > nextUserIndex && block.role === 'assistant' && block.turnId === turnId && hasResponse(block))
    : undefined;
  let next = {...request, ...(turnId ? {turnId} : {}), ...(user ? {userBlockId: user.id} : {}),
    ...(assistant ? {assistantBlockId: assistant.id} : {}),
    // A queued message's wait for an answer starts with its own turn, not when it was queued.
    ...(user && waitingInQueue(request) ? {startedAt: now} : {})};
  if (hasResponse(assistant) || sharedReply) {
    next = {...next, state: 'settled', error: undefined, errorCode: undefined, errorKey: undefined, deliveryUnconfirmed: undefined};
  } else if (assistant?.status === 'stopped' || taskMatches && session?.taskState === 'cancelled') {
    next = {...next, state: 'stopped', error: undefined, errorCode: undefined, errorKey: undefined, deliveryUnconfirmed: undefined};
  } else if (taskMatches && (session?.taskFailure || session?.taskState === 'completed')
    || assistant && !assistant.active && ['failed', 'completed'].includes(assistant.status)
    || user && ['failed', 'completed'].includes(user.status) && !assistant) {
    next = {...next, state: 'failed', error: taskMatches ? session?.taskFailure?.message || undefined : undefined,
      errorCode: taskMatches ? session?.taskFailure?.messageCode || undefined : undefined, errorKey: 'replyFailed', deliveryUnconfirmed: undefined};
  } else if ((request.state === 'sending' || request.state === 'accepted') && !waitingInQueue(next)
    && now - next.startedAt >= FIRST_RESPONSE_TIMEOUT_MS) {
    next = {...next, state: 'timedOut', errorKey: 'replyTimeout'};
  }
  return Object.keys(next).every(key => next[key as keyof OptimisticSubmission] === request[key as keyof OptimisticSubmission]) ? request : next;
}

/** Reopening an accepted queued task uses the gateway's thread-scoped prompt, never demo data. */
export function recoverQueuedSubmission(session: SessionView, requests: readonly OptimisticSubmission[], now = Date.now()): OptimisticSubmission | null {
  const waiting = session.blocks.find(block => block.role === 'assistant' && block.active && !hasResponse(block));
  if (waiting && !requests.some(request => request.threadId === session.id
    && (request.turnId === waiting.turnId || request.assistantBlockId === waiting.id))) {
    const user = [...session.blocks.slice(0, session.blocks.indexOf(waiting))].reverse()
      .find(block => block.role === 'user' && block.turnId === waiting.turnId);
    const text = user?.text || (session.taskTurnId === waiting.turnId ? session.taskPrompt : '');
    if (text && !requests.some(request => request.threadId === session.id && request.text === text
      && request.state !== 'settled')) {
      return {...beginOptimisticSubmission({threadId: session.id, requestId: `turn-${waiting.turnId}`, text, action: 'sendMessage'}, session, now),
        state: 'accepted', turnId: waiting.turnId, userBlockId: user?.id, assistantBlockId: waiting.id,
        taskId: session.taskTurnId === waiting.turnId ? session.taskId : undefined};
    }
  }
  if (!session.queued || !session.taskId || !session.taskPrompt.trim()
    || requests.some(request => request.threadId === session.id && request.taskId === session.taskId)) return null;
  // Sideband task state can lag a completed streamed turn. Positive native evidence wins.
  if (session.taskTurnId && session.blocks.some(block => block.turnId === session.taskTurnId)) return null;
  if (requests.some(request => request.threadId === session.id && request.text === session.taskPrompt && !request.nonDeliverable)) return null;
  return {...beginOptimisticSubmission({threadId: session.id, requestId: `task-${session.taskId}`,
    text: session.taskPrompt, action: 'sendMessage'}, session, now), taskId: session.taskId, state: 'accepted'};
}
