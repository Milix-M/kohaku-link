// Use a separate derived capability for the backup API. Only the client
// holds the randomly generated 256-bit AES key, represented as 43 characters.
function archiveCodec(){
 const b64=bytes=>{
  let s=''
  for(let i=0;i<bytes.length;i+=16384)s+=String.fromCharCode(...bytes.subarray(i,i+16384))
  return btoa(s)
 }
 function generate(){return b64(crypto.getRandomValues(new Uint8Array(32))).replace(/\+/g,'-').replace(/\//g,'_').slice(0,43)}
 async function open(code){
  if(!/^[A-Za-z0-9_-]{43}$/.test(code))throw Error('43文字の復元キーを入力してください。')
  const raw=Uint8Array.from(atob(code.replace(/-/g,'+').replace(/_/g,'/')+'='),c=>c.charCodeAt(0))
  if(b64(raw).replace(/\+/g,'-').replace(/\//g,'_').slice(0,43)!==code)throw Error('復元キーを確認してください。')
  const key=await crypto.subtle.importKey('raw',raw,'AES-GCM',false,['encrypt','decrypt'])
  const token=Array.from(new Uint8Array(await crypto.subtle.digest('SHA-256',raw)),v=>v.toString(16).padStart(2,'0')).join('')
  const settings=iv=>({name:'AES-GCM',iv,additionalData:new TextEncoder().encode('kohaku-journal-v2')})
  async function seal(text){
   const iv=crypto.getRandomValues(new Uint8Array(12))
   const plain=new TextEncoder().encode(text)
   if(plain.length+28>2097152)throw Error('手帳が保管上限の2MBを超えています。')
   const sealed=new Uint8Array(await crypto.subtle.encrypt(settings(iv),key,plain))
   const result=new Uint8Array(sealed.length+12)
   result.set(iv);result.set(sealed,12)
   return b64(result)
  }
  async function read(text){
   try{
    if(typeof text!=='string'||text.length>2800000)throw Error()
    const blob=Uint8Array.from(atob(text),c=>c.charCodeAt(0))
    const plain=await crypto.subtle.decrypt(settings(blob.subarray(0,12)),key,blob.subarray(12))
    return new TextDecoder('utf-8',{fatal:true}).decode(plain)
   }catch{throw Error('復元キーまたは保管データを確認できませんでした。')}
  }
  return {token,seal,read}
 }
 return {generate,open}
}

function memoryArchive(journal,prefs,apiPost,eraseHistory){
 const codec=archiveCodec()
 async function hash(sealed){
  const digest=await crypto.subtle.digest('SHA-256',Uint8Array.from(atob(sealed),c=>c.charCodeAt(0)))
  return Array.from(new Uint8Array(digest),x=>x.toString(16).padStart(2,'0')).join('')
 }
 const key='kohakuBackup2'
 let current=null,pending=null,busy=false,timer,status=''
 try{current=JSON.parse(prefs[key]||'null')}catch{}
 function persist(next){prefs[key]=JSON.stringify(next);current=next}
 function render(){
  const desc=current?.dirty?'未保存の変更があります。':current?.time?'最終保存　'+new Date(current.time).toLocaleString('ja-JP'):''
  $('archiveStatus').textContent=status||desc||'自動保存はオフです。'
  $('archiveEnable').hidden=!!current&&!current.dirty
  $('archiveEnable').textContent=current?'自動保存を再試行':'自動保存を始める'
  $('archiveRecovery').hidden=!!current
  $('archiveDetach').hidden=$('archiveShow').hidden=$('archiveDelete').hidden=!current
  $('archiveRestore').hidden=!pending
  for(const b of $('archiveOptions').querySelectorAll('button'))b.disabled=busy
 }
 function hide(){
  pending=null;$('archiveCodeBox').hidden=true;$('archiveCode').value=$('restoreCode').value=''
  if(!busy&&!current?.dirty)status=''
  render()
 }
 function show(){
  $('archiveCodeBox').hidden=false
  $('archiveCode').value=current.code
  $('archiveCode').select()
 }
 async function perform(fn){
  if(busy)return
  busy=true;status='保管先を確認中…';render()
  try{await fn()}catch(e){status=e.message||'保存できませんでした。接続を確認してください。'}
  finally{busy=false;render()}
 }
 async function request(op,body){
  const controller=new AbortController()
  const timeout=setTimeout(()=>controller.abort(),18000)
  try{return JSON.parse(await apiPost('archive',{op,...body},controller.signal))}
  catch(e){
   if(e.name==='AbortError')throw Error('保管先が応答しません。再試行してください。')
   if(e instanceof SyntaxError)throw Error('接続先を2.0に更新してください。')
   throw e
  }finally{clearTimeout(timeout)}
 }
 function schedule(){
  if(!current||journal.fault)return
  if(prefs[key]!==JSON.stringify(current)){
   status='別の画面で保存設定が変わりました。開き直してください。';render();return
  }
  current.dirty=true
  try{persist(current)}catch{}
  clearTimeout(timer);timer=setTimeout(upload,850)
 }
 // Resolve a lost acknowledgement only when the remote digest is the
 // exact encrypted payload we just sent. Never accept somebody else's write.
 async function reconcile(box){
  if(!current.uploading)return
  try{
   const result=await request('get',{token:box.token})
   if(result.revision===current.uploading&&await hash(result.sealed)===current.uploading)
    persist({...current,revision:result.revision,uploading:''})
  }catch(e){
   if(e.status!==404||current.revision)throw e
  }
 }
 function upload(){
  if(!current||journal.fault)return
  if(busy){schedule();return}
  return perform(async()=>{
   const snapshot=journal.serialize(),box=await codec.open(current.code)
   await reconcile(box)
   const sealed=await box.seal(snapshot)
   persist({...current,uploading:await hash(sealed)})
   const result=await request('put',{token:box.token,revision:current.revision,sealed})
   if(result.revision!==current.uploading)throw Error('保存結果を確認できませんでした。')
   persist({...current,revision:result.revision,uploading:'',time:Date.now(),dirty:snapshot!==journal.serialize()})
   status=''
   if(current.dirty)schedule()
  })
 }
 $('archiveEnable').onclick=()=>{
  if(journal.fault){status=journal.fault;render();return}
  pending=null
  if(!current){
   try{persist({code:codec.generate(),revision:'',dirty:true});show()}
   catch{status='復元キーを保存できませんでした。';render();return}
  }
  upload()
 }
 $('archiveShow').onclick=()=>{if($('archiveCodeBox').hidden)show();else hide()}
 $('archiveDetach').onclick=()=>{
  if(!confirm('この端末の自動保存を止め、端末から復元キーを消します。保管先にはデータが残ります。復元キーを控えましたか？'))return
  clearTimeout(timer)
  perform(async()=>{persist(null);hide();status='自動保存を停止しました。'})
 }
 $('archiveDelete').onclick=()=>{
  if(!confirm('自動保存を止め、保管先のデータと端末の復元キーを消去しますか？ この端末の手帳は残ります。'))return
  clearTimeout(timer)
  perform(async()=>{
   const box=await codec.open(current.code)
   await reconcile(box)
   if(current.revision)await request('remove',{token:box.token,revision:current.revision})
   persist(null);status='自動保存を解除しました。';hide()
  })
 }
 $('archiveRead').onclick=()=>perform(async()=>{
  pending=null
  const code=$('restoreCode').value.trim(),box=await codec.open(code)
  const result=await request('get',{token:box.token})
  const text=await box.read(result.sealed),parsed=journal.parse(text)
  if(result.revision!==await hash(result.sealed))throw Error('保管データを確認できませんでした。')
  if(!$('diary').open||!$('archiveOptions').open)return
  if($('restoreCode').value.trim()!==code)return
  pending={code,text,revision:result.revision}
  status='記憶 '+parsed.entries.length+' 件。復元するとこの端末の手帳と呼び方が置き換わります。'
 })
 $('archiveRestore').onclick=()=>{
  if(!pending||!confirm('この端末の手帳を置き換えて直近の会話履歴を消し、復元した手帳の自動保存を始めますか？'))return
  try{
   eraseHistory()
   journal.restore(pending.text)
   persist({code:pending.code,revision:pending.revision,dirty:false,time:Date.now()})
   hide();location.reload()
  }catch(e){status=e.message;render()}
 }
 $('archiveOptions').ontoggle=()=>{if(!$('archiveOptions').open)hide()}
 $('restoreCode').oninput=()=>{pending=null;render()}
 if(current?.dirty)schedule()
 render()
 return {render,schedule,hide}
}
