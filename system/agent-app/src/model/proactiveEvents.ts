/**
 * Proactive event bus contract shared by the Proactivity page, the chat's proposal cards and the
 * native gateway.
 *
 * The task service (`ProactiveEventBus`, docs/proactive-event-bus.md) is the only authority. The
 * gateway's `events {operation, args}` action forwards one `proactiveEvents` control call, the same
 * one an Agent reaches through `events/<operation>` on open access, and the screens render what it
 * answers. Nothing here decides whether an event matters or grants anything: these helpers parse,
 * group and describe the bindings, proposals and events the bus already holds. Pure functions, free
 * of React and native imports.
 */

// ---- Gateway contract (must match AgentGatewayProtocol.EVENT_OPERATIONS and ProactiveEvents.CONTROL_FIELDS) ----

export type EventOperation = 'status' | 'list' | 'set' | 'delete' | 'authorize' | 'proposals' | 'confirm' | 'decline' | 'log';
export const EVENT_OPERATIONS: readonly EventOperation[] = ['status', 'list', 'set', 'delete', 'authorize', 'proposals', 'confirm', 'decline', 'log'];

export type EventCadence = 'immediate' | 'batch' | 'silent_buffer';
/** `wait` belongs to an agent's one-shot wait; the user surface writes the other two. */
export type EventAuthorization = 'preauthorized' | 'proposal' | 'wait';
export type EventPermissionMode = 'readOnly' | 'ask';
export const EVENT_CADENCES: readonly EventCadence[] = ['immediate', 'batch', 'silent_buffer'];

/** The bus's `doNotDisturb`: wakes that fall inside it wait for its end. Local wall clock, `HH:mm`. */
export interface QuietHours {start: string; end: string; timeZone: string}
export interface CronSchedule {expr: string; timeZone: string; nextFireAt: number; lastFiredAt: number}

export interface EventBinding {
  id: string;
  threadId: string;
  source: string;
  matchKey: string;
  cadence: EventCadence;
  debounceMs: number;
  batchWindowMs: number;
  quietWindowMs: number;
  authorization: EventAuthorization;
  permissionMode: EventPermissionMode;
  label: string;
  instructions: string;
  enabled: boolean;
  /** A one-shot wait: it closes after its first wake and cannot be edited. */
  once: boolean;
  expiresAt: number | null;
  createdBy: 'user' | 'agent';
  createdAt: number;
  updatedAt: number;
  revision: number;
  quietHours: QuietHours | null;
  cron: CronSchedule | null;
  /** Deliveries waiting for their timer, and events held for the next turn. Zero outside a `list` row. */
  pending: number;
  buffered: number;
}

/** A due wake of a binding that asks first: nothing runs until the user confirms it. */
export interface EventProposal {
  taskId: string;
  bindingId: string;
  threadId: string;
  eventIds: string[];
  createdAt: number;
  /** The binding as it was when the wake became due. */
  binding: EventBinding;
}

export interface EventRecord {
  id: string;
  source: string;
  matchKey: string;
  receivedAt: number;
  producer: {kind: string; id: string; threadId: string};
  /** Present only when the log was read with payloads. Outside content: shown as text, never acted on. */
  payload?: unknown;
}

export interface EventSourceEntry {source: string; producers: string[]; bindableBy: 'user' | 'user_or_agent'}

export interface EventStatus {
  bindings: number;
  events: number;
  pendingDeliveries: number;
  bufferedDeliveries: number;
  openProposals: number;
  limits: {bindingsPerConversation: number; bindings: number; proposalTtlMs: number; batchWindowMs: [number, number]; quietWindowMs: [number, number]};
  firstPartySources: EventSourceEntry[];
}

/**
 * Exact request bodies of `args`. The task service rejects unknown keys (`UNSUPPORTED_PARAMETER`),
 * so optional keys are omitted, never undefined. `doNotDisturb: null` removes a binding's window.
 */
export interface EventBindingSpec {
  id?: string;
  threadId?: string;
  source?: string;
  matchKey?: string;
  cadence?: EventCadence;
  batchWindowMs?: number;
  quietWindowMs?: number;
  doNotDisturb?: {start: string; end: string; timeZone?: string} | null;
  cron?: {expr: string; timeZone?: string};
  label?: string;
  instructions?: string;
  enabled?: boolean;
  authorization?: 'preauthorized' | 'proposal';
  permissionMode?: EventPermissionMode;
  expectedRevision?: number;
}
export interface EventParams {
  status: Record<string, never>;
  list: {threadId?: string};
  set: EventBindingSpec;
  delete: {id: string};
  authorize: {id: string; authorization: 'preauthorized' | 'proposal'; permissionMode?: EventPermissionMode; expectedRevision?: number};
  proposals: Record<string, never>;
  confirm: {taskId: string; permissionMode?: EventPermissionMode};
  decline: {taskId: string};
  log: {limit?: number; payloads?: boolean};
}

// ---- Repository ----

