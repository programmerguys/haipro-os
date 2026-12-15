import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';

// The owner's camera view and the model's frames are separate streams: a hardware TextureView preview at up to
// 60 fps, and ≤ 1 fps analysis frames for Gemini Live. Kotlin behaviour is unit-tested in VisionFramesTest; this
// guards the wiring so the preview never falls back to polling sampled bitmaps again.
const vision = name => readFileSync(new URL(`../../modules/taku-home/android/src/main/java/org/agentos/agent/home/vision/${name}`, import.meta.url), 'utf8');
const camera = vision('CameraFrameSource.kt');
const preview = vision('LiveVisionPreviewView.kt');
const owner = vision('LiveVision.kt');
const frames = vision('VisionFrames.kt');

test('the call sheet preview is the camera hardware stream in a TextureView, not sampled bitmaps', () => {
  assert.match(preview, /TextureView\(context\)/);
  assert.doesNotMatch(preview, /ImageView|setImageBitmap/);
  assert.match(preview, /LiveVision\.attachPreview\(surface\)/);
  assert.match(preview, /LiveVision\.detachPreview\(surface\) \{ surface\.release\(\) \}/);
  assert.doesNotMatch(owner, /MutableStateFlow<Bitmap\?>/);
  assert.doesNotMatch(frames, /PREVIEW_INTERVAL_MS/);
});

test('one capture session feeds the preview at 60 fps (30 fallback) and the model at most once a second', () => {
  assert.match(frames, /const val PREVIEW_FPS = 60/);
  assert.match(frames, /const val PREVIEW_FPS_FLOOR = 30/);
  assert.match(camera, /set\(CaptureRequest\.CONTROL_AE_TARGET_FPS_RANGE, it\)/);
  assert.match(camera, /OutputConfiguration\(imageReader\.surface\), surface\?\.let\(::OutputConfiguration\)/);
  // Only a due analysis frame is converted; every other image is closed untouched.
  assert.match(camera, /if \(stopped \|\| !send\.allow\(SystemClock\.elapsedRealtime\(\)\)\) return@setOnImageAvailableListener/);
  assert.match(frames, /const val SEND_INTERVAL_MS = 1_000L/);
});
