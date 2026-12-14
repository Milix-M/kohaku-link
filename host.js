;(()=>{
const dialog=$('linkPanel')
let active=false,poll,shown='',busy=false
async function link(action){
 if(busy)return
 busy=true
 $('linkStart').disabled=true;$('allowCalls').disabled=true;$('linkAddress').disabled=true
 $('linkError').textContent=''
 try{
 const res=await fetch('/link',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({action,ip:$('linkAddress').value.trim(),calls:$('allowCalls').checked})})
 if(!res.ok)throw Error(res.status===412?'PC で API キーを保存してください。':'接続先の IP とポート 18759 を確認してください。')
 const data=await res.json()
 if(data.on&&!active){
  shutAll();stop();active=true;document.body.classList.add('hosting')
  poll=setInterval(()=>link('status'),3000)
 }
 if(data.on){
  window.kohakuApp?.stop()
  if(!dialog.open)dialog.showModal()
  $('linkClose').hidden=true
  $('linkWait').hidden=data.paired;$('linkDone').hidden=!data.paired
  $('linkStatus').textContent=(data.connected?'接続中':data.paired?'再接続待ち':'接続待ち')+'　·　'+(data.calls?'通話と音声合成':'音声合成のみ')
  if(data.code&&shown!==data.code){
   shown=data.code
   const qr=qrcode(0,'M')
   qr.addData('KOH1|'+data.ip+'|'+data.code);qr.make()
   $('linkQR').innerHTML=qr.createSvgTag({cellSize:5,margin:20,scalable:true})
   $('linkIP').textContent=data.ip
   $('linkCode').textContent=data.code.match(/.{4}/g).join(' ')
  }
  if(data.paired){$('linkQR').replaceChildren();$('linkCode').textContent='';shown=''}
 }else if(active||action==='stop'){
  clearInterval(poll);active=false;shown=''
  $('linkQR').replaceChildren();$('linkCode').textContent=''
  document.body.classList.remove('hosting')
  dialog.close();window.kohakuApp?.start()
  $('linkClose').hidden=false;roomLine('共有を停止しました。カメラとマイクは「お部屋の設定」からオンにできます。',4200)
 }else{
  $('allowCalls').disabled=!data.saved;$('allowCalls').checked=false
  $('linkKeyInfo').textContent=data.saved?'通話中は OpenAI の API 料金がかかります。':'通話には、先に PC の画面で API キーを保存してください。'
  $('lanIPs').replaceChildren(...data.networks.map(ip=>new Option(ip,ip)))
  $('linkAddress').value=data.networks[0]||''
  if(!data.networks.length)$('linkError').textContent='Wi-Fi のプロパティにある IPv4 アドレスを入力してください。'
 }
 $('linkSetup').hidden=data.on;$('linkActive').hidden=!data.on
 }catch(e){if(dialog.open)$('linkError').textContent=e.message||'PC に接続できません。'}
 finally{busy=false;$('linkStart').disabled=false;$('linkAddress').disabled=false}
}
dialog.oncancel=e=>{if(active||busy)e.preventDefault()}
$('androidLink').onclick=()=>{if(window.voiceArmed){roomLine('通話と待機を終了してから接続してください。');return}dialog.showModal();link('status')}
$('linkStart').onclick=()=>link('start')
$('linkStop').onclick=()=>link('stop')
$('linkClose').onclick=()=>{if(!busy&&!active)dialog.close()}
link('status')
})()
