/**
 * Streaming Live UI blocks (./streamModel.ts), written by the broker (liveui/stream/apply) as an agent's reply
 * streams them. Keep the `// @stream-order:` line: the broker reads the order back from it.
 */
import type {StreamBlock} from './streamModel';

// @stream-order:
export const streamBlocks: readonly StreamBlock[] = [];
