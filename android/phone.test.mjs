import test from 'node:test'
import assert from 'node:assert/strict'
import vm from 'node:vm'
import {readFileSync} from 'node:fs'
import {createDecipheriv,randomBytes,webcrypto} from 'node:crypto'
import jsQR from './tests/vendor/jsQR.js'

const read=file=>readFileSync(new URL(file,import.meta.url),'utf8')
const form=read('./phone.html'),qr=read('./qr/package/qrcode.js'),gcm=read('./qr/phone-gcm.js')
const session=randomBytes(32)
function phone({protocol='http:',fragment=session.toString('base64url'),reply=202}={}){
 const events={},requests=[],timers=new Map()
 const fields={}
 for(const [,id,attrs] of form.matchAll(/ id="(\w+)"([^>]*)>/g)){
  fields[id]={hidden:attrs.includes('hidden'),value:'',textContent:'',focus(){}}
 }
 function reset(){
  for(const field of Object.values(fields))field.value=''
  fields.mode.value='local'
 }
 reset()
 const listen=(event,handler)=>events[event]=handler
 const location={protocol,hash:'#'+fragment,pathname:'/test-session'}
 const page={
  document:{getElementById:id=>fields[id],addEventListener:listen},addEventListener:listen,
  HTMLFormElement:{prototype:{reset}},atob,btoa,TextEncoder,AbortController,crypto:webcrypto,location,
  setTimeout(fn,ms){timers.set(ms,fn);return ms},clearTimeout(ms){timers.delete(ms)},
  setInterval(){},clearInterval(){},
  history:{replaceState(_,title,url){assert.equal(url,location.pathname);location.hash=''}},
  async fetch(url,options){requests.push({url,...options});return {status:reply}}
 }
 page.window=page
 const context=vm.createContext(page)
 const template=form.replace('/* QR_LIB */',()=>qr).replace('/* PHONE_CRYPTO */',()=>protocol==='http:'?gcm:'')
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
function local(payload){
 assert.ok(payload.startsWith('KSET1|'))
 return JSON.parse(Buffer.from(payload.slice(6),'base64').toString())
}
test('Phone QR submits one encrypted profile, never sends the fragment, and clears credentials',async()=>{
 const {fields:f,submit,requests,location,timers}=phone()
 assert.equal(location.hash,'')
 assert.equal(f.send.textContent,'こはくに送る')
 f.city.value='岐阜市'
 f.aiKey.value='X'.repeat(300)
 f.switchToken.value='A'.repeat(260);f.switchSecret.value='B'.repeat(180);f.lightId.value='light'
 await Promise.all([submit(),submit()])
 assert.equal(requests.length,1)
 const payload=decoded(requests[0])
 assert.ok(payload.length>1100)
 assert.equal(Buffer.from(requests[0].body).includes(payload),false)
 assert.deepEqual(local(payload),{city:'岐阜市',weatherEnabled:true,aiEnabled:true,aiKey:'X'.repeat(300),
  switchEnabled:true,switchToken:'A'.repeat(260),switchSecret:'B'.repeat(180),lightId:'light'})
 assert.equal(f.profile.hidden,true)
 assert.equal(f.finish.hidden,false)
 assert.match(f.next.textContent,/本体/)
 assert.equal(f.aiKey.value+f.switchToken.value+f.switchSecret.value,'')
 assert.equal(timers.size,0)
 await submit()
 assert.equal(requests.length,1)
})
test('Muse QR opens token entry, submits only the token and clears it',async()=>{
 const {fields:f,requests,submit,location}=phone({fragment:session.toString('base64url')+'.muse'})
 assert.equal(location.hash,'')
 assert.equal(f.mode.value,'muse')
 assert.equal(f.muse.hidden,false)
 assert.ok(f.remote.hidden&&f.local.hidden)
 const token='mgst_'+'A'.repeat(43)
 f.city.value='岐阜市'
 for(const input of ['wrong',token.slice(0,-1),token.slice(0,-1)+'B']){
  f.museToken.value=input
  await submit()
  assert.equal(requests.length,0)
 }
 f.museToken.value=token
 await submit()
 assert.deepEqual(local(decoded(requests[0])),{museToken:token})
 assert.equal(f.museToken.value,'')
 assert.ok(f.fallback.hidden)
 assert.equal(requests.length,1)
})
test('Failed Muse submission does not offer a QR containing the token',async()=>{
 const {fields:f,requests,submit}=phone({reply:400})
 f.mode.value='muse';f.mode.onchange()
 f.museToken.value='mgst_'+'A'.repeat(43)
 await submit()
 assert.equal(requests.length,1)
 assert.ok(f.fallback.hidden)
 f.mode.value='local';f.mode.onchange()
 assert.equal(f.museToken.value,'')
})
test('Invalid input stays on the phone and manual retries use a fresh IV',async()=>{
 const {fields:f,submit,requests}=phone({reply:403})
 f.aiKey.value='short'
 await submit()
 assert.equal(requests.length,0)
 assert.match(f.note.textContent,/API/)
 f.mode.value='lan';f.mode.onchange()
 f.code.value='abcd-efgh-jklm-npqr'
 for(const host of ['127.0.0.1','192.168.1.256','172.32.1.1']){
  f.host.value=host;await submit()
 }
 assert.equal(requests.length,0)
 f.host.value='192.168.1.2'
 await submit()
 assert.equal(f.fallback.hidden,false)
 assert.equal(f.inputs.disabled,false)
 assert.equal(requests.length,1)
 assert.equal(decoded(requests[0]),'KOH1|192.168.1.2|ABCDEFGHJKLMNPQR')
 await submit()
 assert.notDeepEqual(requests[0].body.subarray(0,12),requests[1].body.subarray(0,12))
 f.mode.value='wan';f.mode.onchange()
 f.code.value='X'.repeat(43)
 for(const host of ['http://test.example.com','https://test.example.com:65536','https://test.example.com/path']){
  f.host.value=host;await submit()
 }
 assert.equal(requests.length,2)
 f.host.value='https://test.example.com'
 await submit()
 assert.equal(decoded(requests[2]),'KOH2|https://test.example.com|'+'X'.repeat(43))
})
test('Missing key, expiry and leaving the page invalidate the form',async()=>{
 for(const event of ['missing','expired','pagehide']){
  const {fields:f,submit,requests,timers,events}=phone(event==='missing'?{fragment:''}:{})
  if(event!=='missing'){
   f.aiKey.value='X'.repeat(34)
   if(event==='expired')timers.get(300000)()
   else events.pagehide()
  }
  assert.equal(f.aiKey.value,'')
  assert.equal(f.profile.hidden,true)
  assert.match(f.status.textContent,/QR/)
  f.city.value='岐阜市'
  await submit()
  assert.equal(requests.length,0)
 }
})
test('Offline form still generates a scannable QR without a network request',async()=>{
 const {fields:f,requests,submit}=phone({protocol:'file:'})
 let rgba
 f.image.getContext=()=>{
  const size=f.image.width
  rgba=new Uint8ClampedArray(size*size*4).fill(255)
  return {fillRect(x,y,w,h){
   if(this.fillStyle==='#fff')return
   for(let i=y;i<y+h;i++)for(let j=x;j<x+w;j++)rgba.fill(0,(i*size+j)*4,(i*size+j)*4+3)
  }}
 }
 f.city.value='岐阜市'
 await submit()
 assert.equal(f.result.hidden,false)
 assert.deepEqual(local(jsQR(rgba,f.image.width,f.image.height).data),{city:'岐阜市',weatherEnabled:true})
 assert.equal(requests.length,0)
 f.close.onclick()
 assert.equal(f.image.width,1)
 assert.equal(f.city.value,'')
})
