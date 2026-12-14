const assert=require('node:assert/strict'),fs=require('node:fs'),vm=require('node:vm')
const delivered=[],changes=[]
const src=fs.readFileSync('progress.js','utf8')
const sandbox={TextDecoder,voiceProgress:(_,stage,step,steps)=>changes.push([stage,step,steps]),enqueueSound:(_,data)=>delivered.push([...data])}
vm.createContext(sandbox)
vm.runInContext(src.slice(src.indexOf('async function readSpeechFrames')),sandbox)
function frame(tag,data){
 const h=Buffer.alloc(5);h[0]=tag.charCodeAt(0)
 h.writeUInt32BE(data.length,1)
 return Buffer.concat([h,Buffer.from(data)])
}
const all=Buffer.concat([frame('S','{"stage":"sampling","step":1,"steps":2}'),frame('A',[7,9,12,23]),frame('S','{"stage":"tail"}'),frame('A',[24,25]),frame('E',[])])
async function read(bytes,n){
 const stream=new ReadableStream({start(c){
  for(let i=0;i<bytes.length;i+=n)c.enqueue(bytes.subarray(i,i+n))
  c.close()
 }})
 return sandbox.readSpeechFrames(stream,{},new AbortController().signal)
}
;(async()=>{
 for(let i=1;i<=all.length;i++){
  delivered.length=changes.length=0
  assert.deepEqual([...await read(all,i)],[7,9,12,23,24,25])
  assert.deepEqual(delivered,[[7,9,12,23],[24,25]])
  assert.deepEqual(changes,[['sampling',1,2],['tail',undefined,undefined]])
 }
 await assert.rejects(read(all.subarray(0,-1),8))
 await assert.rejects(read(frame('A',[0]),4))
 await assert.rejects(read(Buffer.from([65,255,255,255,255]),4))
 console.log('Speech frames and truncated packets OK')
})()
// Exercise actual delivery times with an open response, including an abort
// before the adaptive buffer has enough audio to start playback.
async function delivery(mode,ms,expected,cancel=false){
 let clock=0,controller
 const played=[],r={currentCue:{}},stop=new AbortController()
 const env={TextDecoder,performance:{now:()=>clock},voiceProgress(){},enqueueSound(_,data){played.push(data[0])}}
 vm.createContext(env)
 vm.runInContext(src.slice(src.indexOf('async function readSpeechFrames')),env)
 const body=new ReadableStream({start(c){controller=c}})
 const result=env.readSpeechFrames(body,r,stop.signal,mode)
 const flush=()=>new Promise(resolve=>setImmediate(resolve))
 for(let step=1;step<=4;step++){
  controller.enqueue(frame('S',JSON.stringify({stage:'window',step,steps:4})))
  await flush()
  clock+=ms
  controller.enqueue(frame('A',Buffer.alloc(48000,step)))
  await flush()
  assert.equal(played.length,expected[step-1])
  if(cancel){
   stop.abort();controller.close()
   assert.equal(await result,undefined);assert.equal(played.length,0)
   return
  }
 }
 controller.enqueue(frame('E',[]));controller.close()
 const cache=await result
 assert.equal(cache.length,192000)
 assert.deepEqual(played,[1,2,3,4])
 assert.equal(r.currentCue.rolling,true)
}
;(async()=>{
 await delivery('fast',800,[1,2,3,4])
 await delivery('auto',180,[1,2,3,4])
 await delivery('auto',500,[0,2,3,4])
 await delivery('auto',800,[0,0,3,4])
 await delivery('auto',800,[0],true)
 await delivery('full',100,[0,0,0,0])
 console.log('Adaptive playback, earliest start, full wait, cancellation and PCM order OK')
})()

// 1.8 increases block length while the listener hears the first blocks.
// Test the actual buffer decisions with finite generation and network delays.
async function ramp(mode,costs,expect,abortAt=0){
 let clock=0,controller
 const delivered=[],labels=[],r={currentCue:{}},stop=new AbortController()
 const env={TextDecoder,performance:{now:()=>clock},voiceProgress(_,s){labels.push(s)},enqueueSound(_,data){delivered.push(data[0])}}
 vm.createContext(env)
 vm.runInContext(src.slice(src.indexOf('async function readSpeechFrames')),env)
 const result=env.readSpeechFrames(new ReadableStream({start(c){controller=c}}),r,stop.signal,mode)
 const flush=()=>new Promise(resolve=>setImmediate(resolve))
 const sizes=[9,7,9,11,13,15,17,19,2]
 for(let i=0;i<costs.length;i++){
  controller.enqueue(frame('S',JSON.stringify({stage:'ramp',step:i+1,steps:costs.length})))
  await flush()
  clock+=costs[i]
  controller.enqueue(frame('A',Buffer.alloc(3840*sizes[i],i+1)))
  await flush()
  assert.equal(delivered.length,expect[i])
  assert.equal(labels[i],'window')
  if(i+1===abortAt){
   stop.abort();controller.close()
   assert.equal(await result,undefined)
   return
  }
 }
 controller.enqueue(frame('E',[]));controller.close()
 const cache=await result
 assert.equal(cache.length,sizes.slice(0,costs.length).reduce((n,i)=>n+i*3840,0))
 assert.deepEqual(delivered,costs.map((_,i)=>i+1))
 assert.equal(r.currentCue.rolling,true)
}
;(async()=>{
 await ramp('auto',[180,155,190,250,290,320,340,395,65],[1,2,3,4,5,6,7,8,9])
 await ramp('auto',[300,200,240,310],[0,2,3,4])
 await ramp('auto',[850,650,850,900],[0,0,0,4])
 await ramp('fast',[850,650,850,900],[1,2,3,4])
 await ramp('full',[180,150,210,240],[0,0,0,0])
 await ramp('auto',[800,500,900],[0],1)
 await assert.rejects(read(frame('S','{"stage":"ramp","step":1,"steps":900000000}'),5),/bad progress/)
 console.log('Variable window deadlines, legacy labels, bounded input and cancellation OK')
})()
