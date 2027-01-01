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
 static double runDetector(short[] pcm) {
  detector.reset();
  double score=Double.NEGATIVE_INFINITY;
  short[] frame=new short[320];
  for(int i=0;i+320<=pcm.length;i+=320){
   System.arraycopy(pcm,i,frame,0,320);
   score=Math.max(score,detector.feed(frame));
  }
  return score;
 }
 static void check(short[] pcm,double expected,String name) {
  double score=runDetector(pcm);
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
  if(name.equals("quickb")){
   // Insert silence into the existing gap after the 17-frame prefix.
   int cut=4800+20*320;
   for(int extra:new int[]{29,40}){
    short[] spaced=new short[pcm.length+extra*320];
    System.arraycopy(pcm,0,spaced,0,cut);
    System.arraycopy(pcm,cut,spaced,cut+extra*320,pcm.length-cut);
    double spacedScore=runDetector(spaced);
    System.out.println("pause "+extra+" "+spacedScore);
    if((spacedScore>=1)!=(extra==29))throw new AssertionError("prefix gap "+extra);
   }
  }
  boolean positive=score>=1;
  short[] far=pcm.clone();
  for(int i=0;i<far.length;i++)far[i]=(short)(far[i]*.025);
  if((runDetector(far)>=1)!=positive)throw new AssertionError("quiet "+name);
  // Continuous noise at startup used to leave the detector stuck in a long utterance.
  short[] fan=new short[96000+pcm.length];
  java.util.Random random=new java.util.Random(77);
  for(int i=0;i<fan.length;i++)fan[i]=(short)(random.nextGaussian()*260);
  if(runDetector(fan)>=1)throw new AssertionError("fan alone");
  for(int i=0;i<pcm.length;i++)fan[96000+i]+=pcm[i];
  double recovered=runDetector(fan);
  System.out.println("after fan "+name+" "+recovered);
  if((recovered>=1)!=positive)throw new AssertionError("after fan "+name);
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
