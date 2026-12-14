"""Run after release.sh with Playwright and Chromium. No OpenAI or device access."""
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

from playwright.sync_api import sync_playwright

ROOT = Path(__file__).resolve().parents[1]
URL = 'http://127.0.0.1:18758/'


def exercise(browser, mobile):
    page = browser.new_page(viewport=dict(width=390 if mobile else 960, height=815 if mobile else 480),
                            is_mobile=mobile, has_touch=mobile, timezone_id='Asia/Tokyo')
    page.set_default_timeout(15000)
    errors, asks, archives = [], [], []
    page.on('pageerror', lambda error: errors.append(str(error)))
    page.on('dialog', lambda dialog: dialog.accept())
    if mobile:
        # Reproduce the body transfer through the WebView bridge in memory.
        page.add_init_script("""{
          const sent=new Map(), native=window.fetch
          window.Kohaku={stage:(path,body)=>{sent.set(path,body);return path.slice(1)},orientation:()=>'auto'}
          window.fetch=(url,options)=>url.startsWith('/rpc/') ?
            native(url.slice(4),{method:'POST',headers:{'Content-Type':'application/json'},body:sent.get(url.slice(4))}) :
            native(url,options)
        }""")
    page.add_init_script("""{
      const D=Date
      let diff=+new D(2026,11,15,14)-D.now()
      window.advance=ms=>{diff+=ms}
      window.Date=class extends D {
        constructor(...a){ if(a.length)super(...a);else super(D.now()+diff) }
        static now(){return D.now()+diff}
      }
      localStorage.hubCloud='yes';localStorage.hubSpeak='no';localStorage.weatherMode='off'
      if(!localStorage.kohakuAssistant1) localStorage.kohakuAssistant1=JSON.stringify({facts:['散歩が好き'],todos:['苗を買う']})
    }""")

    def route(request):
        url = request.request.url
        if not url.startswith(URL):
            request.abort()
            return
        path = url[len(URL):]
        if not path and mobile:
            request.fulfill(body=(ROOT/'android/assets/room.html').read_bytes(), content_type='text/html; charset=utf-8')
        elif path == 'ask':
            asks.append(request.request.post_data_json)
            request.fulfill(json=dict(reply='ここまで頑張ったね。', action='none', memory='発表会に向けて練習', kind='目標',
                                      basis='要確認', quote='練習', topic='音楽', mood='穏やか'))
        elif path == 'archive':
            archives.append(request.request.post_data_json)
            request.continue_()
        elif path in ('', 'alive'):
            request.continue_()
        else:
            request.fulfill(body={'key/status':'saved','iro/state':'{"State":"ready"}','register':'a'*48}.get(path,''),
                            content_type='text/plain')
    page.route('**/*',route)
    click, wait, evaluate = page.click, page.wait_for_function, page.evaluate

    def send(line, phrase):
        if not page.is_visible('#resident'):
            click('#writeHome')
        page.fill('#hubText',line)
        click('#hubSend')
        wait("t=>!voiceHome.classList.contains('working')&&subtitle.innerText.includes(t)",arg=phrase)

    def settings():
        click('#moodButton')
        click('[data-section=prefs]')

    page.goto(URL)
    wait('!!window.kohakuModel && !storyHome.hidden')
    evaluate('kohakuApp.stop()')
    assert '散歩' not in page.inner_text('#voiceHome')
    click('#writeHome')
    settings()
    page.fill('#myName','ナツ')
    page.check('#autoDiary')
    assert page.input_value('#myName')=='ナツ'
    click('#saveProfile')
    click('#closeDiary')
    send('ギターの目標は好きな曲を弾く','覚えた')
    send('ギターの次の一歩はサビを練習','そこから')
    send('そろそろ練習しようかな','頑張った')
    assert asks[-1]['learn'] and 'ナツ' in asks[-1]['facts'] and 'サビ' in asks[-1]['facts']
    assert '苗を買う' not in asks[-1]['facts']
    click('#lessTools')
    wait("storyText.innerText.includes('確認')")
    click('#storyHome')
    assert page.input_value('#filterMemo')=='確認待ち'
    assert '発表会' in page.inner_text('#memories')
    click('#memories button:text("採用する")')
    page.select_option('#filterMemo','すべて')
    page.fill('#searchMemo','発表会')
    click('#memories button:text("編集")')
    page.fill('#memoText','リサイタルに向けて練習')
    click('#saveMemo')
    page.fill('#searchMemo','リサイタル')
    click('#memories button:text("大切")')
    assert '★' in page.inner_text('#memories')
    click('#memories button:text("完了")')
    assert '完了' in page.inner_text('#memories')
    click('#closeDiary')
    page.reload()
    wait('!!window.kohakuModel && !storyHome.hidden')
    evaluate('kohakuApp.stop()')
    print('after reload',page.inner_text('#greeting'),page.inner_text('#storyHome'))
    assert 'ナツ' in page.inner_text('#greeting') and 'サビ' not in page.inner_text('#storyHome')
    send('前回の続きは？','サビ')
    send('ギターの振り返り','好きな曲')
    send('なんで知ってるの？','参照')
    assert len(asks)==1
    click('#moodButton')
    click('[data-section=review]')
    click('#weekDays button[aria-current=date]')
    assert 'サビ' in page.inner_text('#dayNotes') and 'リサイタル' not in page.inner_text('#dayNotes')
    assert page.evaluate('diary.scrollWidth<=diary.clientWidth')
    click('#closeDiary')
    send('手帳のことどう思う？','頑張った')
    assert 'リサイタル' not in asks[-1]['facts']
    assert not evaluate('callMemory()')
    settings()
    page.check('#memoryPaused')
    click('#closeDiary')
    send('少し話したいな','頑張った')
    wait("!voiceHome.classList.contains('working')")
    assert len(asks)==3 and not asks[-1]['facts'] and not asks[-1]['learn']
    assert '少し話したい' not in evaluate('localStorage.kohakuAssistant2')
    settings()
    page.uncheck('#memoryPaused')
    click('#personalSources summary')
    page.check('#useLive')
    assert 'ナツ' in evaluate('callMemory()')
    page.uncheck('#useLive')
    assert not evaluate('callMemory()')
    click('#personalSources summary')
    click('#archiveOptions summary')
    click('#archiveEnable')
    wait("archiveStatus.innerText.includes('最終保存')")
    code = page.input_value('#archiveCode')
    assert len(code)==43 and archives[-1]['op']=='put'
    assert all(part not in json.dumps(archives,ensure_ascii=False) for part in (code,'ギター','ナツ'))
    click('#archiveDetach')
    assert page.is_hidden('#archiveCodeBox') and page.is_visible('#archiveRecovery')
    click('#prefs details:last-of-type summary')
    click('#wipeDay')
    assert not evaluate('JSON.parse(localStorage.kohakuJournal2).entries.length')
    page.fill('#restoreCode',code)
    click('#archiveRead')
    page.wait_for_selector('#archiveRestore')
    with page.expect_navigation():
        click('#archiveRestore')
    wait("!!window.kohakuModel && greeting.innerText.includes('ナツ')")
    send('ギターの続きは？','サビ')
    page.fill('#hubText','散歩のことを忘れて')
    click('#hubSend')
    page.wait_for_selector('#proposal')
    assert '散歩' in page.inner_text('#proposalText')
    click('#proposalAdd')
    assert '散歩' not in evaluate('localStorage.kohakuJournal2')
    settings()
    if not page.is_visible('#archiveDelete'):
        click('#archiveOptions summary')
    click('#archiveDelete')
    page.wait_for_selector('#archiveRecovery')
    assert archives[-1]['op']=='remove'
    assert '散歩が好き' in evaluate('localStorage.kohakuAssistant1')
    click('#presenceDetails summary')
    page.select_option('#daily','1')
    page.check('#offerThread')
    click('#closeDiary')
    # Advance into tomorrow without hardware events. Then simulate a return.
    page.wait_for_timeout(200)
    evaluate("if(inputDevices.cam.stream)device('cam')")
    wait("!inputDevices.cam.stream && !inputDevices.cam.pending")
    evaluate('advance(24*3600*1000);subtitle.hidden=true')
    page.wait_for_timeout(750)
    assert evaluate('subtitle.hidden'),page.inner_text('#subtitle')
    evaluate('hubMotion(0.3)')
    wait("!subtitle.hidden&&subtitle.innerText.includes('昨日、続き')")
    assert 'サビ' not in page.inner_text('#subtitle')
    send('うん','サビ')
    assert len(asks)==3
    evaluate('advance(24*3600*1000);subtitle.hidden=true;hubMotion(0.3)')
    page.wait_for_timeout(750)
    assert evaluate('subtitle.hidden'),page.inner_text('#subtitle')
    assert not errors,errors
    print('mobile' if mobile else 'desktop','memory, permissions, reload, encrypted backup, wipe, restore, delete PASS')
    page.close()


with tempfile.TemporaryDirectory() as temp:
    server=subprocess.Popen([str(ROOT/'check-server')],cwd=ROOT,env={**os.environ,'XDG_CONFIG_HOME':temp},
                            stdout=subprocess.PIPE,text=True)
    try:
        assert server.stdout.readline().strip()==URL.rstrip('/') and server.poll() is None
        with sync_playwright() as pw:
            chromium=pw.chromium.launch(executable_path=shutil.which('chromium'),
                args=['--use-fake-device-for-media-stream','--use-fake-ui-for-media-stream','--enable-unsafe-swiftshader'])
            for mobile in (False,True):
                exercise(chromium,mobile)
            chromium.close()
        assert not list(Path(temp).rglob('*.bin'))
    finally:
        server.terminate()
        server.wait()
