/**
 * Feature scenes on the Taku AI page. Every scene runs on Gemini through agy; `systemAi read`
 * reports the Gemini catalog (`models`), each scene's chosen model (`scenes`, "" = follows the
 * default) and the default (`defaultModel`). `bindSystemAiModel {scene, model}` changes one scene;
 * model "" returns it to the default. Pure rules, shared by the screen and its tests.
 */

export type SceneModel = {id: string; name?: string; kind?: string; textInput?: boolean; imageInput?: boolean};

/** Scenes that send screenshots or images need a model that accepts images. */
const IMAGE_SCENES = new Set(['ime.vision', 'screen']);

/** The models a scene can use, in catalog order. */
export function sceneModels(scene: string, models: readonly SceneModel[]): SceneModel[] {
  return models.filter(model => (model.kind ?? 'generation') === 'generation'
    && (IMAGE_SCENES.has(scene) ? model.imageInput !== false : model.textInput !== false));
}

/** A readable model name: the catalog's name, else the id. */
export function modelLabel(id: string, models: readonly SceneModel[]): string {
  const name = models.find(model => model.id === id)?.name?.trim();
  return name || id;
}

export type SceneView =
  | {kind: 'default'; model: string}
  | {kind: 'chosen'; model: string; available: boolean};

/** What a scene row shows: its own model, or the default it follows. */
export function sceneView(scene: string, scenes: Record<string, string> | undefined, defaultModel: string, models: readonly SceneModel[]): SceneView {
  const chosen = scenes?.[scene] ?? '';
  if (!chosen) return {kind: 'default', model: defaultModel};
  return {kind: 'chosen', model: chosen, available: !models.length || sceneModels(scene, models).some(model => model.id === chosen)};
}
