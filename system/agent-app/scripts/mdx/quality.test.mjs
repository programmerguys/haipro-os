// SPDX-License-Identifier: Apache-2.0
import assert from 'node:assert/strict';
import test from 'node:test';
import {compileNative} from './native.mjs';
import {reviewNative} from './quality.mjs';

function review(body,options={},prefix='') {
  return reviewNative(prefix+'\nexport default function Screen(props){return (<>'+body+'</>);}', options);
}

test('a compiled MDX document reaches review with the actual surface contract',()=>{
  const mdx='<Tile material="night">\n  <Ink color="#101820">今天</Ink>\n</Tile>';
  const issues=reviewNative(compileNative('home',mdx));
  assert.equal(issues.length,1);
  assert.match(issues[0],/^L\d+ .*反差/);
  assert.doesNotMatch(issues[0],/今天|101820/);
  for (const surface of ['home','onboarding','application','lock','assistant','controls','minusone']) {
    assert.deepEqual(reviewNative(compileNative(surface,'<Ink>测试</Ink>'),{surface}),[]);
  }
});

test('recognizes no-op event handlers including const and function bindings',()=>{
  for (const fn of ['() => {}','() => {/* later */}', '() => undefined','() => void 0',
    '() => props.close', '() => console.log("pending")','async () => {return false}', 'notYet','later']) {
    assert.match(review('<Choice label="A" selected={false} onPress={'+fn+'} />',{},
      'const notYet=()=>null;function later(){ }').join(' '),/点击没有实际/);
  }
  for (const el of ['<Action label="打开"/>','<Pressable><Ink>打开</Ink></Pressable>',
    '<Text accessibilityRole="button">编辑</Text>']) assert.match(review(el).join(' '),/没有绑定/);
});

test('not an OS API filter, controls may delegate to native modules, roles and state',()=>{
  for(const node of [
    '<Action label="设置" onPress={() => Linking.openSettings()} />',
    '<AppMenu onPress={props.openAllApps}/>',
    '<Tile onPress={async ()=>{await props.saveData({...props.data,live:true})}} />',
    '<Pressable onPress={()=>void NativeModules.SomeService.toggle()} />',
    '<Pressable onLongPress={props.menu} />',
    '<Pressable onPressIn={()=>setActive(true)} onPressOut={()=>setActive(false)} />',
    '<Pressable {...props.touch} />',
    '<Action label="暂不可用" disabled onPress={()=>{}} />',
    '<Text accessibilityRole="button" onAccessibilityAction={props.handle}>播放</Text>',
    '<View role="button"><Pressable onPress={()=>props.go()}/></View>',
    '<View><Action onPress={()=>count++} label="count"/></View>',
    '<Action onPress={()=>console.log(props.perform())} label="记录" />',
    '<Pressable onPress={allowed ? props.go : undefined} />',
    '<Ink>“TODO” 是工作项列表里的普通文字</Ink>',
    '{false && <Action label="忽略" onPress={()=>{}}/>}',
  ]) assert.deepEqual(review(node),[],node);
});

test('recognizes opaque colors, colors inherited through layout-only components and style arrays',()=>{
  for(const node of [
    '<Tile material="night"><Stack><Row><Ink color="#14253A">测试</Ink></Row></Stack></Tile>',
    '<Tile material="night"><Metric value={12} color="black"/></Tile>',
    '<View style={{backgroundColor:"#eee"}}><Text style={{color:"#fff"}}>标题</Text></View>',
    '<View style={{backgroundColor:"white"}}><Text style={[{color:"#111"},{color:"rgb(255,255,255)"}]}>标题</Text></View>',
    '<Canvas theme="light"><Ink style={{color:"#FAFAFA"}}>标题</Ink></Canvas>',
  ]) assert.match(review(node).join(' '), /反差/,node);
  const prefix='const tone="#252525";const s=StyleSheet.create({ink:{color:tone},panel:{backgroundColor:"#242424"}});';
  assert.match(review('<View style={s.panel}><Text style={s.ink}>内容</Text></View>',{},prefix).join(' '),/反差/);
});

