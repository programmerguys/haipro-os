import React, {Component, useCallback, useEffect, useRef, useState} from 'react';
import {BackHandler, ToastAndroid, View} from 'react-native';
import {requireOptionalNativeModule} from 'expo';
import {bindOnboard, type Answers, type Mount, type OnboardNative} from './contract';
import Onboard from './Onboard';

const home = requireOptionalNativeModule<OnboardNative>('TakuHome');

// A reset or another setup must never expose a previous owner's generated code or local tools.
export function ownsDesktop(revision: number): boolean {
  try {
    const snapshot = JSON.parse(home?.onboardRead() ?? 'null');
    return snapshot?.ok === true && snapshot.active === false && snapshot.revision === revision &&
      snapshot.state?.desktopRequested === true;
  } catch { return false; }
}

function signal(id: string, status: 'ready' | 'fallback') {
  try { return home?.onboardSignal(id, status) ?? false; } catch { return false; }
}

class OnboardBoundary extends Component<{id: string; children: React.ReactNode}> {
  state = {failed: false};
  static getDerivedStateFromError() { return {failed: true}; }
  componentDidCatch() { signal(this.props.id, 'fallback'); }
  render() { return this.state.failed ? null : this.props.children; }
}

function Session({surfaceId, topInset = 0, bottomInset = 0}: Mount) {
  const [answers, setAnswers] = useState<Answers | null>(null);
  const [session] = useState(() => {
    if (!home) throw new Error('Missing TakuHome');
    return bindOnboard(home, setAnswers, code => {
      if (code === 'WRONG_STEP') { signal(surfaceId, 'fallback'); return; }
      ToastAndroid.show(code === 'REVISION_CONFLICT' ? '设置已更新，请重新选择' : '未能保存，请重试', ToastAndroid.SHORT);
    });
  });
  const announced = useRef(false);
  const frame = useRef<number | null>(null);
  const ready = useCallback(() => {
    if (announced.current || frame.current !== null) return;
    frame.current = requestAnimationFrame(() => {
      frame.current = null;
      announced.current = signal(surfaceId, 'ready');
    });
  }, [surfaceId]);
  useEffect(() => {
    // Keep system Back within setup. A program can register a more specific handler.
    const back = BackHandler.addEventListener('hardwareBackPress', () => true);
    return () => {
      back.remove();
      if (frame.current !== null) cancelAnimationFrame(frame.current);
    };
  }, [surfaceId]);
  return (
    <View style={{flex: 1}} onLayout={ready} collapsable={false}>
      <Onboard state={answers ?? session.initial} revision={session.revision} save={session.save} enter={session.enter}
        topInset={topInset} bottomInset={bottomInset} />
    </View>
  );
}

export default function OnboardSurface(props: Mount) {
  return <OnboardBoundary key={props.surfaceId} id={props.surfaceId}><Session {...props} /></OnboardBoundary>;
}
