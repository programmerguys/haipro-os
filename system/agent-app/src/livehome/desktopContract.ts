/** Runtime values for a whole desktop program. No preset layout or feature schema. */
export type DesktopProps = {
  apps: readonly {packageName: string; label: string; iconUri: string | null}[];
  openApp: (packageName: string) => void;
  openAllApps: () => void;
  data: Record<string, unknown>;
  saveData: (next: Record<string, unknown>) => Promise<boolean>;
  topInset: number;
  bottomInset: number;
};

/** Deduplicate launcher aliases and expose only the fields a desktop can display or launch. */
export function desktopApps(apps: DesktopProps['apps']): DesktopProps['apps'] {
  const packages = new Set<string>();
  return apps.filter(app => {
    if (packages.has(app.packageName)) return false;
    packages.add(app.packageName);
    return true;
  }).map(({packageName, label, iconUri}) => ({packageName, label, iconUri}));
}

type Storage = {
  getItem(key: string): Promise<string | null>;
  setItem(key: string, value: string): Promise<void>;
};

function decode(raw: string) {
  const value: unknown = JSON.parse(raw);
  if (!value || typeof value !== 'object' || Array.isArray(value)) throw new Error('Invalid desktop data');
  return value as DesktopProps['data'];
}

/** One local document per setup. A failed write never replaces the last acknowledged snapshot. */
export function desktopStore(storage: Storage, scope: string) {
  if (!scope.trim()) throw new Error('Missing desktop scope');
  const key = 'liveos.personalDesktop.' + scope;
  let pending = Promise.resolve();
  return {
    async read() {
      await pending;
      return decode((await storage.getItem(key)) ?? '{}');
    },
    async write(next: DesktopProps['data']) {
      try {
        const raw = JSON.stringify(next);
        // Keep this document below Android AsyncStorage's single-row limit even in UTF-8.
        if (raw.length > 256 * 1024) return null;
        const snapshot = decode(raw);
        const write = pending.then(() => storage.setItem(key, raw));
        pending = write.catch(() => {});
        await write;
        return snapshot;
      } catch {
        return null;
      }
    },
  };
}
