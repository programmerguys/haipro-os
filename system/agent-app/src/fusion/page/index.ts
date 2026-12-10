// SPDX-License-Identifier: Apache-2.0
/**
 * The Fusion -1 page's entry (FM-5): registers the page MinusOneFeedRoot renders around the chat
 * (src/fusion/fusionPage.ts). Keep this directory free of expo-router: the -1 page's import graph must not reach it
 * (src/minusone/MinusOneFeedRoot.test.mjs).
 */
import {registerFusionPage} from '../fusionPage';
import {FusionPage} from './FusionPage';

registerFusionPage(FusionPage);
