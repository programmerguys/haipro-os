/**
 * The live calculator's engine: a hand-written tokenizer + recursive-descent parser over a closed
 * grammar. Pure and side-effect free — no `eval`, no `new Function`, no property lookups driven by
 * user text — so a hot bundle can restyle the page without ever widening what an expression can do.
 *
 *   expr    := term (('+' | '-') term)*
 *   term    := unary (('*' | '/' | '%') unary)*        ('×' and '÷' accepted)
 *   unary   := ('+' | '-') unary | power
 *   power   := postfix ('^' unary)?                    (right-associative: 2^3^2 = 2^9)
 *   postfix := primary '%'?                            (trailing % = /100 when not followed by an operand)
 *   primary := number | constant | func '(' expr ')' | '(' expr ')'
 *
 * Limits bound the work an input can cause: length, token count, nesting depth, and finite results.
 */

export type CalcResult = {ok: true; value: number; display: string} | {ok: false; error: CalcError};
export type CalcError = 'EMPTY' | 'TOO_LONG' | 'TOO_DEEP' | 'SYNTAX' | 'DIV_ZERO' | 'DOMAIN' | 'OVERFLOW';

export const CALC_MAX_LENGTH = 256;
export const CALC_MAX_TOKENS = 128;
export const CALC_MAX_DEPTH = 32;

type Token =
  | {kind: 'num'; value: number}
  | {kind: 'op'; value: '+' | '-' | '*' | '/' | '%' | '^'}
  | {kind: 'lp'} | {kind: 'rp'}
  | {kind: 'id'; value: string};

/** A closed table: identifiers outside it are a syntax error, never a lookup. */
const CONSTANTS: ReadonlyMap<string, number> = new Map([['pi', Math.PI], ['π', Math.PI], ['e', Math.E]]);
const FUNCTIONS: ReadonlyMap<string, (x: number) => number> = new Map<string, (x: number) => number>([
  ['sqrt', x => { if (x < 0) throw new CalcFailure('DOMAIN'); return Math.sqrt(x); }],
  ['√', x => { if (x < 0) throw new CalcFailure('DOMAIN'); return Math.sqrt(x); }],
  ['abs', Math.abs],
  ['ln', x => { if (x <= 0) throw new CalcFailure('DOMAIN'); return Math.log(x); }],
  ['log', x => { if (x <= 0) throw new CalcFailure('DOMAIN'); return Math.log10(x); }],
]);

class CalcFailure extends Error {
  readonly code: CalcError;
  constructor(code: CalcError) { super(code); this.code = code; }
}

const OPS: Record<string, '+' | '-' | '*' | '/' | '%' | '^'> = {'+': '+', '-': '-', '−': '-', '*': '*', '×': '*', '/': '/', '÷': '/', '%': '%', '^': '^'};

export function tokenize(input: string): Token[] {
  const tokens: Token[] = [];
  let i = 0;
  while (i < input.length) {
    const c = input[i];
    if (c === ' ' || c === '\t') { i++; continue; }
    if (/[0-9.]/.test(c)) {
      let j = i;
      while (j < input.length && /[0-9.,_]/.test(input[j])) j++;
      // Exponent part: 1e5, 2.5E-3 (only when digits follow).
      const exp = /^[eE][+-]?[0-9]+/.exec(input.slice(j));
      if (exp) j += exp[0].length;
      const raw = input.slice(i, j).replace(/[,_]/g, '');
      if ((raw.match(/\./g) ?? []).length > 1 || raw === '.' || !/^(\d+\.?\d*|\.\d+)([eE][+-]?\d+)?$/.test(raw)) throw new CalcFailure('SYNTAX');
      tokens.push({kind: 'num', value: Number(raw)});
      i = j;
    } else if (c in OPS) {
      tokens.push({kind: 'op', value: OPS[c]});
      i++;
    } else if (c === '(') { tokens.push({kind: 'lp'}); i++; }
    else if (c === ')') { tokens.push({kind: 'rp'}); i++; }
    else if (c === 'π' || c === '√') { tokens.push({kind: 'id', value: c}); i++; }
    else if (/[a-zA-Z]/.test(c)) {
      let j = i;
      while (j < input.length && /[a-zA-Z]/.test(input[j])) j++;
      const name = input.slice(i, j).toLowerCase();
      if (!CONSTANTS.has(name) && !FUNCTIONS.has(name)) throw new CalcFailure('SYNTAX');
      tokens.push({kind: 'id', value: name});
      i = j;
    } else throw new CalcFailure('SYNTAX');
    if (tokens.length > CALC_MAX_TOKENS) throw new CalcFailure('TOO_LONG');
  }
  return tokens;
}

