/**
 * Hybrid Markdown block splitter for AgentMarkdown.
 *
 * Parses a Markdown chunk with mdast (CommonMark + GFM tables) and classifies each top-level block:
 * - Blocks that contain at least one recognized inline entity (`file`, `folder`, `url`, `github`,
 *   `git-pr`, `git-branch`, `git-commit`) and are renderable as rich RN text (`paragraph`, `heading`,
 *   `list`, `blockquote`) become `{kind: 'rich', node}`.
 * - All other blocks (fenced `code`, `table`, `thematicBreak`, or prose with no inline entities)
 *   stay as `{kind: 'native', text}` so `EnrichedMarkdownText` handles syntax highlighting, tables,
 *   and plain prose with zero overhead.
 */
import {fromMarkdown} from 'mdast-util-from-markdown';
import {gfmTableFromMarkdown} from 'mdast-util-gfm-table';
import {gfmTable} from 'micromark-extension-gfm-table';
import {
  classifyInlineCode,
  classifyLink,
  hasGitContext,
  hasPotentialInlineEntity,
  tokenizeInlineText,
} from './inlineEntity.ts';

export interface MdastPoint {
  offset?: number;
}

export interface MdastNode {
  type: string;
  value?: string;
  url?: string;
  depth?: number;
  ordered?: boolean;
  start?: number | null;
  checked?: boolean | null;
  spread?: boolean;
  children?: MdastNode[];
  position?: {start: MdastPoint; end: MdastPoint};
}

export type MarkdownRenderBlock =
  | {kind: 'native'; text: string}
  | {kind: 'rich'; node: MdastNode; gitContext: boolean};

const parse = (text: string): MdastNode =>
  fromMarkdown(text, {
    extensions: [gfmTable()],
    mdastExtensions: [gfmTableFromMarkdown()],
  }) as MdastNode;

const RICH_ROOT_TYPES = new Set(['paragraph', 'heading', 'list', 'blockquote']);

function plainTextOf(node: MdastNode): string {
  if (node.type === 'text' || node.type === 'inlineCode') return node.value ?? '';
  return node.children?.map(plainTextOf).join(' ') ?? '';
}

function linkLabelOf(node: MdastNode): string {
  if (node.type === 'text' || node.type === 'inlineCode') return node.value ?? '';
  return node.children?.map(linkLabelOf).join('') ?? '';
}

/** True when a block subtree contains an unsupported nested block (table or fenced code). */
function hasUnsupportedNestedBlock(node: MdastNode): boolean {
  if (node.type === 'code' || node.type === 'table' || node.type === 'html' || node.type === 'image') return true;
  return !!node.children?.some(hasUnsupportedNestedBlock);
}

function nodeHasInlineEntity(node: MdastNode, gitContext: boolean): boolean {
  switch (node.type) {
    case 'code':
    case 'table':
    case 'html':
    case 'image':
    case 'imageReference':
    case 'definition':
      return false;
    case 'inlineCode':
      return classifyInlineCode(node.value ?? '') !== null;
    case 'link':
      return classifyLink(linkLabelOf(node), node.url) !== null;
    case 'text':
      return tokenizeInlineText(node.value ?? '', gitContext).some(part => part.kind === 'entity');
    default:
      return !!node.children?.some(child => nodeHasInlineEntity(child, gitContext));
  }
}

/**
 * Splits a Markdown chunk into native (`EnrichedMarkdownText`) runs and rich RN blocks.
 * When no block contains a recognized inline entity, returns a single native block with the
 * exact input string so the fast path has zero rendering differences.
 */
export function splitMarkdownRenderBlocks(markdown: string): MarkdownRenderBlock[] {
  if (!markdown || !hasPotentialInlineEntity(markdown)) {
    return markdown ? [{kind: 'native', text: markdown}] : [];
  }
  const tree = parse(markdown);
  const children = tree.children ?? [];
  if (!children.length) return [{kind: 'native', text: markdown}];

  const blocks: MarkdownRenderBlock[] = [];
  let hasRich = false;
  let nativeStart: number | null = null;
  let nativeEnd = 0;

  const flushNative = () => {
    if (nativeStart === null) return;
    const slice = markdown.slice(nativeStart, nativeEnd).replace(/^\n+|\n+$/g, '');
    if (slice) blocks.push({kind: 'native', text: slice});
    nativeStart = null;
  };

  for (const child of children) {
    const start = child.position?.start.offset;
    const end = child.position?.end.offset;
    const canBeRich = RICH_ROOT_TYPES.has(child.type) && !hasUnsupportedNestedBlock(child);
    const gitContext = canBeRich ? hasGitContext(plainTextOf(child)) : false;
    if (canBeRich && nodeHasInlineEntity(child, gitContext)) {
      flushNative();
      blocks.push({kind: 'rich', node: child, gitContext});
      hasRich = true;
    } else if (start !== undefined && end !== undefined) {
      if (nativeStart === null) nativeStart = start;
      nativeEnd = end;
    }
  }
  flushNative();

  if (!hasRich) return [{kind: 'native', text: markdown}];
  return blocks;
}
