$('rotation').value=Kohaku.orientation?.()||'auto'
$('rotation').onchange=()=>Kohaku.rotate?.($('rotation').value)
async function rpc(path,options){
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
  await apiPost('hello',{})
  if(missed){homeNote('');readKeyState();iroCheck()}
  missed=0
 }catch{
  if(++missed>=2){
   if(phase!=='off')kill()
   homeNote('サーバーとの接続が切れました。起動状態を確認し、接続をやり直してください。')
   $('pcBadge').textContent='サーバーに再接続中'
  }
 }finally{checking=false}
}
setInterval(pulse,5000)
document.addEventListener('visibilitychange',()=>{if(!document.hidden)pulse()})
