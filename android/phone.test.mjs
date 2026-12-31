import test from 'node:test'
import assert from 'node:assert/strict'
import vm from 'node:vm'
import jsQR from './tests/vendor/jsQR.js'
import {readFileSync} from 'node:fs'
import {createDecipheriv,randomBytes,webcrypto} from 'node:crypto'

const read=file=>readFileSync(new URL(file,import.meta.url),'utf8')
const form=read('./phone.html'),qr=read('./qr/package/qrcode.js'),gcm=read('./qr/phone-gcm.js')
const session=randomBytes(32)

function makeField(id,attrs){
 const listeners={}
 const classes=new Set((attrs.match(/class="([^"]+)"/)?.[1]||'').split(/\s+/).filter(Boolean))
 const dataTab=attrs.match(/data-tab="([^"]+)"/)?.[1]
 const type=attrs.match(/type="([^"]+)"/)?.[1]||''
 return {
  id,type,hidden:attrs.includes('hidden'),value:'',checked:false,textContent:'',disabled:false,
  dataset:dataTab?{tab:dataTab}:{},
  classList:{toggle(c,on){if(on)classes.add(c);else classes.delete(c)},contains(c){return classes.has(c)}},
  addEventListener(ev,fn){(listeners[ev]||=[]).push(fn)},
  dispatch(ev){for(const fn of listeners[ev]||[])fn({target:this})},
  focus(){},children:[],appendChild(node){this.children.push(node)}
 }
}

function phone({protocol='http:',fragment=session.toString('base64url'),reply=202,initial={}}={}){
 const events={},requests=[],timers=new Map(),fields={}
 for(const [tag] of form.matchAll(/<[^>]+>/g)){
  const id=tag.match(/\bid="([\w-]+)"/)?.[1]
  if(id)fields[id]=makeField(id,tag)
 }
 const tabs=Object.values(fields).filter(f=>f.id.startsWith('tab-'))
 const panes=Object.values(fields).filter(f=>f.id.startsWith('pane-'))
 const listen=(event,handler)=>events[event]=handler
 const location={protocol,hash:'#'+fragment,pathname:'/test-session'}
 const page={
  document:{
   createElement:()=>({}),getElementById:id=>fields[id],
   querySelectorAll:sel=>sel==='.tab'?tabs:sel==='.pane'?panes:[],
   addEventListener:listen
  },
  addEventListener:listen,atob,btoa,TextEncoder,AbortController,crypto:webcrypto,location,
  setTimeout(fn,ms){timers.set(ms,fn);return ms},clearTimeout(ms){timers.delete(ms)},
  setInterval(){},clearInterval(){},
  history:{replaceState(_,title,url){assert.equal(url,location.pathname);location.hash=''}},
  async fetch(url,options){requests.push({url,...options});return {status:reply}}
 }
 page.window=page
 const context=vm.createContext(page)
 const template=form
  .replace('/* INITIAL_STATE */',()=>JSON.stringify(initial))
  .replace('/* QR_LIB */',()=>qr)
  .replace('/* PHONE_CRYPTO */',()=>protocol==='http:'?gcm:'')
 for(const [,script] of template.matchAll(/<script>([\s\S]*?)<\/script>/g))vm.runInContext(script,context)
 const submit=()=>fields.profile.onsubmit({preventDefault(){}})
 return {fields,submit,requests,events,timers,location}
}

function decoded(request){
 const {body}=request
 assert.equal(request.url,'/test-session')
 assert.equal(request.method,'POST')
 assert.equal(request.credentials,'omit')
 assert.equal(request.redirect,'error')
 assert.equal(request.headers['Content-Type'],'application/octet-stream')
 const d=createDecipheriv('aes-256-gcm',session,body.subarray(0,12))
 d.setAuthTag(body.subarray(-16))
 return Buffer.concat([d.update(body.subarray(12,-16)),d.final()]).toString()
}

function payloadJson(payload){
 assert.ok(payload.startsWith('KSET1|'))
 return JSON.parse(Buffer.from(payload.slice(6),'base64').toString())
}

test('Muse section includes token acquisition link and opens focused on .muse hash',async()=>{
 assert.match(form,/href="https:\/\/gadgets\.muse\.ai\/settings\/sdk-tokens"/)
 const {fields:f,requests,submit,location}=phone({fragment:session.toString('base64url')+'.muse'})
 assert.equal(location.hash,'')
 assert.equal(f['tab-muse'].classList.contains('active'),true)
 assert.equal(f['pane-muse'].classList.contains('active'),true)
 const token='mgst_'+'A'.repeat(43)
 for(const input of ['wrong',token.slice(0,-1),token.slice(0,-1)+'B']){
  f.museToken.value=input
  await submit()
  assert.equal(requests.length,0)
 }
 f.museToken.value=token
 await submit()
 assert.deepEqual(payloadJson(decoded(requests[0])),{museToken:token})
 assert.equal(f.museToken.value,'')
 assert.ok(f.fallback.hidden)
 assert.equal(requests.length,1)
})

