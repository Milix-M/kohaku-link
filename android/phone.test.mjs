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
  setAttribute(k,v){this[k]=v},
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

const widget=(slot,kind,wide=false,label='',prompt='')=>({slot,kind,wide,label,prompt})
const change=(field,value)=>{
 if(field.type==='checkbox')field.checked=value
 else field.value=value
 field.dispatch(field.type==='text'?'input':'change')
}

test('Home deep link hydrates the grid and only sends the edited layout, never card contents',async()=>{
 const initial={home:{clock:'compact',date:false,widgets:[
  {...widget(3,'memo'),text:'未送信の内容'},widget(0,'schedule',true,'カレンダー','明日の予定')
 ]}}
 const {fields:f,requests,submit,location}=phone({initial,fragment:session.toString('base64url')+'.home'})
 assert.equal(location.hash,'')
 assert.ok(f['pane-home'].classList.contains('active'))
 assert.ok(f.homeDay.hidden&&f.homeTime.classList.contains('compact'))
 assert.ok(f.homeSlot0.classList.contains('wide')&&f.homeSlot1.hidden)
 assert.equal(f.homeTitle0.textContent,'カレンダー')
 assert.ok(f['add-schedule'].disabled&&f['add-memo'].disabled&&!f['add-muse'].disabled)
 f.homeSlot0.onclick()
 assert.equal(f.homePrompt.value,'明日の予定')
 change(f.homeLabel,'別の名前')
 f.reset.onclick()
 f.homeSlot0.onclick()
 assert.equal(f.homeLabel.value,'カレンダー')
 await submit()
 assert.equal(requests.length,0)
 change(f.homeClock,'hidden')
 change(f.homeDate,true)
 assert.ok(!f.homeDay.hidden&&f.homeTime.hidden)
 f.homeSlot2.onclick()
 f['add-muse'].onclick()
 change(f.homeLabel,'  <b>今週</b>  ')
 change(f.homePrompt,'  今週の振り返り  ')
 assert.equal(f.homeTitle2.textContent,'<b>今週</b>')
 await submit()
 assert.deepEqual(payloadJson(decoded(requests[0])),{home:{clock:'hidden',date:true,widgets:[
  widget(0,'schedule',true,'カレンダー','明日の予定'),widget(2,'muse',false,'<b>今週</b>','今週の振り返り'),widget(3,'memo')
 ]}})
})

test('Home slot swaps and width changes preserve neighboring widgets and questions',async()=>{
 const {fields:f,requests,submit}=phone()
 f['tab-home'].onclick()
 f['add-list'].onclick()
 assert.equal(f.homePrompt.placeholder,'買い物リストに残っているものを教えて')
 f.homeSlot1.onclick()
 assert.ok(f['add-list'].disabled)
 f['add-muse'].onclick()
 change(f.homePrompt,'今夜の献立')
 f.homeWidth.onclick()
 assert.equal(f.homeTitle0.textContent,'Muse')
 assert.ok(f.homeSlot1.hidden&&!f.homeSlot3.hidden)
 assert.equal(f.homeTitle2.textContent,'リスト')
 f.homeSlot3.onclick()
 f['add-music'].onclick()
 assert.ok(f.homeMuse.hidden&&f.homeWidth.disabled&&f.homePos0.disabled)
 f.homePos2.onclick()
 assert.equal(f.homeTitle3.textContent,'リスト')
 f.homeSlot0.onclick()
 f.homePos2.onclick()
 assert.equal(f.homeTitle0.textContent,'再生中')
 assert.equal(f.homeTitle1.textContent,'リスト')
 assert.equal(f.homeTitle2.textContent,'Muse')
 assert.ok(f.homeSlot3.hidden)
 f.homeSmall.onclick()
 assert.ok(!f.homeSlot3.hidden)
 f.homeSlot3.onclick()
 assert.ok(!f['add-muse'].disabled)
 f['add-muse'].onclick()
 f.homeRemove.onclick()
 f['add-status'].onclick()
 assert.ok(f.homeWidth.disabled)
 await submit()
 assert.deepEqual(payloadJson(decoded(requests[0])),{home:{clock:'large',date:true,widgets:[
  widget(0,'music'),widget(1,'list'),widget(2,'muse',false,'','今夜の献立'),widget(3,'status')
 ]}})
})

