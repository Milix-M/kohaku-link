$('rotation').value=Kohaku.orientation?.()||'auto'
$('rotation').onchange=()=>Kohaku.rotate?.($('rotation').value)
// Some Android WebViews evict the static canvas backing store while another
// activity is foreground. A 2D context restore does not redraw its contents.
function repairLake(){
 const cv=$('vista')
 if(!cv||!scene||document.hidden)return
 const ctx=cv.getContext('2d')
 if(ctx.isContextLost?.())return
 const pixel=ctx.getImageData(5,5,1,1).data
 if(pixel[0]+pixel[1]+pixel[2]<10)lakeScene(scene)
}
$('vista')?.addEventListener('contextrestored',()=>{if(scene)lakeScene(scene)})
addEventListener('echo-resumed',()=>setTimeout(repairLake,350))
document.addEventListener('visibilitychange',()=>{if(!document.hidden)setTimeout(repairLake,450)})
async function rpc(path,options){
 if(window.kohakuLocal)throw Error('単体モードでは接続できません。')
 const key=Kohaku.stage(path,options.body)
 if(!key)throw Error('サーバーと接続し直してください。')
 return fetch('/rpc/'+key,{method:'GET',cache:'no-store',signal:options.signal,redirect:'error'})
}
$('readLine').onclick=()=>{
 if(demo){endDemo();return}
 const text=$('phrase').value.trim()
 if(!/[\p{N}\p{L}]/u.test(text)){homeNote('読み上げる日本語を入力してください。');return}
 $('phrase').blur()
 previewVoice(false,text)
}
$('phrase').onkeydown=e=>{if(e.key==='Enter'&&!e.isComposing)$('readLine').click()}
$('unlink').onclick=()=>{shutAll();Kohaku.leave()}
document.body.classList.add('synthOnly')
let missed=0,checking=false
async function pulse(){
 if(checking||document.hidden)return
 checking=true
 try{
  const res=await rpc('/hello',{body:'{}'})
  if(!res.ok||JSON.parse(await res.text()).version!==1)throw Object.assign(new Error(),{code:res.status})
  if(missed){window.echoLinkUp?.();homeNote('');readKeyState();iroCheck()}
  missed=0
 }catch(err){
  if(++missed>=2){
   if(phase!=='off')kill()
   window.echoLinkDown?.([401,403,409].includes(err.code)?'auth':'offline')
   $('pcBadge').textContent='サーバーに再接続中'
  }
 }finally{checking=false}
}
if(!window.kohakuLocal){
 setInterval(pulse,5000)
 window.addEventListener('online',pulse)
 document.addEventListener('visibilitychange',()=>{if(!document.hidden)pulse()})
}
