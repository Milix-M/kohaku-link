package jp.kohaku.roomlink;

import android.content.res.AssetManager;
import android.util.Base64;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;

// One utterance at a time. JS bridge calls arrive off the UI thread, while the
// activity changes modes on the UI thread. A busy/missing backend uses Wasm.
final class LocalSpeech {
 private static final int MAX_BYTES=16000*8*2;
 private static native byte[] recognize(AssetManager assets,byte[] pcm);
 private static final class Native {
  static final boolean available=load();
  private static boolean load(){
   // This optional armeabi-v7a build uses ARMv8 AArch32 instructions.
   if(!"cronos".equals(android.os.Build.DEVICE))return false;
   try{System.loadLibrary("kohaku_asr");return true;}
   catch(UnsatisfiedLinkError|SecurityException unavailable){return false;}
  }
 }
 private final Main activity;
 private boolean enabled,busy;
 private int pending;

 LocalSpeech(Main activity){this.activity=activity;}

 synchronized void enable(boolean active){
  enabled=active;
  if(!active)pending=0;
 }
 synchronized void cancel(int id){
  if(pending==id)pending=0;
 }
 synchronized boolean start(int id,String pcm){
  if(!enabled||busy||id<=0||pcm==null||pcm.isEmpty()||pcm.length()>4*((MAX_BYTES+2)/3)
     ||pcm.length()%4!=0||!Native.available)return false;
  pending=id;
  busy=true;
  new Thread(()->{
   String text=decode(pcm);
   activity.runOnUiThread(()->finish(id,text));
  },"Kohaku-ASR").start();
  return true;
 }

 private String decode(String pcm){
  try{
   byte[] samples=Base64.decode(pcm,Base64.NO_WRAP);
   if(samples.length==0||samples.length>MAX_BYTES||samples.length%2!=0)return null;
   byte[] result=recognize(activity.getAssets(),samples);
   return result==null?null:new String(result,StandardCharsets.UTF_8);
  }catch(RuntimeException|UnsatisfiedLinkError error){return null;}
 }
 private void finish(int id,String text){
  synchronized(this){
   // Keep the slot busy even on cancellation until native code returns. A
   // reloaded document may reuse the same JS request numbers.
   busy=false;
   if(pending!=id||!enabled)return;
   pending=0;
  }
  if(!activity.standalone||!activity.foreground||activity.isFinishing()||activity.isDestroyed()
     ||!(Main.BASE+"room").equals(activity.view.getUrl()))return;
  String value=text==null?"null":JSONObject.quote(text);
  activity.view.evaluateJavascript("window.kohakuLocal?.nativeResult("+id+","+value+")",null);
 }
}
