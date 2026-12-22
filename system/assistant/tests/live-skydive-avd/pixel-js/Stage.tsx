// SPDX-License-Identifier: Apache-2.0
import React, {useCallback, useEffect, useRef, useState} from 'react';
import {AppRegistry, NativeModules} from 'react-native';
import Desktop from './Desktop';
import type {DesktopProps} from './desktopContract';

type Store = {read(): string; write(text: string): boolean; ready(): boolean};
const store: Store = NativeModules.StageStore;

function decode(text: string): DesktopProps['data'] {
  const value: unknown = JSON.parse(text);
  if (!value || Array.isArray(value) || typeof value !== 'object') {
    throw new Error('Invalid stage document');
  }
  return value as DesktopProps['data'];
}

function LiveStage() {
  const [data, setData] = useState(() => decode(store.read()));
  const notified = useRef(false);
  const saveData = useCallback<DesktopProps['saveData']>(async next => {
    try {
      const encoded = JSON.stringify(next);
      if (encoded.length > 256 * 1024) return false;
      const value = decode(encoded);
      if (!store.write(encoded)) return false;
      setData(value);
      return true;
    } catch {
      return false;
    }
  }, []);
  useEffect(() => {
    let frame = requestAnimationFrame(() => {
      frame = requestAnimationFrame(() => {
        if (notified.current) return;
        notified.current = true;
        store.ready();
      });
    });
    return () => cancelAnimationFrame(frame);
  }, []);
  return <Desktop data={data} saveData={saveData} topInset={48} bottomInset={40}
    apps={[]} openApp={() => {}} openAllApps={() => {}} />;
}

AppRegistry.registerComponent('LiveStage', () => LiveStage);
