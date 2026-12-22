import React from 'react';
import {View} from 'react-native';
import {createReadouts} from './readouts';

const ink = '#1B1B1B', muted = '#606064', paper = '#F2F2F3', white = '#FFFFFF';
const row = {flexDirection: 'row', alignItems: 'center', gap: 12};
const center = {alignItems: 'center', justifyContent: 'center'};
const body = {color: ink, fontSize: 16, lineHeight: 24, includeFontPadding: false};
const small = {...body, color: muted, fontSize: 14, lineHeight: 20};
const count = {...body, fontWeight: '500', fontVariant: ['tabular-nums']};
const stroke = {position: 'absolute', height: 2, borderRadius: 1, backgroundColor: ink};

function ChoiceMark({checked, disabled}) {
  return <View style={{...center, width: 22, height: 22, borderRadius: 11,
    backgroundColor: checked ? white : 'transparent', borderWidth: checked ? 0 : 1.5,
    borderColor: disabled ? '#CDCDCF' : '#848488'}}>
    {checked ? <>
      <View style={[stroke, {width: 7, top: 11, left: 4, transform: [{rotate: '45deg'}]}]}/>
      <View style={[stroke, {width: 11, top: 9.5, left: 7.5, transform: [{rotate: '-45deg'}]}]}/>
    </> : disabled ? <View style={[stroke, {width: 9, backgroundColor: '#99999C'}]}/> : null}
  </View>;
}

export function createDiscovery({Text, Pressable}) {
  const {FlipCard} = createReadouts({Text, Pressable});

  function ChoiceSet({options, initial = [], max, clearable = false, label, style, onChange}) {
    const choices = [...new Set(options)];
    const limit = Number.isFinite(max) ? Math.max(0, Math.min(choices.length, Math.floor(max))) : choices.length;
    const [selection, setSelection] = React.useState(() => [...new Set(initial)]);
    const valid = values => values.filter(value => choices.includes(value)).slice(0, limit);
    const selected = valid(selection);
    const full = selected.length === limit;
    // Two presses may arrive before React commits. Dispatch callbacks only from
    // the press itself, never from a render or a replayable state updater.
    const latest = React.useRef(selection);
    function change(option) {
      const current = valid(latest.current);
      const clear = option === undefined;
      const remove = current.includes(option);
      if (clear ? !current.length : !remove && current.length >= limit) return;
      const next = clear ? [] : remove ? current.filter(value => value !== option) : [...current, option];
      latest.current = next;
      setSelection(next);
      onChange?.([...next]);
    }
    if (!choices.length) return null;
    return <View style={[{gap: 8}, style]}>
      <View style={[row, {minHeight: 48, gap: 8}]}>
        {label ? <Text style={[body, {flex: 1, fontWeight: '500'}]}>{label}</Text> : null}
        <View style={[row, {gap: 6}]} accessible accessibilityLiveRegion="polite"
          accessibilityLabel={`已选 ${selected.length}/${limit}${full ? '，已满' : ''}`}>
          <Text style={[small, full && {color: ink}]}>{full ? '已满' : '已选'}</Text>
          <Text style={count}>{selected.length}/{limit}</Text>
        </View>
        {!label ? <View style={{flex: 1}}/> : null}
        {clearable ? <Pressable accessibilityRole="button" accessibilityLabel="清空"
          disabled={!selected.length} accessibilityState={{disabled: !selected.length}}
          style={[center, {minWidth: 48, minHeight: 48}]} onPress={() => change()}>
          <Text style={[small, {color: selected.length ? ink : '#909094'}]}>清空</Text>
        </Pressable> : null}
      </View>
      {choices.map(option => {
        const checked = selected.includes(option);
        const disabled = full && !checked;
        return <Pressable key={option} accessibilityRole="checkbox" accessibilityLabel={option}
          accessibilityState={{checked, disabled}} disabled={disabled} onPress={() => change(option)}
          style={[row, {minHeight: 52, paddingHorizontal: 16, paddingVertical: 10,
            borderRadius: 16, backgroundColor: checked ? ink : paper}]}>
          <Text style={[body, {flex: 1, color: checked ? white : disabled ? muted : ink}]}>{option}</Text>
          <ChoiceMark checked={checked} disabled={disabled}/>
        </Pressable>;
      })}
    </View>;
  }

  function Accordion({items, initialIndex = -1, style}) {
    const [open, setOpen] = React.useState(initialIndex);
    return <View style={[{gap: 8}, style]}>
      {items.map(({title, body: answer}, index) => {
        const expanded = open === index;
        return <View key={index} style={{borderRadius: 16, backgroundColor: expanded ? paper : white,
          borderWidth: 1, borderColor: expanded ? paper : '#E3E3E5'}}>
          <Pressable accessibilityRole="button" accessibilityLabel={title} accessibilityState={{expanded}}
            onPress={() => setOpen(previous => previous === index ? -1 : index)}
            style={[row, {minHeight: 58, paddingHorizontal: 15, paddingVertical: 10}]}>
            <Text style={[body, {flex: 1, fontWeight: expanded ? '500' : '400'}]}>{title}</Text>
            <View style={[center, {width: 22, height: 22}]}>
              <View style={[stroke, {width: 14}]}/>
              {!expanded ? <View style={[stroke, {width: 14, transform: [{rotate: '90deg'}]}]}/> : null}
            </View>
          </Pressable>
          {expanded ? <Text style={[body, {paddingHorizontal: 15, paddingBottom: 15,
            color: '#48484A'}]}>{answer}</Text> : null}
        </View>;
      })}
    </View>;
  }

  function CardDeck({cards, loop = true, style}) {
    const [page, setPage] = React.useState({index: 0, flipped: false});
    const total = cards.length;
    if (!total) return null;
    const index = Math.min(page.index, total - 1);
    const card = cards[index];
    const flipped = index === page.index && page.flipped;
    function step(delta) {
      const forward = delta > 0;
      const title = forward ? '下一张' : '上一张';
      const disabled = total < 2 || (!loop && (forward ? index === total - 1 : index === 0));
      return <Pressable accessibilityRole="button" accessibilityLabel={title} disabled={disabled}
        accessibilityState={{disabled}} onPress={() => setPage(previous => {
          const next = Math.min(previous.index, total - 1) + delta;
          if (total < 2 || (!loop && (next < 0 || next >= total))) return previous;
          return {index: (next + total) % total, flipped: false};
        })} style={[center, {flex: 1, minHeight: 48, borderRadius: 24,
          backgroundColor: forward && !disabled ? ink : paper}]}>
        <Text style={[body, {color: disabled ? '#909094' : forward ? white : ink}]}>{title}</Text>
      </Pressable>;
    }
    return <View style={[{gap: 16}, style]}>
      {/* A different card must never inherit the outgoing card's animated face. */}
      <FlipCard key={index} front={card.front} back={card.back} flipped={flipped}
        style={{height: 222}} onPress={() => setPage(previous => ({
          index: Math.min(previous.index, total - 1), flipped: previous.index >= total || !previous.flipped,
        }))}/>
      <View style={row}>
        {step(-1)}
        <Text accessibilityLiveRegion="polite" style={[count, {minWidth: 56, textAlign: 'center'}]}>{index + 1} / {total}</Text>
        {step(1)}
      </View>
    </View>;
  }

  return {ChoiceSet, Accordion, CardDeck};
}
