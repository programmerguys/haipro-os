import React, {useEffect, useRef, useState} from 'react';
import {ActivityIndicator, Pressable, StyleSheet, Text, View} from 'react-native';
import type {OnboardProps} from './contract';
import {recordAnswer} from './guided';

/** A generated page may answer only its own revision, including after reboot or a delayed hot cut. */
export function guide(Program: React.ComponentType<OnboardProps> | null, ticket: number) {
  return function FirstRun(props: OnboardProps) {
    const {state, save, enter, revision} = props;
    const submitted = useRef(false);
    const [slow, setSlow] = useState(false);
    const ready = Program && revision === ticket;
    useEffect(() => {
      if (ready) return;
      setSlow(false);
      const timer = setTimeout(() => setSlow(true), 150000);
      return () => clearTimeout(timer);
    }, [revision, ready]);
    const answered = Array.isArray(state.answers) && state.answers.length > 0;
    const building = answered && state.desktopRequested === true;
    const finish = () => {
      if (submitted.current) return;
      if (!answered) { enter(); return; }
      submitted.current = true;
      if (!save({...state, desktopRequested: true})) submitted.current = false;
    };
    if (Program && ready && !building) {
      return <Program {...props} enter={finish} save={draft => {
        if (submitted.current) return false;
        const next = recordAnswer(state, draft);
        if (!next) return false;
        submitted.current = true;
        if (save(next)) return true;
        submitted.current = false;
        return false;
      }} />;
    }
    const failed = ticket === revision && !Program;
    return (
      <View style={[styles.page, {paddingTop: Math.max(32, props.topInset), paddingBottom: Math.max(48, props.bottomInset)}]}>
        <Text style={styles.word}>LiveOS</Text>
        <View style={styles.center}>
          {!failed && <ActivityIndicator size="small" color="#276745" />}
          <Text style={styles.title}>{failed ? '这次没能生成页面' : building ? '正在生成你的桌面' : answered ? '正在准备下一屏' : '正在准备第一个问题'}</Text>
          <Text style={styles.detail}>{failed ? '可以重试，也可以直接进入桌面。' :
            building ? '将按你的回答设计，完成后自动打开。' : answered ? '已收到你的回答。下一屏生成后会自动打开。' : '从零开始。第一屏生成后会自动打开。'}</Text>
          {(slow || failed) && <Pressable accessibilityRole="button" style={styles.action} onPress={() => save({...state})}>
            <Text style={styles.retry}>重新生成</Text>
          </Pressable>}
        </View>
        <Pressable accessibilityRole="button" onPress={enter} style={styles.action}><Text style={styles.skip}>{building ? '改用系统桌面' : '先进入桌面'}</Text></Pressable>
      </View>
    );
  };
}

const styles = StyleSheet.create({
  page: {flex: 1, backgroundColor: '#f8f8f5', alignItems: 'center', paddingHorizontal: 28},
  word: {fontSize: 20, fontWeight: '600', color: '#17221b'},
  center: {flex: 1, justifyContent: 'center', alignItems: 'center', gap: 16},
  title: {color: '#17221b', fontWeight: '600', fontSize: 24, lineHeight: 34},
  detail: {fontSize: 15, lineHeight: 24, color: '#56635b', textAlign: 'center'},
  action: {minHeight: 50, paddingHorizontal: 24, justifyContent: 'center'},
  retry: {fontSize: 17, fontWeight: '600', color: '#175237'},
  skip: {fontSize: 15, color: '#42564a'},
});