test('Tall agenda swaps columns and rotates without losing content or refresh settings',async()=>{
 const {fields:f,requests,submit}=phone()
 f['tab-home'].onclick()
 assert.equal(f.homePresets.hidden,false)
 f.presetDay.onclick()
 assert.ok(f.homePresets.hidden&&f.homeSlot2.hidden&&f.homeSlot0.classList.contains('tall'))
 assert.equal(f.homePos1.textContent,'右列')
 change(f.homeRefresh,'30')
 change(f.homePrompt,'明日の予定を教えて')
 f.homePos1.onclick()
 assert.ok(f.homeSlot3.hidden)
 assert.equal(f.homeTitle0.textContent,'リスト')
 assert.equal(f.homeTitle2.textContent,'メモ')
 f.homeSlot2.onclick()
 assert.ok(f.homeWidth.disabled&&f.homePos1.disabled&&f.homeHeight.disabled)
 f.homeSlot1.onclick()
 f.homeWidth.onclick()
 assert.ok(f.homeSlot1.hidden&&!f.homeSlot3.hidden)
 assert.equal(f.homeTitle3.textContent,'リスト')
 assert.equal(f.homeTitle0.textContent,'予定')
 f.homeHeight.onclick()
 assert.ok(f.homeSlot2.hidden)
 assert.equal(f.homeTitle1.textContent,'メモ')
 assert.equal(f.homeRefresh.value,'30')
 await submit()
 assert.deepEqual(payloadJson(decoded(requests[0])).home.widgets,[
  {...widget(0,'schedule',false,'','明日の予定を教えて'),tall:true,refreshMinutes:30},
  widget(1,'memo'),widget(3,'list')
 ])
})

test('Home presets only populate empty layouts and never schedule questions',async()=>{
 const {fields:f,requests,submit}=phone()
 f['tab-home'].onclick()
 f.presetGrid.onclick()
 assert.ok(f.homeHeight.disabled&&f.homeWidth.disabled)
 f.presetMusic.onclick()
 assert.equal(f.homeTitle0.textContent,'予定')
 f.homeDefault.onclick()
 f.presetMusic.onclick()
 assert.ok(f.homeSlot1.hidden)
 f.homeSlot2.onclick()
 f.homeSlot0.onclick()
 assert.ok(f.homeRefresh.disabled)
 await submit()
 assert.deepEqual(payloadJson(decoded(requests[0])).home.widgets,[
  widget(0,'muse',true),widget(2,'music'),widget(3,'status')
 ])
})

test('Auto-refresh follows each widget and turning it off preserves the legacy layout',async()=>{
 const initial={home:{clock:'large',date:true,widgets:[
  {...widget(0,'schedule'),refreshMinutes:30},widget(1,'memo'),{...widget(2,'list'),refreshMinutes:0}
 ]}}
 const {fields:f,submit,requests}=phone({initial})
 f.homeSlot0.onclick()
 assert.equal(f.homeRefresh.value,'30')
 assert.equal(f.homeSlot0.dataset.kind,'schedule')
 change(f.homeRefresh,'0')
 f.reset.onclick()
 f.homeSlot0.onclick()
 assert.equal(f.homeRefresh.value,'30')
 f.homeSlot1.onclick()
 assert.equal(f.homeRefresh.value,'0')
 assert.equal(f.homeRefresh.disabled,false)
 change(f.homeRefresh,'180')
 change(f.homeRefresh,'0')
 await submit()
 assert.equal(requests.length,0)
 change(f.homeRefresh,'360')
 f.homePos0.onclick()
 assert.equal(f.homeRefresh.value,'360')
 assert.equal(f.homeSlot0.dataset.kind,'memo')
 f.homeSlot1.onclick()
 assert.equal(f.homeRefresh.value,'30')
 change(f.homeRefresh,'0')
 f.homeSlot2.onclick()
 change(f.homeRefresh,'15')
 await submit()
 assert.deepEqual(payloadJson(decoded(requests[0])),{home:{clock:'large',date:true,widgets:[
  {...widget(0,'memo'),refreshMinutes:360},widget(1,'schedule'),{...widget(2,'list'),refreshMinutes:15}
 ]}})
})