export type EventErrorCode =
  | 'UNAVAILABLE' | 'UNSUPPORTED' | 'LOCKED' | 'INVALID_RESPONSE' | 'INVALID_ARGUMENT' | 'NOT_FOUND' | 'STALE' | 'CLOSED'
  | 'CAPACITY' | 'INVALID_SCHEDULE' | 'INVALID_QUIET_HOURS' | 'NO_CONVERSATION' | 'PERMISSION_DENIED' | 'OPERATION_FAILED';
export type EventResult<T> = {ok: true; value: T} | {ok: false; code: EventErrorCode; message: string};

export interface ConfirmReceipt {taskId: string; state: 'queued'; permissionMode: EventPermissionMode}
export interface DeclineReceipt {taskId: string; state: 'declined'}
export interface DeleteReceipt {deleted: string; droppedDeliveries: number}

export interface ProactiveEventsRepository {
  status(): Promise<EventResult<EventStatus>>;
  bindings(threadId?: string): Promise<EventResult<EventBinding[]>>;
  proposals(): Promise<EventResult<EventProposal[]>>;
  /** Recent events, newest first, at most 200. Payloads only when asked. */
  log(limit: number, payloads: boolean): Promise<EventResult<EventRecord[]>>;
  save(spec: EventBindingSpec): Promise<EventResult<EventBinding>>;
  remove(id: string): Promise<EventResult<DeleteReceipt>>;
  authorize(id: string, authorization: 'preauthorized' | 'proposal', permissionMode?: EventPermissionMode, expectedRevision?: number): Promise<EventResult<EventBinding>>;
  confirm(taskId: string, permissionMode?: EventPermissionMode): Promise<EventResult<ConfirmReceipt>>;
  decline(taskId: string): Promise<EventResult<DeclineReceipt>>;
}

export const eventFailure = (code: EventErrorCode, message: string = code): {ok: false; code: EventErrorCode; message: string} => ({ok: false, code, message});

/** Maps gateway and bus codes (`AgentGatewayError.code`) onto the small set the screens explain. */
export function normalizeEventError(code: unknown): EventErrorCode {
  if (typeof code !== 'string' || !code) return 'UNAVAILABLE';
  // An Assistant from before the `events` gateway action, or a field this bus does not know.
  if (code === 'UNSUPPORTED_ACTION' || code === 'UNSUPPORTED_EVENT_OPERATION' || code === 'UNSUPPORTED_PARAMETER' || code === 'EVENT_ACTION_INVALID') return 'UNSUPPORTED';
  if (code === 'USER_LOCKED' || code === 'USER_UNAVAILABLE') return 'LOCKED';
  if (code === 'NATIVE_UNAVAILABLE' || code === 'GATEWAY_UNAVAILABLE' || code === 'RUNTIME_UNAVAILABLE' || code === 'EVENT_BUS_UNAVAILABLE'
    || code === 'SOURCE_UNAVAILABLE' || code === 'BUSY' || code === 'UNAVAILABLE') return 'UNAVAILABLE';
  if (code === 'EVENT_BINDING_NOT_FOUND' || code === 'EVENT_WAKE_NOT_FOUND') return 'NOT_FOUND';
  if (code === 'EVENT_BINDING_STALE_REVISION') return 'STALE';
  if (code === 'EVENT_PROPOSAL_NOT_OPEN') return 'CLOSED';
  if (code === 'EVENT_BINDING_CAPACITY' || code === 'EVENT_STORE_FULL') return 'CAPACITY';
  if (code === 'EVENT_CRON_INVALID' || code === 'EVENT_CRON_NEVER_FIRES' || code === 'EVENT_TIMEZONE_INVALID') return 'INVALID_SCHEDULE';
  if (code === 'EVENT_DND_INVALID') return 'INVALID_QUIET_HOURS';
  if (code === 'EVENT_THREAD_INVALID') return 'NO_CONVERSATION';
  if (code === 'PERMISSION_DENIED' || code === 'EVENT_SOURCE_USER_GRANT_REQUIRED' || code === 'EVENT_AUTHORIZATION_USER_ONLY' || code === 'EVENT_BINDING_USER_OWNED') return 'PERMISSION_DENIED';
  if (code === 'INVALID_RESPONSE') return 'INVALID_RESPONSE';
  if (code.startsWith('INVALID_') || /^EVENT_[A-Z_]+_(INVALID|TOO_LONG|OUT_OF_RANGE|RESERVED|IMMUTABLE)$/.test(code)) return 'INVALID_ARGUMENT';
  return 'OPERATION_FAILED';
}

// ---- Parsing (fail closed: a listener the page cannot read is never silently left out) ----

type Fields = Record<string, unknown>;
const fields = (value: unknown): Fields | null => value && typeof value === 'object' && !Array.isArray(value) ? value as Fields : null;
const text = (value: unknown): string => typeof value === 'string' ? value : '';
const count = (value: unknown): number => typeof value === 'number' && Number.isFinite(value) && value >= 0 ? Math.floor(value) : 0;
const THREAD = /^[a-f0-9-]{36}$/;
const CLOCK = /^([01]\d|2[0-3]):[0-5]\d$/;

