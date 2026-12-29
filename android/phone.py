"""Build the self-contained phone form from the vendored QR generator."""
from pathlib import Path
import sys
here=Path(__file__).resolve().parent
out=Path(sys.argv[1]) if len(sys.argv)>1 else here.parent/'dist'/'Kohaku-Link-Phone.html'
out.parent.mkdir(exist_ok=True,parents=True)
form=(here/'phone.html').read_text(encoding='utf-8')
qr=(here/'qr/package/qrcode.js').read_text(encoding='utf-8')
out.write_text(form.replace('/* QR_LIB */',qr),encoding='utf-8')
