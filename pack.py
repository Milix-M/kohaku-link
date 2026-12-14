from pathlib import Path as P
import zipfile
dest=P('dist')
guide=dest/'Kohaku-Link-1.12.1-Guide.txt'
s=P('guide.txt').read_text()
guide.write_bytes(s.replace('\n','\r\n').encode('utf-8-sig'))
assert guide.read_text(encoding='utf-8-sig')==s
z=dest/'Kohaku-Link-1.12.1.zip'
with zipfile.ZipFile(z,'w',compression=zipfile.ZIP_DEFLATED,compresslevel=9) as f:
 for p in [dest/'Kohaku-Link-1.12.1.exe',guide]:f.write(p,p.name)
with zipfile.ZipFile(z) as f:
 assert f.testzip()==None and f.read('Kohaku-Link-1.12.1.exe')==(dest/'Kohaku-Link-1.12.1.exe').read_bytes()
 print(f.namelist(),z.stat().st_size)
print(guide.read_text()[:140])
