"""Build the self-contained phone form from the vendored QR generator."""
from pathlib import Path
import os,sys
here=Path(__file__).resolve().parent
out=Path(sys.argv[1]) if len(sys.argv)>1 else here.parent/'dist'/'Kohaku-Link-Phone.html'
out.parent.mkdir(exist_ok=True,parents=True)
form=(here/'phone.html').read_text(encoding='utf-8')
qr=(here/'qr/package/qrcode.js').read_text(encoding='utf-8')
form=form.replace('/* QR_LIB */',qr)
out.write_text(form,encoding='utf-8')
if len(sys.argv)==1:
 # The offline file cannot connect to anything. Only the app serves this variant.
 license=(here/'qr/noble-ciphers-LICENSE.txt').read_text(encoding='utf-8')
 crypto=(here/'qr/phone-gcm.js').read_text(encoding='utf-8')
 assert form.count('/* PHONE_CRYPTO */')==1 and form.count("connect-src 'none'")==1
 page=form.replace('/* PHONE_CRYPTO */','/*\n'+license+'*/\n'+crypto).replace("connect-src 'none'","connect-src 'self'")
 if os.environ.get('KOHAKU_MUSE')=='1':
  page=page.replace('<!-- MUSE_OPTION -->','<option value="muse">Muse と接続</option>')
 (here/'assets/phone.html').write_text(page,encoding='utf-8')
 setup=(here/'phone-setup.js').read_text(encoding='utf-8')
 (here/'assets/phone-setup.js').write_text('(()=>{\n'+qr+'\n;'+setup+'\n})();\n',encoding='utf-8')
