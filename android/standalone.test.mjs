import test from 'node:test'
import assert from 'node:assert/strict'
import vm from 'node:vm'
import {readFileSync} from 'node:fs'

const code=readFileSync(new URL('./standalone.js',import.meta.url),'utf8')
function load(local=true,bridge={}){
 const window={},workers=[],sources=[]
 class Worker{
  constructor(url,opts){
   assert.equal(url,'/chibi/worker.mjs')
   assert.equal(opts.type,'module')
   workers.push(this)
  }
  postMessage(data){this.data=data}
  reply(result){this.onmessage({data:{id:this.data.id,kind:this.data.kind,...result}})}
  terminate(){this.closed=true}
 }
 const context={
  state:'running',
  createBufferSource(){
   const s={connect:x=>x,disconnect(){},start(){this.started=true},stop(){this.stopped=true}}
   sources.push(s)
   return s
  },
  createAnalyser:()=>({connect(){},disconnect(){}}),
  createBuffer:()=>({copyToChannel(){}})
 }
 vm.runInNewContext(code,{Kohaku:{isStandalone:()=>local,...bridge},window,Worker,context,document:{hidden:false},btoa,
  unlock(){},speaking:false,prefs:{chibiVoice:'yamato'},rmsOf:()=>0,AbortController,DOMException,Float32Array,Int16Array,
  setTimeout,clearTimeout,setInterval,clearInterval,performance})
 return {local:window.kohakuLocal,window,workers,sources}
}
test('Link does not enable the standalone worker',()=>{
 const {local,workers}=load(false)
 assert.equal(local,undefined)
 assert.equal(workers.length,0)
})
test('JNI receives little-endian PCM for the selected slice, including silence',async()=>{
 let job
 const {local,workers}=load(true,{startRecognition(id,b64){job={id,b64};return true}})
 const task=local.recognize(new Int16Array([100,-32768,0,32767,100]).subarray(1,4))
 assert.equal(Buffer.from(job.b64,'base64').toString('hex'),'00800000ff7f')
 local.nativeResult(job.id,' 今何時？ ')
 assert.equal(await task,'今何時？')
 assert.equal(workers.length,0)
 const empty=local.recognize(new Int16Array(80))
 local.nativeResult(job.id,'')
 assert.equal(await empty,'')
 assert.equal(workers.length,0)
})
test('JNI unavailable or failed falls back to the same audio',async()=>{
 for(const accepted of [false,true]){
  let current
  const {local,workers}=load(true,{startRecognition(id){current=id;return accepted}})
  const samples=new Int16Array([2,0,-32768,1])
  const done=local.recognize(samples)
  if(accepted)local.nativeResult(current,null)
  await new Promise(resolve=>setImmediate(resolve))
  assert.equal(workers[0].data.samples,samples)
  workers[0].reply({text:'3分のタイマー'})
  assert.equal(await done,'3分のタイマー')
 }
})
test('cancelled JNI results cannot trigger commands or restart Wasm',async()=>{
 const ids=[],cancelled=[]
 const {local,workers,window}=load(true,{startRecognition(id){ids.push(id);return true},cancelRecognition(id){cancelled.push(id)}})
 const ticker={maxFPS:16}
 window.kohakuApp={ticker}
 const controller=new AbortController()
 const first=local.recognize(new Int16Array(3000),controller.signal)
 assert.equal(ticker.maxFPS,6)
 controller.abort()
 await assert.rejects(first,{name:'AbortError'})
 assert.equal(ticker.maxFPS,16)
 window.voiceBusy=true
 const second=local.recognize(new Int16Array(3000))
 local.nativeResult(ids[0],'3分タイマー')
 local.nativeResult(ids[1],'おはよう')
 assert.deepEqual(cancelled,[ids[0]])
 assert.equal(await second,'おはよう')
 assert.equal(ticker.maxFPS,24)
 assert.equal(workers.length,0)
})
test('interrupting ASR discards stale commands and the next turn gets a fresh worker',async()=>{
 const {local,workers}=load()
 const ctrl=new AbortController()
 const first=local.recognize(new Int16Array(16000),ctrl.signal)
 ctrl.abort()
 await assert.rejects(first,{name:'AbortError'})
 assert.equal(workers[0].closed,true)
 const second=local.recognize(new Int16Array(16000))
 workers[0].reply({text:'3分タイマー'})
 workers[1].reply({text:'今何時？'})
 assert.equal(await second,'今何時？')
})
test('playback uses the chosen speaker, releases the mouth and stops on cancel',async()=>{
 const {local,window,workers,sources}=load()
 const ctrl=new AbortController()
 const speech=local.speak('おはよう',ctrl.signal)
 assert.equal(workers[0].data.voice,'yamato')
 workers[0].reply({audio:new Float32Array(24000),sampleRate:24000})
 await new Promise(resolve=>setImmediate(resolve))
 assert.ok(sources[0].started&&window.voiceCall)
 ctrl.abort()
 await assert.rejects(speech,{name:'AbortError'})
 assert.equal(sources[0].stopped,true)
 assert.equal(window.voiceJaw,0)
 assert.equal(window.voiceCall,false)
})
test('speakParts prefetches next chunk and fires caption callback on playback start',async()=>{
 const {local,workers,sources}=load()
 const started=[]
 const done=local.speakParts(['最初の文です。','次の文です。'],undefined,(part,idx)=>started.push([idx,part]))
 assert.equal(workers[0].data.text,'最初の文です。')
 assert.deepEqual(started,[])
 workers[0].reply({audio:new Float32Array(24000),sampleRate:24000})
 await new Promise(resolve=>setImmediate(resolve))
 assert.deepEqual(started,[[0,'最初の文です。']])
 assert.equal(workers[0].data.text,'次の文です。')
 workers[0].reply({audio:new Float32Array(24000),sampleRate:24000})
 sources[0].onended()
 await new Promise(resolve=>setImmediate(resolve))
 assert.deepEqual(started,[[0,'最初の文です。'],[1,'次の文です。']])
 sources[1].onended()
 await done
})
