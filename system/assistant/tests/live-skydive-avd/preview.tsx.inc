// QA host only. Compiled once with the current desktop; the editor cannot import this API.
import {File as LivePreviewFile, Paths as LivePreviewPaths} from 'expo-file-system';

type LivePatch = Record<string, {color?: string; text?: string; size?: number}>;

function parsePreview(raw: string): LivePatch {
  if (raw.length > 8192) return {};
  const input: unknown = JSON.parse(raw);
  const result: LivePatch = {};
  if (!input || typeof input !== 'object' || Array.isArray(input)) return {};
  for (const [index, item] of Object.entries(input)) {
    if (!/^\d{1,4}$/.test(index) || !item || typeof item !== 'object') continue;
    const value: LivePatch[string] = {};
    if (typeof item.color === 'string' && /^#[0-9a-f]{6}$/i.test(item.color)) value.color = item.color;
    if (typeof item.text === 'string' && item.text.length <= 180 && !/[\u0000-\u001f]/.test(item.text)) value.text = item.text;
    if (typeof item.size === 'number' && item.size >= 10 && item.size <= 128) value.size = item.size;
    result[index] = value;
  }
  return result;
}

function useLivePreview() {
  const [values, setValues] = useState<LivePatch>({});
  useEffect(() => {
    const file = new LivePreviewFile(LivePreviewPaths.cache, 'PREVIEW_SCOPE.json');
    let raw = '';
    let timer: ReturnType<typeof setTimeout> | undefined;
    let started = false;
    const expires = Date.now() + 165000;
    const read = () => {
      let text = '';
      try {
        if (file.exists) text = file.textSync();
        if (text && text !== raw) {
          setValues(parsePreview(text));
          started = true;
          raw = text;
        }
      } catch { text = ''; }
      if ((started && !text) || Date.now() >= expires) {
        if (raw) setValues({});
        return;
      }
      timer = setTimeout(read, 40);
    };
    read();
    return () => clearTimeout(timer);
  }, []);
  return values;
}

