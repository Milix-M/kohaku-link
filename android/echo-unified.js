// Standalone Echo unified settings and streamlined menu.
// Re-parents existing controls so all native/web handlers remain intact.
;(()=>{
 if(!window.kohakuLocal)return
 const byId=id=>document.getElementById(id)
 const el=(tag,cls,text)=>{
  const n=document.createElement(tag)
  if(cls)n.className=cls
  if(text!=null)n.textContent=text
  return n
 }
 const row=(labelText,...controls)=>{
  const r=el('div','usRow')
  if(labelText)r.append(el('span','usLabel',labelText))
  const group=el('div','usCtrl')
  for(const c of controls)if(c)group.append(c)
  r.append(group)
  return r
 }
 const toggleRow=(labelText,input)=>{
  const l=el('label','usRow usToggle')
  l.append(el('span','usLabel',labelText))
  if(input)l.append(input)
  return l
 }

 const dialog=document.createElement('dialog')
 dialog.id='unifiedSettings'
 dialog.setAttribute('aria-labelledby','usTitle')
 dialog.innerHTML=`
  <header class="usHead">
   <h2 id="usTitle">設定</h2>
   <nav class="usTabs" role="tablist">
    <button type="button" data-utab="voice" aria-pressed="true">声・会話</button>
    <button type="button" data-utab="room" aria-pressed="false">画面</button>
    <button type="button" data-utab="link" aria-pressed="false">連携</button>
    <button type="button" data-utab="device" aria-pressed="false">端末</button>
   </nav>
   <button type="button" id="usClose" aria-label="閉じる">×</button>
  </header>
  <div class="usBody">
   <section data-upane="voice" class="usGrid"><div class="usCol" id="usVoiceCol"></div><div class="usCol" id="usTalkCol"></div></section>
   <section data-upane="room" class="usGrid" hidden><div class="usCol" id="usLightCol"></div><div class="usCol" id="usRoomCol"></div></section>
   <section data-upane="link" class="usStack" hidden id="usLinkPane"></section>
   <section data-upane="device" class="usGrid" hidden><div class="usCol" id="usSysCol"></div><div class="usCol" id="usInfoCol"></div></section>
  </div>
 `
 document.body.append(dialog)

 // Tab 1: Voice & Conversation
 const voiceCol=byId('usVoiceCol'), talkCol=byId('usTalkCol')
 const voiceSel=byId('homeVoice'), tryBtn=byId('tryIro')
 if(tryBtn){tryBtn.hidden=false;tryBtn.textContent='▶ 試聴'}
 voiceCol.append(
  row('こはくの声',voiceSel,tryBtn),
  byId('epVolume')?.closest('label'),
  row('声の大きさ',byId('epGain')),
  toggleRow('返事を読み上げる',byId('hubSpeak')),
  toggleRow('話す間は音楽を下げる',byId('epDuck')),
  row('お知らせの声',byId('roomVoice')),
  toggleRow('合図音',byId('voiceCues')),
  toggleRow('会話中に画面の縁を表示',byId('voiceEdge'))
 )

 const tuneBtn=byId('openTune')
 if(tuneBtn)tuneBtn.textContent='テスト'
 const testAsr=byId('testAssistant')
 if(testAsr)testAsr.textContent='認識テスト'
 const followBox=el('div','usSub')
 followBox.id='usFollowBox'
 followBox.append(
  row('連続上限',byId('followLimit')),
  row('無言終了',byId('followSilence'))
 )
 const syncFollow=()=>{followBox.hidden=!byId('hubFollow')?.checked}
 byId('hubFollow')?.addEventListener('change',syncFollow)
 syncFollow()
 talkCol.append(
  toggleRow('「ねぇ、こはく」で呼ぶ',byId('hubWake')),
  row('呼びかけ感度',byId('hubAccuracy'),tuneBtn),
  row('会話用マイク',byId('micSwitch')),
  row('聞き取り待ち',byId('listenLimit')),
  toggleRow('返事の後も続けて会話',byId('hubFollow')),
  followBox,
  row('音声認識',testAsr),
  byId('checkReport')
 )

 // Tab 2: Screen & Room
 const lightCol=byId('usLightCol'), roomCol=byId('usRoomCol')
 const autoLightLabel=el('label','usRow usToggle')
 autoLightLabel.append(el('span','usLabel','自動調光'),byId('epLux'),byId('epLight'))
 lightCol.append(
  byId('epBright')?.closest('label'),
  autoLightLabel,
  row('おやすみモード',byId('quietSwitch')),
  row('空の色',byId('light'))
 )
 roomCol.append(
  row('カメラで動きを追う',byId('camSwitch')),
  row('予定を時計下に表示',byId('planSwitch')),
  row('画面の向き',byId('rotation')),
  row('画面をつけたまま',byId('awakeSwitch')),
  byId('echoFeedback'),
  byId('deviceInfo')
 )

 // Tab 3: Integrations (Muse, AI/Weather/SwitchBot, Phone QR)
 const linkPane=byId('usLinkPane')
 const museBtn=el('button','usAction usPrimary','Muse 連携設定')
 museBtn.id='usMuseOpen'
 const museBadge=el('span','usBadge','')
 museBtn.append(museBadge)
 museBtn.onclick=()=>{dialog.close();window.kohakuMuse?.open()}
 const onlineBtn=byId('epOnline')
 if(onlineBtn){
  onlineBtn.classList.add('usAction')
  onlineBtn.textContent='天気・AI・SwitchBot'
 }
 const phoneBtn=el('button','usAction','スマホから設定（QR）')
 phoneBtn.onclick=()=>{dialog.close();byId('phoneSetup')?.click()}
 if(window.kohakuMuse)linkPane.append(museBtn)
 if(onlineBtn)linkPane.append(onlineBtn)
 linkPane.append(phoneBtn)

 // Tab 4: Device & System
 const sysCol=byId('usSysCol'), infoCol=byId('usInfoCol')
 const overlayBtn=byId('epOverlay')
 if(overlayBtn)overlayBtn.classList.add('usAction')
 sysCol.append(
  toggleRow('電源オンで自動起動',byId('epBoot')),
  toggleRow('ほかのアプリでも待受',byId('epBackground')),
  overlayBtn,
  byId('allOff')
 )
 const creditsDetails=byId('credits')?.closest('details')
 infoCol.append(byId('epHealth'),creditsDetails)

 // Tab switching
 let currentTab='voice', refreshTimer=0
 function selectTab(name){
  currentTab=name
  for(const b of dialog.querySelectorAll('[data-utab]'))b.setAttribute('aria-pressed',String(b.dataset.utab===name))
  for(const p of dialog.querySelectorAll('[data-upane]'))p.hidden=p.dataset.upane!==name
  dialog.querySelector('.usBody').scrollTop=0
 }
 for(const b of dialog.querySelectorAll('[data-utab]'))b.onclick=()=>selectTab(b.dataset.utab)

 function openUnified(tab=currentTab){
  if(dialog.open){selectTab(tab);return}
  if(byId('echoFeedback'))byId('echoFeedback').textContent=''
  if(byId('deviceInfo'))byId('deviceInfo').textContent=''
  if(byId('checkReport'))byId('checkReport').textContent=''
  selectTab(tab)
  syncFollow()
  dialog.showModal()
  window.echoRefresh?.()
  clearInterval(refreshTimer)
  refreshTimer=setInterval(()=>window.echoRefresh?.(),2200)
 }
 window.openUnifiedSettings=openUnified
 window.echoPanel=()=>openUnified('device')
 byId('usClose').onclick=()=>dialog.close()
 dialog.addEventListener('close',()=>{
  clearInterval(refreshTimer)
  window.kohakuLocal?.stopPreview?.()
 })

 // Unify entry points
 const dockSettings=byId('devices')
 if(dockSettings){
  dockSettings.lastChild.textContent='設定'
  dockSettings.onclick=()=>openUnified('voice')
 }
 const hubSettings=byId('hubSettings')
 if(hubSettings){
  hubSettings.textContent='設定'
  hubSettings.onclick=()=>openUnified('voice')
 }

 // Streamline menu shortcuts for standalone + Muse: Timer, Muse Call, Photo
 const shortcuts=byId('shortcuts')
 if(shortcuts&&window.kohakuMuse){
  const callBtn=el('button','scMuse')
  callBtn.id='scMuseCall'
  callBtn.innerHTML='<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M3 10v4m4-8v12m5-15v18m5-15v12m4-8v4"/></svg>通話'
  callBtn.onclick=()=>window.kohakuMuse.startCall()
  const photoBtn=el('button','scMuse')
  photoBtn.id='scMusePhoto'
  photoBtn.innerHTML='<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M2 7h5l2-3h6l2 3h5v13H2Z"/><circle cx="12" cy="13" r="4"/></svg>写真'
  photoBtn.onclick=()=>byId('cameraAsk')?.click()
  shortcuts.append(callBtn,photoBtn)
  const syncMuse=detail=>{
   const online=!!detail?.connected
   callBtn.disabled=photoBtn.disabled=!online
   museBadge.textContent=detail?.connected?'接続中':detail?.paired?'接続確認中':'未接続'
  }
  addEventListener('muse-state',e=>syncMuse(e.detail))
  try{syncMuse(JSON.parse(window.KohakuMuse.state()))}catch{}
 }
})()