test('Hydrates current device settings and submits only changed fields across all categories',async()=>{
 const {fields:f,submit,requests,timers}=phone({
  initial:{volume:40,brightness:60,burnInEnabled:true,kioskMode:true,museDirectCall:true,skyMode:'auto',voiceIndex:0}
 })
 assert.equal(f.volume.value,'40')
 assert.equal(f.brightness,undefined)
 assert.equal(f.brightnessMode,undefined)
 assert.equal(f.burnInEnabled.checked,true)
 assert.equal(f.greetingEnabled.checked,false)
 // No changes -> rejected locally
 await submit()
 assert.equal(requests.length,0)
 assert.match(f.note.textContent,/変更された項目がありません/)

 // Change settings across voice, screen, Muse, and kiosk (Muse-only, no OpenAI)
 assert.equal(f.aiKey,undefined)
 assert.equal(f.museProvider,undefined)
 f.voiceIndex.value='1';f.voiceIndex.dispatch('change')
 f.volume.value='75';f.volume.dispatch('change')
 f.skyMode.value='night';f.skyMode.dispatch('change')
 f.burnInEnabled.checked=false;f.burnInEnabled.dispatch('change')
 f.greetingEnabled.checked=true;f.greetingEnabled.dispatch('change')
 f.kioskMode.checked=false;f.kioskMode.dispatch('change')
 f.museCallMinutes.value='30';f.museCallMinutes.dispatch('change')

 await Promise.all([submit(),submit()])
 assert.equal(requests.length,1)
 const body=payloadJson(decoded(requests[0]))
 assert.deepEqual(body,{
  voiceIndex:1,volume:75,skyMode:'night',burnInEnabled:false,greetingEnabled:true,kioskMode:false,
  museCallMinutes:30
 })
 assert.equal(f.profile.hidden,true)
 assert.equal(f.finish.hidden,false)
 assert.equal(timers.size,0)
})

test('Phone PC setup is optional, supports MAC alone and does not opt into Muse',async()=>{
 const {fields:f,requests,submit}=phone({fragment:session.toString('base64url')+'.pc'})
 assert.equal(f['pane-device'].classList.contains('active'),true)
 assert.ok(f.pcSetup.open&&!f.pcSetup.hidden&&f.pcRemoveRow.hidden)
 f.pcMac.value='02-ab-cd-ef-10-11';f.pcMac.dispatch('input')
 await submit()
 assert.deepEqual(payloadJson(decoded(requests[0])),{pc:{mac:'02:AB:CD:EF:10:11',ip:'',tcp:'',allow:false}})
 assert.equal(f.pcMac.value,'')
 assert.equal(phone({protocol:'file:'}).fields.pcSetup.hidden,true)
})

test('PC settings preserve the saved MAC, support reset and explicit removal',async()=>{
 const initial={pc:{suffix:'10:11',ip:'192.168.1.25',tcp:'27036',allow:false}}
 const {fields:f,requests,submit}=phone({initial})
 assert.equal(f.pcMac.value,'')
 assert.match(f.pcMac.placeholder,/10:11/)
 assert.equal(f.pcTcp.value,'27036')
 assert.equal(f.pcAdvanced.open,false)
 f.pcRemove.checked=true;f.pcRemove.dispatch('change')
 assert.ok(f.pcFields.hidden)
 f.reset.onclick()
 assert.ok(!f.pcFields.hidden&&!f.pcRemove.checked)
 f.pcAllow.checked=true;f.pcAllow.dispatch('change')
 await submit()
 assert.deepEqual(payloadJson(decoded(requests[0])),{pc:{mac:'',ip:initial.pc.ip,tcp:'27036',allow:true}})
 const edit=phone({initial})
 edit.fields.pcRemove.checked=true;edit.fields.pcRemove.dispatch('change')
 await edit.submit()
 assert.deepEqual(payloadJson(decoded(edit.requests[0])),{pc:{remove:true}})
})

test('Invalid targets stay local and a failed PC submission has no offline fallback',async()=>{
 const {fields:f,requests,submit}=phone({reply:400})
 for(const [key,v] of [['pcAllow',true],['pcMac','FF:FF:FF:FF:FF:FF'],['pcMac','000000000000'],
  ['pcIp','8.8.8.8'],['pcMac','02:00:00:00:00:10'],['pcTcp','65536'],['pcIp',''],['pcIp','192.168.1.25']]){
  f[key][key==='pcAllow'?'checked':'value']=v;f[key].dispatch('change')
  await submit()
  assert.equal(requests.length,0)
  assert.ok(f.note.textContent)
 }
 f.pcTcp.value='443';f.pcTcp.dispatch('input')
 await submit()
 assert.equal(requests.length,1)
 assert.ok(f.fallback.hidden)
})