export const isThreadId = (value: unknown): value is string => typeof value === 'string' && THREAD.test(value);
export const isClockTime = (value: unknown): value is string => typeof value === 'string' && CLOCK.test(value);
export const isCadence = (value: unknown): value is EventCadence => EVENT_CADENCES.includes(value as EventCadence);
const isPermissionMode = (value: unknown): value is EventPermissionMode => value === 'readOnly' || value === 'ask';
const isAuthorization = (value: unknown): value is EventAuthorization => value === 'preauthorized' || value === 'proposal' || value === 'wait';

function quietHours(value: unknown): QuietHours | null | undefined {
  if (value === undefined || value === null) return null;
  const window = fields(value);
  if (!window || !isClockTime(window.start) || !isClockTime(window.end) || window.start === window.end) return undefined;
  return {start: window.start, end: window.end, timeZone: text(window.timeZone)};
}

function cronSchedule(value: unknown): CronSchedule | null | undefined {
  if (value === undefined || value === null) return null;
  const cron = fields(value);
  if (!cron || !text(cron.expr).trim()) return undefined;
  return {expr: text(cron.expr).trim(), timeZone: text(cron.timeZone), nextFireAt: count(cron.nextFireAt), lastFiredAt: count(cron.lastFiredAt)};
}

/** One binding as the bus stores it, or null when a field that decides what it does is unreadable. */
export function parseBinding(value: unknown): EventBinding | null {
  const row = fields(value);
  if (!row || !/^[a-z]+_\d+$/.test(text(row.id)) || !isThreadId(row.threadId) || !text(row.source) || !text(row.matchKey)) return null;
  if (!isCadence(row.cadence) || !isAuthorization(row.authorization) || !isPermissionMode(row.permissionMode) || typeof row.enabled !== 'boolean') return null;
  const window = quietHours(row.doNotDisturb), cron = cronSchedule(row.cron);
  if (window === undefined || cron === undefined) return null;
  return {
    id: text(row.id), threadId: row.threadId, source: text(row.source), matchKey: text(row.matchKey), cadence: row.cadence,
    debounceMs: count(row.debounceMs), batchWindowMs: count(row.batchWindowMs), quietWindowMs: count(row.quietWindowMs),
    authorization: row.authorization, permissionMode: row.permissionMode, label: text(row.label).trim(), instructions: text(row.instructions),
    enabled: row.enabled, once: row.once === true, expiresAt: row.once === true && count(row.expiresAt) > 0 ? count(row.expiresAt) : null,
    createdBy: row.createdBy === 'agent' ? 'agent' : 'user', createdAt: count(row.createdAt), updatedAt: count(row.updatedAt), revision: count(row.revision),
    quietHours: window, cron, pending: count(row.pending), buffered: count(row.buffered),
  };
}

const invalid = (detail: string) => eventFailure('INVALID_RESPONSE', `Invalid event bus answer: ${detail}`);

/** `list`: every binding must be readable, or the whole answer is refused. */
export function parseBindings(raw: unknown): EventResult<EventBinding[]> {
  const rows = fields(raw)?.bindings;
  if (!Array.isArray(rows)) return invalid('bindings');
  const bindings: EventBinding[] = [], seen = new Set<string>();
  for (const row of rows) {
    const binding = parseBinding(row);
    if (!binding) return invalid('binding');
    if (seen.has(binding.id)) return invalid(`duplicate ${binding.id}`);
    seen.add(binding.id);
    bindings.push(binding);
  }
  return {ok: true, value: bindings};
}

/** `set` and `authorize` answer with the stored binding. */
export function parseSavedBinding(raw: unknown): EventResult<EventBinding> {
  const binding = parseBinding(fields(raw)?.binding);
  return binding ? {ok: true, value: binding} : invalid('binding');
}

/** `proposals`: open proposals only. One that cannot be read is refused with the whole answer: it waits on the user. */
export function parseProposals(raw: unknown): EventResult<EventProposal[]> {
  const rows = fields(raw)?.proposals;
  if (!Array.isArray(rows)) return invalid('proposals');
  const proposals: EventProposal[] = [];
  for (const item of rows) {
    const row = fields(item), binding = parseBinding(row?.binding);
    if (!row || !binding || !/^\d{1,19}$/.test(text(row.taskId)) || !isThreadId(row.threadId) || !Array.isArray(row.eventIds)) return invalid('proposal');
    if (text(row.state) !== 'proposed') continue;
    proposals.push({taskId: text(row.taskId), bindingId: text(row.bindingId) || binding.id, threadId: row.threadId,
      eventIds: row.eventIds.filter((id): id is string => typeof id === 'string' && id.length > 0), createdAt: count(row.createdAt), binding});
  }
  return {ok: true, value: proposals};
}

