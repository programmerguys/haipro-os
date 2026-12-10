// SPDX-License-Identifier: Apache-2.0
/**
 * The Fusion -1 page's entry (FM-5 owns this directory): it calls `registerFusionPage` from ../fusionPage. Empty in
 * FM-0, so the -1 page keeps showing the chat alone. Keep it free of expo-router: the -1 page's import graph must not
 * reach it (MinusOneFeedRoot.test).
 */
export {};