test('Failed Muse token submission never offers a QR fallback',async()=>{
 const {fields:f,requests,submit}=phone({reply:400})
 f.museToken.value='mgst_'+'A'.repeat(43)
 await submit()
 assert.equal(requests.length,1)
 assert.ok(f.fallback.hidden)
})

test('Missing key, expiry and leaving the page invalidate the form',async()=>{
 for(const event of ['missing','expired','pagehide']){
  const {fields:f,submit,requests,timers,events}=phone(event==='missing'?{fragment:''}:{})
  if(event!=='missing'){
   f.museToken.value='mgst_'+'A'.repeat(43)
   if(event==='expired')timers.get(300000)()
   else events.pagehide()
  }
  assert.equal(f.museToken.value,'')
  assert.equal(f.profile.hidden,true)
  assert.match(f.status.textContent,/QR/)
  f.volume.value='80';f.volume.dispatch('change')
  await submit()
  assert.equal(requests.length,0)
 }
})

test('Voice and dark-room clock settings do not write any brightness',async()=>{
 for(const id of [2,3,4]){
  const {fields:f,submit,requests}=phone({initial:{brightness:60,brightnessMode:'manual'}})
  f.voiceIndex.value=String(id);f.voiceIndex.dispatch('change')
  f.quietEnabled.checked=false;f.quietEnabled.dispatch('change')
  await submit()
  assert.deepEqual(payloadJson(decoded(requests[0])),{voiceIndex:id,quietEnabled:false})
 }
})

test('Call duration accepts every whole minute from 1 to 60',async()=>{
 for(const minutes of [1,2,17,59,60]){
  const {fields:f,submit,requests}=phone({initial:{museCallMinutes:31}})
  assert.equal(f.museCallMinutes.value,'31')
  f.museCallMinutes.value=String(minutes);f.museCallMinutes.dispatch('input')
  await submit()
  assert.deepEqual(payloadJson(decoded(requests[0])),{museCallMinutes:minutes})
 }
 for(const value of ['','0','-1','1.5','60.1','61','7a']){
  const {fields:f,submit,requests}=phone()
  f.museCallMinutes.value=value;f.museCallMinutes.dispatch('input')
  await submit()
  assert.equal(requests.length,0)
  assert.match(f.note.textContent,/1〜60分/)
 }
})

test('Video call preference is separate from direct calling',async()=>{
 const {fields:f,submit,requests}=phone({initial:{videoDefault:false,museDirectCall:true}})
 f.videoDefault.checked=true;f.videoDefault.dispatch('change')
 await submit()
 assert.deepEqual(payloadJson(decoded(requests[0])),{videoDefault:true})
})

test('Only paired local chat names are offered and switching sends no thread ID',async()=>{
 const {fields:f,submit,requests}=phone({initial:{musePaired:true,chatNames:['メイン','仕事'],chatName:'メイン'}})
 assert.equal(f.chatRow.hidden,false)
 assert.equal(f.chatName.children[1].textContent,'仕事')
 f.chatName.value='仕事';f.chatName.dispatch('change')
 await submit()
 assert.deepEqual(payloadJson(decoded(requests[0])),{chatName:'仕事'})
})

test('Character reading can be changed and cleared without changing wake defaults',async()=>{
 for(const reading of ['ヒマリ','']){
  const {fields:f,submit,requests}=phone({initial:{wakeReading:'コハル'}})
  f.wakeReading.value=reading
  f.wakeReading.dispatch('input')
  await submit()
  assert.deepEqual(payloadJson(decoded(requests[0])),{wakeReading:reading})
 }
})

test('Offline QR decodes to only the edited settings and closing clears it',async()=>{
 const {fields:f,requests,submit}=phone({protocol:'file:',initial:{volume:40}})
 let rgba
 f.image.getContext=()=>{
  const size=f.image.width
  rgba=new Uint8ClampedArray(size*size*4).fill(255)
  return {fillRect(x,y,w,h){
   if(this.fillStyle==='#fff')return
   for(let row=y;row<y+h;row++)for(let col=x;col<x+w;col++){
    const offset=4*(row*size+col)
    rgba.fill(0,offset,offset+3)
   }
  }}
 }
 f.wakeReading.value='ヒマリ'
 f.wakeReading.dispatch('input')
 await submit()
 assert.equal(f.result.hidden,false)
 const code=jsQR(rgba,f.image.width,f.image.height)
 assert.ok(code,'The rendered QR must be readable')
 assert.deepEqual(payloadJson(code.data),{wakeReading:'ヒマリ'})
 assert.equal(requests.length,0)
 f.close.onclick()
 assert.equal(f.result.hidden,true)
 assert.equal(f.image.width,1)
 assert.equal(f.wakeReading.value,'')
})
