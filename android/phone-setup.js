// Shared by the start page and the room. phone.py wraps this with the bundled QR generator.
const openPhone=document.getElementById('phoneSetup')
const panel=document.createElement('dialog')
panel.id='phonePanel'
panel.setAttribute('aria-labelledby','phoneTitle')
panel.innerHTML=`
<style>
#phonePanel{box-sizing:border-box;width:min(636px,94vw);max-height:94dvh;border:1px solid #ffffff40;border-radius:24px;padding:0;background:#252340;color:#fff7fc;box-shadow:0 22px 80px #05031766;font:16px/1.6 system-ui,sans-serif;text-align:left;overflow:auto}
#phonePanel::backdrop{background:#090920b8}
#phonePanel [hidden]{display:none!important}
#phonePanel .phoneContent{display:flex;gap:28px;align-items:center;justify-content:center;padding:26px}
#phonePanel canvas{display:block;flex:none;width:min(44vw,70dvh,264px);aspect-ratio:1;border-radius:12px;image-rendering:pixelated;background:white}
#phonePanel .phoneCopy{flex:1;min-width:0}
#phonePanel h2{color:inherit;font-size:22px;line-height:1.5;margin:0}
#phonePanel p{margin:12px 0 18px;font-size:15px;color:#e6e0f2;white-space:pre-line;overflow-wrap:anywhere}
#phonePanel p:empty{display:none}
#phonePanel time{display:block;color:#ffd9b3;font-size:16px;font-variant-numeric:tabular-nums;margin:0 0 18px}
#phonePanel .phoneActions{display:flex;gap:10px;margin-top:18px}
#phonePanel button{width:auto;flex:1;min-height:46px;padding:9px 12px;cursor:pointer;color:inherit;font-size:16px;font-weight:600;text-decoration:none;border:1px solid #ffffff3d;background:#ffffff0c;border-radius:14px;white-space:nowrap}
#phonePanel #phoneOK{background:linear-gradient(120deg,#ffe5bd,#ffc6dd);color:#382742;border:none}
#phonePanel:not(:has(canvas:not([hidden]))){width:min(460px,94vw)}
#phonePanel label{display:flex;align-items:center;gap:10px;font-size:15px;color:inherit}
#phonePanel input{width:20px;height:20px;accent-color:#ffc5d5;margin:0}
@media(max-width:555px) and (orientation:portrait){
 #phonePanel .phoneContent{flex-direction:column;gap:16px;padding:20px}
 #phonePanel .phoneCopy{width:100%}
 #phonePanel canvas{width:min(72vw,42dvh,280px)}
 #phonePanel p{margin:6px 0 10px}
}
@media(max-height:364px){
 #phonePanel .phoneContent{padding:12px;gap:14px}
 #phonePanel h2{font-size:18px}
 #phonePanel p{font-size:14px;margin:5px 0}
 #phonePanel .phoneActions{margin-top:8px}
}
</style>
<div class="phoneContent">
 <canvas hidden id="phoneQR" aria-label="スマホ設定用の QR コード"></canvas>
 <div class="phoneCopy">
  <h2 id="phoneTitle"></h2>
  <p id="phoneText" role="status"></p>
  <time id="phoneTime" hidden></time>
  <label hidden id="phoneRemember"><input type="checkbox">接続情報をこの端末に保存</label>
  <div class="phoneActions"><button id="phoneClose">閉じる</button><button hidden id="phoneOK"></button></div>
 </div>
</div>`
document.body.append(panel)
const find=id=>panel.querySelector('#phone'+id)
const code=find('QR'),title=find('Title'),copy=find('Text'),count=find('Time')
const ok=find('OK'),cancel=find('Close'),remember=find('Remember'),keep=remember.firstElementChild
let timer,saving=false,museSetup=false
function reset(){
 clearInterval(timer)
 code.hidden=count.hidden=ok.hidden=remember.hidden=true
 code.width=1
 copy.textContent=count.textContent=''
 keep.checked=false
 cancel.hidden=saving=false
 cancel.textContent='閉じる'
}
function closePhone(){
 if(!panel.open)return
 reset()
 panel.close()
 PhoneLink.cancel()
}
function showCode(url){
 const qr=qrcode(0,'M')
 qr.addData(url);qr.make()
 const n=qr.getModuleCount(),size=(n+8)*6
 code.width=code.height=size
 const g=code.getContext('2d')
 g.fillStyle='#fff';g.fillRect(0,0,size,size);g.fillStyle='#111'
 for(let y=0;y<n;y++)for(let x=0;x<n;x++)if(qr.isDark(y,x))g.fillRect((x+4)*6,(y+4)*6,6,6)
 code.hidden=count.hidden=false
 const deadline=Date.now()+300000
 function tick(){
  const s=Math.max(0,Math.ceil((deadline-Date.now())/1000))
  count.textContent='残り '+Math.floor(s/60)+':'+String(s%60).padStart(2,'0')
 }
 tick();timer=setInterval(tick,500)
}
function start(){
 if(!panel.open)panel.showModal()
 reset()
 title.textContent='スマホ設定'
 copy.textContent='QR を準備中…'
 PhoneLink.open()
}
window.phoneState=(state,text)=>{
 if(!panel.open)return
 reset()
 switch(state){
  case 'hide': closePhone();return
  case 'qr':
   title.textContent='スマホで読み取る'
   copy.textContent='こはくと同じ自宅の Wi-Fi に接続し、スマホのカメラをかざしてください。'
   try{showCode(text+(museSetup?'.muse':''))}catch{
    PhoneLink.cancel()
    window.phoneState('error','QR を表示できませんでした。')
   }
   break
  case 'error':
   title.textContent='スマホ設定';copy.textContent=text
   ok.hidden=false;ok.textContent='再試行';ok.onclick=start
   break
  case 'local':case 'wan':case 'lan':
   title.textContent=state==='local'?'この設定を保存しますか？':'接続先を変更しますか？'
   copy.textContent=text
   remember.hidden=state!=='wan'
   cancel.textContent='やめる'
   ok.hidden=false;ok.textContent=state==='local'?'保存する':'接続する'
   ok.onclick=()=>{
    saving=true;ok.hidden=cancel.hidden=true
    title.textContent=state==='local'?'保存中…':'接続中…'
    PhoneLink.approve(keep.checked)
   }
   cancel.focus({preventScroll:true})
   break
  case 'muse':
   closePhone();window.kohakuMuse?.open();return
  case 'saved':
   title.textContent='設定を保存しました'
   window.echoOnline?.reload()
   timer=setTimeout(closePhone,1600)
   break
 }
}
cancel.onclick=closePhone
panel.oncancel=e=>{e.preventDefault();if(!saving)closePhone()}
addEventListener('pagehide',closePhone)
document.addEventListener('visibilitychange',()=>{if(document.hidden)closePhone()})
function launch(muse){
 if(panel.open||window.beforePhoneSetup?.()===false)return
 museSetup=muse
 start()
}
openPhone.onclick=()=>launch(false)
window.openMusePhone=()=>launch(true)