/** `log`: informational, so an unreadable record is dropped instead of failing the read. */
export function parseEvents(raw: unknown): EventResult<EventRecord[]> {
  const rows = fields(raw)?.events;
  if (!Array.isArray(rows)) return invalid('events');
  const events: EventRecord[] = [];
  for (const item of rows) {
    const row = fields(item);
    if (!row || !text(row.id) || !text(row.source) || !text(row.matchKey)) continue;
    const producer = fields(row.producer) ?? {};
    events.push({id: text(row.id), source: text(row.source), matchKey: text(row.matchKey), receivedAt: count(row.receivedAt),
      producer: {kind: text(producer.kind), id: text(producer.id), threadId: text(producer.threadId)},
      ...('payload' in row ? {payload: row.payload} : {})});
  }
  return {ok: true, value: events};
}

const range = (value: unknown, fallback: [number, number]): [number, number] =>
  Array.isArray(value) && value.length === 2 && value.every(item => typeof item === 'number' && Number.isFinite(item)) ? [value[0], value[1]] : fallback;

export const PROPOSAL_TTL_MS = 24 * 3_600_000;

export function parseStatus(raw: unknown): EventResult<EventStatus> {
  const value = fields(raw);
  if (!value || value.schema !== 'taku.events.status/1') return invalid('status schema');
  const limits = fields(value.limits) ?? {};
  const firstPartySources: EventSourceEntry[] = [];
  for (const item of Array.isArray(value.firstPartySources) ? value.firstPartySources : []) {
    const entry = fields(item);
    if (!entry || !text(entry.source)) continue;
    firstPartySources.push({source: text(entry.source), bindableBy: entry.bindableBy === 'user' ? 'user' : 'user_or_agent',
      producers: Array.isArray(entry.producers) ? entry.producers.filter((name): name is string => typeof name === 'string') : []});
  }
  return {ok: true, value: {
    bindings: count(value.bindings), events: count(value.events), pendingDeliveries: count(value.pendingDeliveries),
    bufferedDeliveries: count(value.bufferedDeliveries), openProposals: count(value.openProposals),
    limits: {
      bindingsPerConversation: count(limits.bindingsPerConversation) || 32, bindings: count(limits.bindings) || 256,
      proposalTtlMs: count(limits.proposalTtlMs) || PROPOSAL_TTL_MS,
      batchWindowMs: range(limits.batchWindowMs, [10_000, 21_600_000]), quietWindowMs: range(limits.quietWindowMs, [5_000, 3_600_000]),
    },
    firstPartySources,
  }};
}

export function parseConfirm(raw: unknown): EventResult<ConfirmReceipt> {
  const value = fields(raw);
  return value && text(value.taskId) && value.state === 'queued' && isPermissionMode(value.permissionMode)
    ? {ok: true, value: {taskId: text(value.taskId), state: 'queued', permissionMode: value.permissionMode}} : invalid('confirm');
}
export function parseDecline(raw: unknown): EventResult<DeclineReceipt> {
  const value = fields(raw);
  return value && text(value.taskId) && value.state === 'declined' ? {ok: true, value: {taskId: text(value.taskId), state: 'declined'}} : invalid('decline');
}
export function parseDelete(raw: unknown): EventResult<DeleteReceipt> {
  const value = fields(raw);
  return value && text(value.deleted) ? {ok: true, value: {deleted: text(value.deleted), droppedDeliveries: count(value.droppedDeliveries)}} : invalid('delete');
}

// ---- Sources ----

/** The five first-party sources of #143, in the page's order, then schedules. */
export const P0_SOURCES = ['notification', 'location_arrival', 'calendar', 'subagent', 'memory_nudge'] as const;
export type P0Source = typeof P0_SOURCES[number];
export type SourceRow = P0Source | 'cron';
export const SOURCE_ROWS: readonly SourceRow[] = [...P0_SOURCES, 'cron'];
/** What the bus calls private when its registry cannot be read: only the user may bind these. */
const USER_GRANT: readonly string[] = ['notification', 'location_arrival', 'calendar', 'memory_nudge'];

export const isSourceRow = (source: string): source is SourceRow => (SOURCE_ROWS as readonly string[]).includes(source);

/** Whether only the user can bind [source], by the bus's own registry when it was read. */
export function isPrivateSource(source: string, status?: EventStatus | null): boolean {
  const entry = status?.firstPartySources.find(item => item.source === source);
  return entry ? entry.bindableBy === 'user' : USER_GRANT.includes(source);
}

/** A digest's two timers when the page switches a binding to it: five minutes, or one of silence. */
export const DIGEST_WINDOWS = {batchWindowMs: 300_000, quietWindowMs: 60_000} as const;

/**
 * The binding the page creates when a source is switched on: every key of that source, for one
 * conversation. Private sources ask before each wake; the others report by themselves. All of
 * them start read only, and none stores a label: the page names it in the device's language.
 */