class Parser {
  private pos = 0;
  private depth = 0;
  private readonly tokens: Token[];
  constructor(tokens: Token[]) { this.tokens = tokens; }

  parse(): number {
    const value = this.expr();
    if (this.pos !== this.tokens.length) throw new CalcFailure('SYNTAX');
    return value;
  }

  private peek(): Token | undefined { return this.tokens[this.pos]; }
  private isOp(op: string): boolean { const t = this.peek(); return t?.kind === 'op' && t.value === op; }

  private enter() { if (++this.depth > CALC_MAX_DEPTH) throw new CalcFailure('TOO_DEEP'); }
  private leave() { this.depth--; }

  private expr(): number {
    let left = this.term();
    while (this.isOp('+') || this.isOp('-')) {
      const op = (this.tokens[this.pos++] as {value: string}).value;
      const right = this.term();
      left = op === '+' ? left + right : left - right;
    }
    return left;
  }

  private term(): number {
    let left = this.unary();
    for (;;) {
      if (this.isOp('*')) { this.pos++; left *= this.unary(); }
      else if (this.isOp('/')) {
        this.pos++;
        const right = this.unary();
        if (right === 0) throw new CalcFailure('DIV_ZERO');
        left /= right;
      } else if (this.isOp('%') && this.startsOperand(this.pos + 1)) {
        this.pos++;
        const right = this.unary();
        if (right === 0) throw new CalcFailure('DIV_ZERO');
        left %= right;
      } else if (this.startsOperand(this.pos) && this.tokens[this.pos].kind !== 'num') {
        // Implicit multiplication: 2π, 3(4+1), 2sqrt(9) — never "2 3".
        left *= this.unary();
      } else return left;
    }
  }

  private unary(): number {
    this.enter();
    try {
      if (this.isOp('-')) { this.pos++; return -this.unary(); }
      if (this.isOp('+')) { this.pos++; return this.unary(); }
      return this.power();
    } finally { this.leave(); }
  }

  private power(): number {
    const base = this.postfix();
    if (this.isOp('^')) {
      this.pos++;
      const exponent = this.unary();
      const value = Math.pow(base, exponent);
      if (Number.isNaN(value)) throw new CalcFailure('DOMAIN');
      return value;
    }
    return base;
  }

  private postfix(): number {
    let value = this.primary();
    // "50%" → 0.5, but "7 % 3" stays modulo (handled in term).
    while (this.isOp('%') && !this.startsOperand(this.pos + 1)) { this.pos++; value /= 100; }
    return value;
  }

  private startsOperand(at: number): boolean {
    const t = this.tokens[at];
    return !!t && (t.kind === 'num' || t.kind === 'lp' || t.kind === 'id');
  }

  private primary(): number {
    const t = this.tokens[this.pos++];
    if (!t) throw new CalcFailure('SYNTAX');
    if (t.kind === 'num') return t.value;
    if (t.kind === 'lp') {
      this.enter();
      try {
        const value = this.expr();
        if (this.tokens[this.pos++]?.kind !== 'rp') throw new CalcFailure('SYNTAX');
        return value;
      } finally { this.leave(); }
    }
    if (t.kind === 'id') {
      const constant = CONSTANTS.get(t.value);
      if (constant !== undefined) return constant;
      const fn = FUNCTIONS.get(t.value);
      if (!fn) throw new CalcFailure('SYNTAX');
      // "√9" without parentheses is accepted; named functions need them.
      if (this.peek()?.kind !== 'lp' && t.value !== '√') throw new CalcFailure('SYNTAX');
      return fn(t.value === '√' && this.peek()?.kind !== 'lp' ? this.postfix() : this.primary());
    }
    throw new CalcFailure('SYNTAX');
  }
}