test('Muse refresh requires a question and local widgets never send refresh settings',async()=>{
 const {fields:f,submit,requests}=phone()
 f['add-muse'].onclick()
 assert.equal(f.homeRefresh.disabled,true)
 change(f.homePrompt,'本日の予定')
 assert.equal(f.homeRefresh.disabled,false)
 change(f.homeRefresh,'180')
 change(f.homePrompt,'   ')
 assert.equal(f.homeRefresh.disabled,true)
 assert.equal(f.homeRefresh.value,'0')
 change(f.homePrompt,'今晩の予定')
 assert.equal(f.homeRefresh.value,'0')
 change(f.homeRefresh,'60')
 for(const [i,kind] of [[1,'muse'],[2,'music'],[3,'status']]){
  f['homeSlot'+i].onclick()
  f['add-'+kind].onclick()
  assert.equal(f.homeMuse.hidden,kind!=='muse')
  assert.equal(f.homeRefresh.disabled,true)
  change(f.homeRefresh,'30')
 }
 await submit()
 assert.deepEqual(payloadJson(decoded(requests[0])),{home:{clock:'large',date:true,widgets:[
  {...widget(0,'muse',false,'','今晩の予定'),refreshMinutes:60},widget(1,'muse'),widget(2,'music'),widget(3,'status')
 ]}})
})

test('Resetting home does not change pending edits in other tabs',async()=>{
 const initial={home:{clock:'hidden',date:false,widgets:[widget(1,'list')]}}
 const {fields:f,submit,requests}=phone({initial})
 f['add-status'].onclick()
 f.homeRemove.onclick()
 change(f.volume,'37')
 f.homeDefault.onclick()
 await submit()
 assert.deepEqual(payloadJson(decoded(requests[0])),{volume:37,home:{clock:'large',date:true,widgets:[]}})
 const unchanged=phone({initial})
 unchanged.fields['add-status'].onclick()
 unchanged.fields.homeRemove.onclick()
 change(unchanged.fields.volume,'36')
 await unchanged.submit()
 assert.deepEqual(payloadJson(decoded(unchanged.requests[0])),{volume:36})
})

test('Invalid widget text stays on the phone and valid maximum sizes fit direct transfer',async()=>{
 const {fields:f,submit,requests}=phone()
 f['add-muse'].onclick()
 for(const invalid of ['x'.repeat(21),'x\u202ey','\ud800','a\tb']){
  change(f.homeLabel,invalid)
  await submit()
  assert.equal(requests.length,0)
  assert.match(f.note.textContent,/表示名/)
 }
 change(f.homeLabel,'個人')
 change(f.homePrompt,'あ'.repeat(121))
 await submit()
 assert.equal(requests.length,0)
 assert.match(f.note.textContent,/質問/)
 for(let i=0;i<4;i++){
  if(i){f['homeSlot'+i].onclick();f['add-muse'].onclick()}
  change(f.homeLabel,('質問'+i).padEnd(20,'例'))
  change(f.homePrompt,'あ'.repeat(120))
  change(f.homeRefresh,'360')
 }
 await submit()
 assert.equal(requests.length,1)
 assert.ok(decoded(requests[0]).length<=4096)
 assert.equal(payloadJson(decoded(requests[0])).home.widgets.length,4)
})

function readRenderedQr(f){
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
 return ()=>{
  const code=jsQR(rgba,f.image.width,f.image.height)
  assert.ok(code,'The rendered QR must be readable')
  return payloadJson(code.data)
 }
}

test('Offline home QR stays within the size cap and supports retry without losing edits',async()=>{
 const {fields:f,requests,submit}=phone({protocol:'file:'})
 const readQr=readRenderedQr(f)
 f['add-muse'].onclick()
 change(f.homePrompt,'あ'.repeat(120))
 f.homeSlot2.onclick()
 f['add-schedule'].onclick()
 change(f.homeRefresh,'180')
 change(f.homePrompt,'い'.repeat(120))
 await submit()
 assert.ok(f.result.hidden)
 assert.match(f.note.textContent,/QR に収まりません/)
 assert.equal(f.homePrompt.value,'い'.repeat(120))
 change(f.homePrompt,'')
 await submit()
 assert.equal(f.result.hidden,false)
 assert.deepEqual(readQr(),{home:{clock:'large',date:true,widgets:[
  widget(0,'muse',false,'','あ'.repeat(120)),{...widget(2,'schedule'),refreshMinutes:180}
 ]}})
 assert.equal(requests.length,0)
})

test('Offline QR decodes to only the edited settings and closing clears it',async()=>{
 const {fields:f,requests,submit}=phone({protocol:'file:',initial:{volume:40}})
 const readQr=readRenderedQr(f)
 f.wakeReading.value='ヒマリ'
 f.wakeReading.dispatch('input')
 await submit()
 assert.equal(f.result.hidden,false)
 assert.deepEqual(readQr(),{wakeReading:'ヒマリ'})
 assert.equal(requests.length,0)
 f.close.onclick()
 assert.equal(f.result.hidden,true)
 assert.equal(f.image.width,1)
 assert.equal(f.wakeReading.value,'')
})