export function defaultBindingSpec(source: P0Source, threadId: string, status?: EventStatus | null): EventBindingSpec {
  return {
    threadId, source, matchKey: '*',
    ...(source === 'notification' ? {cadence: 'batch' as const, ...DIGEST_WINDOWS} : {cadence: 'immediate' as const}),
    authorization: isPrivateSource(source, status) ? 'proposal' : 'preauthorized', permissionMode: 'readOnly',
  };
}

/**
 * The body that moves [binding] to [cadence]. The bus clears a cadence's timers when a binding
 * leaves it, so going (back) to a digest sends them again: the ones this binding last had when
 * [remembered], otherwise the page's defaults.
 */
export function cadenceSpec(binding: EventBinding, cadence: EventCadence, remembered?: {batchWindowMs: number; quietWindowMs: number}): EventBindingSpec {
  const base: EventBindingSpec = {id: binding.id, expectedRevision: binding.revision, cadence};
  if (cadence !== 'batch') return base;
  const windows = remembered && (remembered.batchWindowMs > 0 || remembered.quietWindowMs > 0) ? remembered : DIGEST_WINDOWS;
  return {...base, ...(windows.batchWindowMs > 0 ? {batchWindowMs: windows.batchWindowMs} : {}), ...(windows.quietWindowMs > 0 ? {quietWindowMs: windows.quietWindowMs} : {})};
}

export type SourceState = 'off' | 'on' | 'paused';

export interface SourceSummary {
  source: string;
  /** Standing subscriptions on this source, oldest first. */
  bindings: EventBinding[];
  /** Agents' one-shot waits on this source. */
  waits: EventBinding[];
  state: SourceState;
  enabled: number;
  /** Every subscription that is on asks before it wakes / only collects for the next turn. */
  asksFirst: boolean;
  silent: boolean;
  pending: number;
  buffered: number;
  lastEvent: EventRecord | null;
  /** Events of this source in the 24 hours before [now]. */
  recent: number;
  /** A schedule's next run across its subscriptions that are on; 0 when none. */
  nextFireAt: number;
}

const DAY_MS = 24 * 3_600_000;

/** What one source is doing now, from the bindings and the log the bus answered with. */
export function summarizeSource(source: string, bindings: readonly EventBinding[], events: readonly EventRecord[], now: number): SourceSummary {
  const own = bindings.filter(binding => binding.source === source).sort((a, b) => a.createdAt - b.createdAt);
  const standing = own.filter(binding => !binding.once), on = standing.filter(binding => binding.enabled);
  let lastEvent: EventRecord | null = null, recent = 0;
  for (const event of events) {
    if (event.source !== source) continue;
    if (!lastEvent || event.receivedAt > lastEvent.receivedAt) lastEvent = event;
    if (now - event.receivedAt < DAY_MS) recent++;
  }
  return {
    source, bindings: standing, waits: own.filter(binding => binding.once),
    state: on.length ? 'on' : standing.length ? 'paused' : 'off', enabled: on.length,
    asksFirst: on.length > 0 && on.every(binding => binding.authorization === 'proposal'),
    silent: on.length > 0 && on.every(binding => binding.cadence === 'silent_buffer'),
    pending: standing.reduce((sum, binding) => sum + binding.pending, 0), buffered: standing.reduce((sum, binding) => sum + binding.buffered, 0),
    lastEvent, recent,
    nextFireAt: on.reduce((next, binding) => binding.cron && binding.cron.nextFireAt > 0 && (!next || binding.cron.nextFireAt < next) ? binding.cron.nextFireAt : next, 0),
  };
}

/** Sources with subscriptions that are not one of the page's rows (agents' `thread` topics, system producers), by name. */
export function otherSources(bindings: readonly EventBinding[]): string[] {
  return [...new Set(bindings.filter(binding => !isSourceRow(binding.source) && binding.source !== 'timer').map(binding => binding.source))].sort();
}

/** How many of the page's sources are on, for the settings entry. */
export function activeSources(bindings: readonly EventBinding[]): number {
  return new Set(bindings.filter(binding => binding.enabled && !binding.once).map(binding => binding.source)).size;
}

// ---- Quiet hours ----

export type QuietHoursState =
  | {kind: 'none'; total: number}
  | {kind: 'uniform'; window: QuietHours; total: number}
  /** Subscriptions disagree: [windows] of [total] have a window of their own. */
  | {kind: 'mixed'; windows: number; total: number};

/** Bindings quiet hours apply to: a one-shot wait wakes whenever its event comes. */
export const quietHoursTargets = (bindings: readonly EventBinding[]): EventBinding[] => bindings.filter(binding => !binding.once);

/**
 * Quiet hours as the bus holds them: one window per binding. The page offers a single window for
 * every subscription, which is on only while all of them really carry the same one.
 */
