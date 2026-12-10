// SPDX-License-Identifier: Apache-2.0
/**
 * The seam the Fusion -1 page (FM-5) plugs into: MinusOneFeedRoot asks [fusionPage] for a page component and, when
 * there is one, renders the chat inside it (`chat` prop); with none it renders the chat exactly as before. FM-5
 * registers its page from `src/fusion/page/index.ts`, which MinusOneFeedRoot imports. No React import beyond types,
 * so node tests drive the registry.
 */
import type {ComponentType, ReactNode} from 'react';

export interface FusionPageProps {
  /** The conversation, as MinusOneFeedRoot builds it; the page decides where it goes (the Chat tab). */
  chat: ReactNode;
  /** The navigation bar under the surface in dp (MinusOneFeedProps). */
  navigationBarBottom?: number;
}

export type FusionPageComponent = ComponentType<FusionPageProps>;

let registered: FusionPageComponent | null = null;

/** Registers the -1 page (once; a second registration replaces the first, e.g. after a hot reload). */
export function registerFusionPage(page: FusionPageComponent): void {
  registered = page;
}

/** The registered page, or null: the -1 page then shows the chat alone, as it did before Fusion. */
export function fusionPage(): FusionPageComponent | null {
  return registered;
}

/** Tests only. */
export function resetFusionPageForTest(): void {
  registered = null;
}
