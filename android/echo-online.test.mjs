import test from 'node:test'
import assert from 'node:assert/strict'
import vm from 'node:vm'
import {readFileSync} from 'node:fs'

const code=readFileSync(new URL('./echo-online.js',import.meta.url),'utf8')
const day=i=>new Date(Date.now()+9*3600000+i*86400000).toISOString().slice(0,10)
function room(){
 const events={},calls=[],cancelled=[]
 const bridge={
  request(id,action,input){calls.push({id,action,input:JSON.parse(input)});return true},
  cancel(id){cancelled.push(id)}
 }
 const listen=(event,fn)=>events[event]=fn
 const window={EchoNet:bridge,addEventListener:listen}
 const document={hidden:false,addEventListener:listen,getElementById(){return null}}
 vm.runInNewContext(code,{window,document,setTimeout,clearTimeout,DOMException})
 const api=window.echoOnline
 const finish=(value,error)=>api.result(calls.at(-1).id,{value,error})
 async function init(options){
  const promise=api.reload()
  assert.equal(calls.at(-1).action,'status')
  finish(options)
  await promise
 }
 return {api,init,calls,cancelled,finish,events,document}
}
test('Duplicate resume, disabled cloud and server fallback preserve privacy',async()=>{
 const {api,calls,init,finish}=room()
 const a=api.reload(),b=api.reload()
 assert.equal(calls.length,1)
 finish({aiEnabled:false,canChat:true})
 await Promise.all([a,b])
 assert.equal(await api.answer('こんにちは'),null)
 await init({aiEnabled:true,canChat:false})
 assert.equal(api.enabled(),false)
 assert.equal(await api.answer('どこにいる？'),null)
 assert.equal(await api.local('明日の天気は？'),null)
 assert.equal(calls.length,2)
})
test('Home control only matches positive, complete appliance intents',async()=>{
 const {api,calls,init,finish}=room()
 await init({switchEnabled:true,aiEnabled:true,canChat:true})
 for(const s of ['音楽をつけて','エアコンを消さないで','電気をつけてもいい？','明日電気を消して','テレビを消して','明るくして','電気をつけてとメモして','照明をつけてエアコンを切って'])assert.equal(await api.local(s),null)
 assert.equal(calls.length,1)
 for(const [line,device,on] of [['部屋の照明をつけて。','light',true],['ライトを消して','light',false],['エアコンをオフにして','ac',false],['電気を点けて','light',true]]){
  const promise=api.local(line)
  assert.equal(calls.at(-1).action,'switch')
  assert.deepEqual(calls.at(-1).input,{device,on})
  finish('受け付けました')
  assert.equal(await promise,'受け付けました')
 }
 const p=api.answer('どうしたらいい？')
 finish('エアコンをつけて')
 assert.equal(await p,'エアコンをつけて')
 assert.equal(calls.at(-1).action,'answer')
})
test('Cloud is cancelled without retry when interrupted',async()=>{
 const {api,calls,init,finish,cancelled}=room()
 await init({aiEnabled:true,canChat:true})
 const signal=new AbortController()
 const pending=api.answer('こんにちは',signal.signal)
 signal.abort()
 await assert.rejects(pending,{name:'AbortError'})
 assert.deepEqual(cancelled,[calls.at(-1).id])
 finish('late response')
 assert.equal(calls.length,2)
})
test('Offline weather uses cache, then refreshes automatically on reconnect',async()=>{
 const {api,calls,init,finish,events}=room()
 const forecast={city:'大阪市',name:'大阪市',time:Date.now()-4500000,temp:17,code:1,days:Array.from({length:7},(_,i)=>({date:day(i),code:i,high:20+i,low:10+i,rain:i*10}))}
 await init({weatherEnabled:true,city:forecast.city,forecast})
 assert.equal(calls.at(-1).action,'forecast')
 finish(null,'offline')
 await new Promise(resolve=>setTimeout(resolve,1))
 try{
  assert.match(await api.local('明日の天気は？'),/最高21度、最低11度、降水確率は10パーセント/)
  assert.equal(calls.length,2)
  api.reconnect()
  assert.equal(calls.length,3)
  finish({...forecast,temp:25,time:Date.now()})
  await new Promise(resolve=>setTimeout(resolve,1))
  assert.match(await api.local('今の天気'),/25度/)
  assert.equal((await api.local('週間天気')).match(/曜は/g).length,7)
 }finally{events.pagehide()}
})