export function quietHoursState(bindings: readonly EventBinding[]): QuietHoursState {
  const targets = quietHoursTargets(bindings), withWindow = targets.filter(binding => binding.quietHours);
  if (!withWindow.length) return {kind: 'none', total: targets.length};
  const first = withWindow[0].quietHours as QuietHours;
  const same = withWindow.length === targets.length && withWindow.every(binding => binding.quietHours?.start === first.start
    && binding.quietHours.end === first.end && binding.quietHours.timeZone === first.timeZone);
  return same ? {kind: 'uniform', window: first, total: targets.length} : {kind: 'mixed', windows: withWindow.length, total: targets.length};
}

/**
 * The bodies that give every subscription [window], or remove theirs with null; bindings that
 * already carry it are skipped. Without a `timeZone` the bus uses the device's zone for a new
 * window and a binding's own zone counts as the same; with one, every binding ends up in that zone.
 */
export function quietHoursSpecs(bindings: readonly EventBinding[], window: {start: string; end: string; timeZone?: string} | null): EventBindingSpec[] {
  const same = (current: QuietHours | null) => !!window && current?.start === window.start && current.end === window.end
    && (!window.timeZone || current.timeZone === window.timeZone);
  return quietHoursTargets(bindings)
    .filter(binding => window ? !same(binding.quietHours) : binding.quietHours !== null)
    .map(binding => ({id: binding.id, expectedRevision: binding.revision,
      doNotDisturb: window ? {start: window.start, end: window.end, ...(window.timeZone ? {timeZone: window.timeZone} : {})} : null}));
}

const minutesOf = (clock: string): number => Number(clock.slice(0, 2)) * 60 + Number(clock.slice(3, 5));
const clockOf = (minutes: number): string => `${String(Math.floor(minutes / 60)).padStart(2, '0')}:${String(minutes % 60).padStart(2, '0')}`;

/** [clock] moved by [delta] minutes around the day. */
export function shiftClock(clock: string, delta: number): string {
  return clockOf((((minutesOf(clock) + delta) % 1440) + 1440) % 1440);
}

/** Whether [clock] (the wall clock in the window's zone) falls inside it, as the bus decides it; overnight windows wrap. */
export function insideQuietHours(window: Pick<QuietHours, 'start' | 'end'>, clock: string): boolean {
  const at = minutesOf(clock), start = minutesOf(window.start), end = minutesOf(window.end);
  return start > end ? at >= start || at < end : at >= start && at < end;
}

/** The wall clock `HH:mm` at [now] in [timeZone]; the device's own zone when it is empty or unknown. */
export function wallClock(now: number, timeZone: string): string {
  const format = (zone?: string) => new Intl.DateTimeFormat('en-GB', {hour: '2-digit', minute: '2-digit', hour12: false, ...(zone ? {timeZone: zone} : {})}).format(new Date(now));
  let value: string;
  try { value = format(timeZone || undefined); } catch { value = format(); }
  // Some engines write midnight as 24:00.
  return CLOCK.test(value) ? value : value.startsWith('24:') ? `00:${value.slice(3, 5)}` : '00:00';
}

// ---- Schedules ----

export type SchedulePattern =
  | {kind: 'daily'; hour: number; minute: number}
  | {kind: 'weekdays'; hour: number; minute: number}
  /** [days] are cron weekdays, 0 (Sunday) to 6, ascending. */
  | {kind: 'weekly'; hour: number; minute: number; days: number[]}
  | {kind: 'custom'};

/** A five-field expression the page can word ("Weekdays · 08:00"); anything else stays as written. */
export function schedulePattern(expr: string): SchedulePattern {
  const parts = expr.trim().split(/\s+/);
  if (parts.length !== 5 || !/^\d{1,2}$/.test(parts[0]) || !/^\d{1,2}$/.test(parts[1]) || parts[2] !== '*' || parts[3] !== '*') return {kind: 'custom'};
  const minute = Number(parts[0]), hour = Number(parts[1]);
  if (minute > 59 || hour > 23) return {kind: 'custom'};
  if (parts[4] === '*') return {kind: 'daily', hour, minute};
  if (parts[4] === '1-5') return {kind: 'weekdays', hour, minute};
  if (!/^[0-7](,[0-7])*$/.test(parts[4])) return {kind: 'custom'};
  const days = [...new Set(parts[4].split(',').map(day => Number(day) % 7))].sort((a, b) => a - b);
  if (days.length === 7) return {kind: 'daily', hour, minute};
  return days.join(',') === '1,2,3,4,5' ? {kind: 'weekdays', hour, minute} : {kind: 'weekly', hour, minute, days};
}

/** The expression of a pattern the page offers. */
export function scheduleExpr(pattern: Exclude<SchedulePattern, {kind: 'custom'}>): string {
  const days = pattern.kind === 'daily' ? '*' : pattern.kind === 'weekdays' ? '1-5' : pattern.days.join(',');
  return `${pattern.minute} ${pattern.hour} * * ${days}`;
}

// ---- What an event says (outside content: shown as text, never interpreted) ----

