"""Check the Android background detector against the foreground 16 kHz fixtures.
Run with Python 3 and a JDK on PATH. No Android device or microphone needed.
"""
import json
from pathlib import Path
from subprocess import run
from tempfile import TemporaryDirectory

android = Path(__file__).resolve().parent
root = android.parent
layers = json.loads((root / 'wake-weights.json').read_text())
model = []
for i, (scale, bias, encoded) in enumerate(layers):
    model.append(f'bias[{i}]=new double[]{{{",".join(map(str,bias))}}};')
    model.append(f'weights[{i}]=weights({scale},"{encoded}");')

code = """
package jp.kohaku.roomlink;
import java.nio.file.*;
import java.util.Base64;
final class WakeCheck {
 static float[] weights(double scale,String encoded) {
  byte[] raw=Base64.getDecoder().decode(encoded);
  float[] values=new float[raw.length];
  for(int i=0;i<raw.length;i++)values[i]=(float)(raw[i]*scale);
  return values;
 }
 static WakeDetector detector;
 static void check(short[] pcm,double expected,String name) {
  detector.reset();
  double score=Double.NEGATIVE_INFINITY;
  short[] frame=new short[320];
  for(int i=0;i+320<=pcm.length;i+=320){
   System.arraycopy(pcm,i,frame,0,320);
   score=Math.max(score,detector.feed(frame));
  }
  System.out.println(name+" "+score);
  if(score!=expected&&!(Math.abs(score-expected)<1e-4))throw new AssertionError(name);
 }
 static void check(String name,double score)throws Exception{
  byte[] ulaw=Files.readAllBytes(Paths.get("tests/wake/"+name+".ulaw"));
  short[] pcm=new short[ulaw.length+17600];
  for(int i=0;i<ulaw.length;i++){
   int b=255-(ulaw[i]&255),v=(((b&15)*8+132)<<((b>>4)&7))-132;
   pcm[i+4800]=(short)((b&128)!=0?-v:v);
  }
  check(pcm,score,name);
 }
 public static void main(String[] args)throws Exception{
  double[][] bias=new double[4][];
  float[][] weights=new float[4][];
  /*MODEL*/
  detector=new WakeDetector(bias,weights);
  // Full classifier scores produced by wake.js with wake.test.js padding.
  check("wakea",10.11626736);
  check("quickb",6.52489578);
  check("otherb",-8.57540787);
  check("shorta",-6.56835561);
  check(new short[16000],Double.NEGATIVE_INFINITY,"silence");
  short[] longTone=new short[80000];
  for(int i=0;i<60000;i++)longTone[i]=3200;
  check(longTone,Double.NEGATIVE_INFINITY,"long");
 }
}
""".replace('/*MODEL*/', '\n'.join(model))

with TemporaryDirectory() as folder:
    source = Path(folder) / 'WakeCheck.java'
    source.write_text(code)
    run(['javac', '-encoding', 'UTF-8', '-d', folder,
         str(android / 'src' / 'WakeDetector.java'), str(source)], check=True)
    run(['java', '-cp', folder, 'jp.kohaku.roomlink.WakeCheck'], cwd=root, check=True)
