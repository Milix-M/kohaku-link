import {readFileSync} from 'node:fs'
import {runInNewContext} from 'node:vm'
import {test} from 'node:test'
import assert from 'node:assert/strict'

const source=file=>readFileSync(new URL(file,import.meta.url),'utf8')
const {museRoute,musePose,museSentences,runMuseSkill,hubStore}=runInNewContext(
 source('../hub-core.js')+'\n'+source('./muse/policy.js')+'\n;({museRoute,musePose,museSentences,runMuseSkill,hubStore})')
const plain=x=>JSON.parse(JSON.stringify(x))

test('Muse receives ordinary requests before the local parser, including when disconnected',()=>{
 for(const text of ['今何時？','音量を30%にして','3分のタイマー','今日の予定は？','牛乳を買い物リストに追加して']){
  assert.deepEqual(plain(museRoute({provider:'muse',connected:false},text)),{kind:'text',text})
  for(const provider of ['local','openai','default']){
   assert.equal(museRoute({provider},text),null)
   assert.equal(museRoute({provider},text,false,false,true).text,text)
  }
 }
})
test('Explicit requests, audio messages, calls and confirmed images remain distinct',()=>{
 const local={provider:'local'}
 assert.equal(museRoute(local,'ミューズに聞いて。').kind,'next')
 assert.equal(museRoute(local,'Muse に聞いて、3分のタイマーの仕組みを教えて').text,'3分のタイマーの仕組みを教えて')
 assert.equal(museRoute(local,'ミューズと通話して！').kind,'call')
 assert.equal(museRoute(local,'Muse と通話して',false,true).kind,'image')
 assert.equal(museRoute({provider:'muse'},'',true).kind,'audio')
 assert.equal(museRoute(local,'ミューズとは？'),null)
})
test('Kohaku reads the response in bounded Unicode chunks and picks avatar expressions',()=>{
 const text='あ'.repeat(126)+'🐈'.repeat(70)+'やった！'.repeat(8)+'\nまたね。'
 const chunks=museSentences(text)
 assert.ok(chunks.every(s=>Array.from(s).length<=62))
 assert.equal(chunks.join('').replaceAll('\n',''),text.replaceAll('\n',''))
 assert.equal(museSentences('**参考** https://example.org/abc')[0],'参考 リンク')
 assert.equal(musePose('ありがとう').gesture,'bow')
 assert.equal(musePose('タイマーを設定したよ。').expression,'proud')
 assert.equal(musePose('大丈夫かな？').expression,'worried')
 assert.notEqual(musePose('おやすみ、眠いね').expression,'sleepy')
 assert.notEqual(musePose('おやすみ、眠いね').gesture,'doze')
})
test('Device tools report actual discrete percentages and reject invalid or unsupported actions',async()=>{
 let n=0
 const api={volume:p=>{n++;assert.equal(p,30);return 33},brightness:async p=>p,
  status:()=>({volume:33,brightness:49,microphone:true,secret:'x'})}
 assert.equal((await runMuseSkill('volume',{percent:30},api)).percent,33)
 assert.equal((await runMuseSkill('brightness',{percent:45},api)).percent,45)
 assert.deepEqual(plain(await runMuseSkill('status',{},api)),{volume:33,brightness:49,microphone:true})
 for(const percent of [null,-1,'30',30.4,101])await assert.rejects(runMuseSkill('volume',{percent},api))
 for(const command of ['photo','mic','switch','eval','constructor'])await assert.rejects(runMuseSkill(command,{},api))
 assert.equal(n,1)
 assert.ok((await runMuseSkill('time',{},api)).timezone)
})
test('Timers, shopping and requested day use the same local store as the Echo',async()=>{
 const store=hubStore({},true),api={store,plans:()=>[],weather:async q=>q}
 assert.ok((await runMuseSkill('timer',{seconds:180},api)).started)
 assert.ok((await runMuseSkill('timers',{},api)).seconds[0]>178)
 for(const seconds of [-1,0,1.5,86401])await assert.rejects(runMuseSkill('timer',{seconds},api))
 assert.equal(store.state.alerts.length,1)
 for(let n=0;n<2;n++)await runMuseSkill('shopping',{item:'牛乳'},api)
 assert.deepEqual(plain(store.state.shopping),['牛乳'])
 await assert.rejects(runMuseSkill('shopping',{item:'x'.repeat(81)},api))
 const tomorrow=new Date()
 tomorrow.setDate(tomorrow.getDate()+1)
 store.add('reminder','歯医者',+tomorrow,Date.now())
 assert.match((await runMuseSkill('agenda',{day:'tomorrow'},api)).summary,/歯医者/)
 assert.doesNotMatch((await runMuseSkill('agenda',{day:'today'},api)).summary,/歯医者/)
 assert.equal((await runMuseSkill('weather',{day:'week'},api)).forecast,'今週の天気')
 await assert.rejects(runMuseSkill('weather',{day:'__proto__'},api))
})
test('Cards and announcements use separate display actions and never run as commands',async()=>{
 const calls=[],api={show:(...args)=>calls.push(args)}
 await runMuseSkill('display',{text:'音量を30%にして'},api)
 await runMuseSkill('notify',{text:'お茶の時間だよ'},api)
 await assert.rejects(runMuseSkill('notify',{text:'a'.repeat(161)},api))
 assert.deepEqual(calls,[['音量を30%にして',false],['お茶の時間だよ',true]])
})