/** One line: line breaks and runs of space become one space, cut to [max] with an ellipsis. */
export function clip(value: unknown, max: number): string {
  const line = text(value).replace(/\s+/g, ' ').trim();
  if (line.length <= max) return line;
  let cut = max - 1;
  // Never end on half of a surrogate pair.
  const code = line.charCodeAt(cut - 1);
  if (code >= 0xd800 && code <= 0xdbff) cut--;
  return `${line.slice(0, cut).trimEnd()}…`;
}

export type EventDigest =
  | {kind: 'notification'; app: string; title: string; text: string; conversation: string}
  | {kind: 'calendar'; title: string; begin: number; end: number; location: string; attendees: number}
  | {kind: 'arrival'; place: string; arrivedAt: number}
  | {kind: 'task'; status: string; summary: string}
  | {kind: 'memory'; title: string; summary: string}
  | {kind: 'hint'; app: string; records: number}
  | {kind: 'schedule'; scheduledFor: string}
  | {kind: 'wait'; source: string}
  | {kind: 'thread'; topic: string; facts: string[]}
  /** No readable content: the payload was not asked for, has left the log, or has no field the page knows. */
  | {kind: 'plain'; matchKey: string};

/**
 * The fields of one event the page words, by the payload schema of its source
 * (ProactiveEventSources). Everything is clipped again here and stays plain text.
 */
export function eventDigest(event: EventRecord): EventDigest {
  const payload = fields(event.payload);
  if (!payload) return {kind: 'plain', matchKey: event.matchKey};
  switch (event.source) {
    case 'notification':
      return {kind: 'notification', app: clip(payload.appName, 40) || clip(payload.packageName, 60) || event.matchKey,
        title: clip(payload.title, 120), text: clip(payload.text, 240), conversation: clip(payload.conversation, 80)};
    case 'calendar':
      return {kind: 'calendar', title: clip(payload.title, 120), begin: count(payload.begin), end: count(payload.end),
        location: clip(payload.location, 80), attendees: count(payload.attendeeCount)};
    case 'location_arrival':
      return {kind: 'arrival', place: clip(payload.placeId, 60) || event.matchKey, arrivedAt: count(payload.arrivedAt) || event.receivedAt};
    case 'subagent':
      return {kind: 'task', status: clip(payload.status, 24) || event.matchKey, summary: clip(payload.summary, 240)};
    case 'memory_nudge':
      return payload.origin === 'proactivity'
        ? {kind: 'hint', app: clip(payload.sourcePackage, 60), records: count(payload.recordCount)}
        : {kind: 'memory', title: clip(payload.title, 120), summary: clip(payload.summary, 240)};
    case 'cron':
      return {kind: 'schedule', scheduledFor: clip(payload.scheduledFor, 40)};
    case 'timer':
      return {kind: 'wait', source: clip(fields(payload.waitedFor)?.source, 40)};
    default: {
      const facts = Object.entries(payload).filter(([key, value]) => !key.startsWith('_') && ['string', 'number', 'boolean'].includes(typeof value))
        .slice(0, 3).map(([key, value]) => `${clip(key, 24)}: ${clip(String(value), 80)}`);
      return event.source === 'thread' || facts.length ? {kind: 'thread', topic: event.matchKey, facts} : {kind: 'plain', matchKey: event.matchKey};
    }
  }
}

// ---- Proposals in the chat ----

/**
 * Where a proposal is: waiting for the user, on its way to the bus, or (once confirmed) the queued
 * job the task service runs like any other. `failed` keeps the task's own message.
 */
export type ProposalPhase = 'open' | 'confirming' | 'declining' | 'queued' | 'running' | 'failed';

export interface ProposalView {
  taskId: string;
  threadId: string;
  binding: EventBinding;
  createdAt: number;
  /** When the bus closes it unanswered. */
  expiresAt: number;
  /** The proposal's events the log still holds, oldest first. */
  events: EventRecord[];
  /** Events of the proposal whose content the log no longer returned. */
  missing: number;
  phase: ProposalPhase;
  /** "Later": the card stays folded until then. Kept on this device only; 0 when not set. */
  snoozedUntil: number;
  /** The action the gateway last refused for this proposal. */
  refused: '' | 'confirm' | 'decline';
  /** The task's message once its run failed. */
  message: string;
}

export const SNOOZE_MS = 3_600_000;
/** A proposal is never folded past this long before the bus closes it. */
export const SNOOZE_MARGIN_MS = 10 * 60_000;

/** Until when "Later" folds a proposal: an hour, or less when it expires sooner; 0 when there is no time left to come back to it. */
export function snoozeUntil(now: number, expiresAt: number): number {
  const until = Math.min(now + SNOOZE_MS, expiresAt - SNOOZE_MARGIN_MS);
  return until - now >= 5 * 60_000 ? until : 0;
}

export const isSnoozed = (view: Pick<ProposalView, 'snoozedUntil' | 'phase'>, now: number): boolean => view.phase === 'open' && view.snoozedUntil > now;