test('leaves auto ink, dynamic paint, alternate backgrounds and deliberate images alone',()=>{
  for(const node of [
    '<Tile material="night"><Ink>标题</Ink></Tile>',
    '<Tile material="night"><Ink color="#8FE6CC">标题</Ink></Tile>',
    '<Tile material="night"><View style={{backgroundColor:"white"}}><Ink color="#14253A">标题</Ink></View></Tile>',
    '<Tile material={props.material}><Ink color="#161616">标题</Ink></Tile>',
    '<Tile material="night"><Text style={[{color:"#111"},props.ink]}>标题</Text></Tile>',
    '<Tile material="night"><Text style={{backgroundColor:props.bg,color:"#111"}}>标题</Text></Tile>',
    '<Canvas theme="dark"><props.Wallpaper/><Ink color="#111">标题</Ink></Canvas>',
    '<Canvas theme="dark"><Image style={{position:"absolute"}}/><Text style={{color:"#111"}}>标题</Text></Canvas>',
    '<Canvas theme="dark"><Text style={{color:"rgba(0,0,0,0.5)"}}>标题</Text></Canvas>',
  ]) assert.deepEqual(review(node),[],node);
});

test('static size warnings require a nonshrinkable, unwrapped flow',()=>{
  const split='<View style={{width:210}}/><View style={{width:200}}/>';
  const tall='<View style={{height:500}}/><View style={{height:300}}/>';
  const row='<View style={{flexDirection:"row"}}>'+split+'</View>';
  const vertical='<Stack>'+tall+'</Stack>';
  assert.match(review(row).join(' '),/宽度/);
  const fixed='<View style={{width:540}}><Ink>标题</Ink></View>';
  assert.match(review(fixed).join(' '),/宽度/);
  assert.deepEqual(review('<ScrollView horizontal>'+fixed+'</ScrollView>'),[]);
  assert.deepEqual(review('<CustomScroller>'+fixed+'</CustomScroller>'),[]);
  assert.match(review('<Row style={{flexWrap:"nowrap"}}>'+split+'</Row>').join(' '),/宽度/);
  assert.match(review(vertical).join(' '),/高度/);
  assert.deepEqual(review(vertical,{height:820}),[]);
  assert.deepEqual(review(row,{width:420}),[]);
  for(const node of [
    '<Row>'+split+'</Row>',
    '<ScrollView>'+vertical+'</ScrollView>',
    '<ScrollView horizontal>'+row+'</ScrollView>',
    '<View style={{flexDirection:"row", flexWrap:"wrap"}}>'+split+'</View>',
    '<Stack><View style={{height:800,flexShrink:1}}/></Stack>',
    '<Stack><View style={{height:800,position:"absolute"}}/></Stack>',
    '<Stack><View style={{height:800,maxHeight:300}}/></Stack>',
    '<Stack><View style={{height:props.height}}/></Stack>',
    '<Stack><View style={{height:500}}/>{active && <View style={{height:500}}/>}</Stack>',
  ]) assert.deepEqual(review(node),[],node);
});

test('flags empty screens, leaves live expressions and custom UI alone',()=>{
  for (const fragment of ['','<View style={{flex:1}}/>','<View/>','<Canvas><Stack>{null}</Stack></Canvas>','<Ink> </Ink>',
     '<View style={{display:"none"}}><Text>文本</Text></View>']) {
    assert.match(review(fragment).join(' '),/可见内容/);
  }
  for (const node of ['{props.activeTool}','{props.before}{props.after}','<Clock/>','<Now/>',
    '<Tile><Ink>{0}</Ink></Tile>', '<View style={{width:100,height:100,backgroundColor:"red"}}/>']) {
    assert.deepEqual(review(node),[]);
  }
  assert.deepEqual(reviewNative('export default () => (ready ? <View/> : <Clock/>)'),[]);
  assert.match(reviewNative('export default () => null')[0],/可见内容/);
});

test('review never imports code, reads object getters or calls an expression',()=>{
  const source='import fn from "not-installed"; throw new Error("do not run"); const value = { get ink() { throw Error() } };';
  assert.deepEqual(review('<Ink style={value.ink}>{fn()}</Ink>',{},source),[]);
});

test('style cycles, shadowed declarations and split gesture handlers are not conclusive',()=>{
  const cyclic='const loop=[loop,loop,loop,loop,loop,loop];';
  assert.deepEqual(review('<View style={loop}><Now/></View>',{},cyclic),[]);
  assert.deepEqual(review('<View accessibilityRole="button" onTouchStart={props.tap}><Ink>标题</Ink></View>'),[]);
  assert.deepEqual(review('<Button onPress={noop}/>',{},'const noop=()=>{}; function helper(noop) {return noop()}'),[]);
  assert.deepEqual(review('<Widget role="button" />'),[]);
});
