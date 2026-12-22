// SPDX-License-Identifier: Apache-2.0
import React, {useCallback, useContext, useEffect, useRef} from 'react';
import {Keyboard, StyleSheet, TextInput, View, type StyleProp, type TextStyle} from 'react-native';
import {Icon} from '../components/Icon';
import {EditorInset, useInk} from './core';

type FieldProps = ({label: string; placeholder?: string} | {placeholder: string; label?: string}) & {
  value: string;
  onChangeText: (value: string) => void;
  numeric?: boolean;
  style?: StyleProp<TextStyle>;
  onSubmit?: () => void;
};

/** A controlled editor. The caller owns draft state, validation and commit. */
export function Field({value, label, onChangeText, placeholder, numeric, onSubmit, style}: FieldProps) {
  const ink = useInk();
  const setLift = useContext(EditorInset);
  const input=useRef<React.ComponentRef<typeof TextInput>>(null);
  const offset=useRef(0);
  const clear=useCallback(()=>{
    if (offset.current) setLift(0);
    offset.current=0;
  },[setLift]);
  const reveal=useCallback((top?:number)=>{
    const field=input.current;
    if (!field?.isFocused() || !top) return;
    field.measureInWindow((_x,y,_width,height)=>{
      if (!field.isFocused() || input.current!==field || !height) return;
      // Include room for a submit row. Measure the actual keyboard, not a
      // screen fraction, and do nothing if the OS already revealed the input.
      const lift=Math.max(0,Math.min(y+offset.current-12,y+offset.current+height+80-top));
      offset.current=lift;
      setLift(lift);
    });
  },[setLift]);
  useEffect(()=>{
    const show=Keyboard.addListener('keyboardDidShow',e=>reveal(e.endCoordinates.screenY));
    const hide=Keyboard.addListener('keyboardDidHide',clear);
    return ()=>{show.remove();hide.remove();clear();};
  },[clear,reveal]);
  return (
    <TextInput ref={input} onFocus={()=>reveal(Keyboard.metrics()?.screenY)} onBlur={clear}
      value={value} accessibilityLabel={label ?? placeholder} placeholder={placeholder ?? label}
      onChangeText={onChangeText} onSubmitEditing={onSubmit} returnKeyType="done"
      placeholderTextColor={ink.muted} selectionColor={ink.accent} cursorColor={ink.accent}
      keyboardType={numeric ? 'number-pad' : 'default'} selectTextOnFocus
      style={[s.input, style, {backgroundColor: ink.raised, color: ink.ink}]}
    />
  );
}

/** Decorative indicator for the caller's selectable row. Expose checked on the press target. */
export function CheckMark({checked}: {checked: boolean}) {
  const ink = useInk();
  return <View style={[s.mark, {backgroundColor: checked ? ink.accent : ink.raised, borderColor: checked ? ink.accent : ink.line}]}>
    {checked && <Icon name="check" size={16} color={ink.inverse}/>}
  </View>;
}
const s = StyleSheet.create({
  input: {minWidth: 0, minHeight: 50, paddingVertical: 10, paddingHorizontal: 16,
    borderRadius: 15, fontSize: 19, fontVariant: ['tabular-nums'], includeFontPadding: false},
  mark: {width: 24, height: 24, borderRadius: 12, borderWidth: 1, justifyContent: 'center', alignItems: 'center'},
});