/** The events of a proposal out of a log read, oldest first, and how many the log no longer has. */
export function proposalEvents(proposal: Pick<EventProposal, 'eventIds'>, known: ReadonlyMap<string, EventRecord>): {events: EventRecord[]; missing: number} {
  const events: EventRecord[] = [];
  for (const id of proposal.eventIds) {
    const event = known.get(id);
    if (event) events.push(event);
  }
  return {events, missing: proposal.eventIds.length - events.length};
}

/**
 * The proposals one page of the chat shows. TAKU's own page gathers every conversation's, as it
 * does for Tasks that need the user; a Task's page shows its own. Oldest first, so a new one
 * arrives next to the composer.
 */
export function proposalsFor(views: readonly ProposalView[], page: {threadId: string; main: boolean}): ProposalView[] {
  return views.filter(view => page.main || view.threadId === page.threadId).sort((a, b) => a.createdAt - b.createdAt || a.taskId.localeCompare(b.taskId));
}

// ---- The wake turn in the conversation ----

export interface WakeFrame {
  bindingId: string;
  label: string;
  source: string;
  matchKey: string;
  cadence: EventCadence;
  events: number;
  /** A one-shot wait that got its event, or ran out. */
  wait: 'none' | 'received' | 'timedOut';
  /** `bot`: a Bot's event trigger woke its own conversation (model/botTriggerWake), not the event bus. */
  origin?: 'bot';
  /** The source of the first event when it differs from the binding's own (a `notification` trigger fired by WeChat). */
  eventSource?: string;
  /** The first event's Android package, when it came from a phone notification. */
  appPackage?: string;
}

const WAKE = new RegExp('^\\[Taku event wake: not a message from the user\\]\\n'
  + '(?:Your one-shot wait (timed out without a matching event|received its event)\\. The wait is closed; call events with action wait again to keep waiting\\.\\n)?'
  + 'Binding ([a-z]+_\\d+)(?: \\("(.*)"\\))? source=([a-z][a-z0-9_.-]{1,63}) matchKey=(\\S{1,120}) cadence=(immediate|batch|silent_buffer) '
  + 'received (\\d{1,3}) event\\(s\\): [a-z0-9_, ]*\\.\\n'
  + 'The events are in the context field proactiveEvents\\.wake\\. [^\\n]*$');

/**
 * The task service's fixed text for a turn an event started (ProactiveEventContext.wakePrompt). It
 * names the binding and event IDs only, so the chat shows it as a marker of what woke the
 * conversation instead of as something the user wrote. Any other text is not a wake.
 */
export function parseWakeFrame(value: string): WakeFrame | null {
  const match = WAKE.exec(value);
  if (!match) return null;
  return {bindingId: match[2], label: match[3] ?? '', source: match[4], matchKey: match[5], cadence: match[6] as EventCadence,
    events: Number(match[7]), wait: !match[1] ? 'none' : match[1].startsWith('timed out') ? 'timedOut' : 'received'};
}

// ---- Presentation helpers ----

export type RelativeTime = {kind: 'now'} | {kind: 'minutes'; value: number} | {kind: 'hours'; value: number} | {kind: 'date'; month: number; day: number};
/** How long ago [at] was: minutes within the hour, hours within the day, then the date. */
export function elapsedTime(at: number, now: number): RelativeTime {
  const elapsed = Math.max(0, now - at);
  if (elapsed < 60_000) return {kind: 'now'};
  if (elapsed < 3_600_000) return {kind: 'minutes', value: Math.floor(elapsed / 60_000)};
  if (elapsed < DAY_MS) return {kind: 'hours', value: Math.floor(elapsed / 3_600_000)};
  const date = new Date(at);
  return {kind: 'date', month: date.getMonth() + 1, day: date.getDate()};
}

/** 24-hour local `HH:mm` on this device, per the Taku copy rules. */
export function localClock(at: number): string {
  const date = new Date(at);
  return clockOf(date.getHours() * 60 + date.getMinutes());
}

/** Whether [at] is on [now]'s calendar day, the day after it, or neither, on this device. */
export function dayOffset(at: number, now: number): 'today' | 'tomorrow' | 'other' {
  const start = (value: number) => { const date = new Date(value); return new Date(date.getFullYear(), date.getMonth(), date.getDate()).getTime(); };
  const days = Math.round((start(at) - start(now)) / DAY_MS);
  return days === 0 ? 'today' : days === 1 ? 'tomorrow' : 'other';
}

/**
 * Applies an answer only if no newer request has already been applied. Reads issued before a
 * change can resolve after it; request order, not arrival order, decides which one wins.
 */
export function createSnapshotGate() {
  let issued = 0, applied = 0;
  return {
    issue: (): number => ++issued,
    accept(ticket: number): boolean {
      if (ticket < applied) return false;
      applied = ticket;
      return true;
    },
  };
}