/** Formats a result for the display: 12 significant digits, no float noise (0.1+0.2 → "0.3"). */
export function formatNumber(value: number): string {
  if (Object.is(value, -0)) return '0';
  const abs = Math.abs(value);
  if (abs !== 0 && (abs >= 1e15 || abs < 1e-9)) return value.toExponential(8).replace(/\.?0+e/, 'e');
  const text = Number(value.toPrecision(12)).toString();
  return text;
}

export function evaluate(input: string): CalcResult {
  const source = typeof input === 'string' ? input.trim() : '';
  if (!source) return {ok: false, error: 'EMPTY'};
  if (source.length > CALC_MAX_LENGTH) return {ok: false, error: 'TOO_LONG'};
  try {
    const value = new Parser(tokenize(source)).parse();
    if (!Number.isFinite(value)) return {ok: false, error: 'OVERFLOW'};
    return {ok: true, value, display: formatNumber(value)};
  } catch (error) {
    if (error instanceof CalcFailure) return {ok: false, error: error.code};
    // RangeError from a pathological input must never reach a render.
    return {ok: false, error: 'SYNTAX'};
  }
}

export const INPUT_MAX = 64;

/** Applies one keypad key to the expression ('C' clears, '⌫' deletes, '=' collapses to the result). */
export function pressKey(expr: string, key: string): string {
  if (key === 'C') return '';
  if (key === '⌫') return expr.slice(0, -1);
  if (key === '=') {
    const result = evaluate(expr);
    return result.ok ? result.display : expr;
  }
  return (expr + key).slice(0, INPUT_MAX);
}

// ---- Unit and currency conversion ----------------------------------------------------------

export type UnitCategory = 'length' | 'mass' | 'temperature' | 'data';

/** Factors to the category's base unit (m, kg, —, byte). Temperature is affine and handled apart. */
export const UNITS: Readonly<Record<UnitCategory, Readonly<Record<string, number>>>> = {
  length: {mm: 0.001, cm: 0.01, m: 1, km: 1000, in: 0.0254, ft: 0.3048, yd: 0.9144, mi: 1609.344},
  mass: {mg: 1e-6, g: 0.001, kg: 1, jin: 0.5, oz: 0.028349523125, lb: 0.45359237},
  temperature: {C: 1, F: 1, K: 1},
  data: {B: 1, KB: 1024, MB: 1024 ** 2, GB: 1024 ** 3, TB: 1024 ** 4},
};

const own = (table: object, key: string) => Object.prototype.hasOwnProperty.call(table, key);

export function convertUnit(value: number, category: UnitCategory, from: string, to: string): number | null {
  if (!Number.isFinite(value) || !own(UNITS, category)) return null;
  const table = UNITS[category];
  if (!own(table, from) || !own(table, to)) return null;
  if (category === 'temperature') {
    const kelvin = from === 'C' ? value + 273.15 : from === 'F' ? (value - 32) * 5 / 9 + 273.15 : value;
    if (kelvin < 0) return null;
    return to === 'C' ? kelvin - 273.15 : to === 'F' ? (kelvin - 273.15) * 9 / 5 + 32 : kelvin;
  }
  return value * table[from] / table[to];
}

/**
 * Reference rates, units of currency per 1 USD. Offline by design (the calculator never touches the
 * network); a bridge may hand in fresher rates, which go through `normalizeRates` first.
 */
export const REFERENCE_RATES: Readonly<Record<string, number>> = {USD: 1, CNY: 7.12, EUR: 0.92, JPY: 151, HKD: 7.8, GBP: 0.79};
export const REFERENCE_RATES_AS_OF = '2026-12-01';

/** Keeps only 3-letter codes with positive finite rates, and always USD = 1. */
export function normalizeRates(raw: unknown): Record<string, number> {
  const rates: Record<string, number> = {...REFERENCE_RATES};
  if (typeof raw !== 'object' || raw === null || Array.isArray(raw)) return rates;
  for (const [code, rate] of Object.entries(raw as Record<string, unknown>)) {
    if (/^[A-Z]{3}$/.test(code) && typeof rate === 'number' && Number.isFinite(rate) && rate > 0) rates[code] = rate;
  }
  rates.USD = 1;
  return rates;
}

export function convertCurrency(amount: number, from: string, to: string, rates: Readonly<Record<string, number>> = REFERENCE_RATES): number | null {
  if (!Number.isFinite(amount) || !own(rates, from) || !own(rates, to)) return null;
  return amount / rates[from] * rates[to];
}
