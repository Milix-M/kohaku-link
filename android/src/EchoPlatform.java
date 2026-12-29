package jp.kohaku.roomlink;

import android.Manifest;
import android.app.ActivityManager;
import android.content.*;
import android.content.pm.PackageManager;
import android.hardware.*;
import android.media.*;
import android.net.*;
import android.os.*;
import android.provider.Settings;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import org.json.JSONObject;
import java.io.*;
import java.util.Calendar;
import java.util.concurrent.*;
import javax.net.ssl.HttpsURLConnection;

/** Native operations available only to the packaged Android UI. */
final class EchoPlatform implements SensorEventListener {
 private final Main a;
 private final Handler ui=new Handler(Looper.getMainLooper());
 private final EchoOnline online;
 private final ExecutorService worker=Executors.newSingleThreadExecutor();
 private final long started=SystemClock.elapsedRealtime();
 private SharedPreferences prefs;
 private SensorManager sensors;
 private Sensor light;
 private AudioManager audio;
 private AudioFocusRequest focus;
 private boolean ducked,subscribed,applying;
 private volatile boolean room,active,closed;
 private volatile LinkClient suspended;
 private volatile long recovered;
 private volatile int lux=-1;
 private volatile float override=-1;
 private int lastBand=-1,nextBand=-1,delayedBrightness=-1;
 private long deadline=0;
 private boolean grantedScreen;
 private int retryDelay;
 private boolean probing,blocked;

 EchoPlatform(Main activity){a=activity;online=new EchoOnline(activity);}
 boolean recovering(){return suspended!=null;}
 void navigating(){room=false;unduck();watchLight();online.ready(false);}
 void create(){
  prefs=a.getSharedPreferences("echo_display",Context.MODE_PRIVATE);
  audio=a.getSystemService(AudioManager.class);
  sensors=a.getSystemService(SensorManager.class);
  if(sensors!=null)light=sensors.getDefaultSensor(Sensor.TYPE_LIGHT);
  focus=new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
    .setAudioAttributes(new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT)
      .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
    .setOnAudioFocusChangeListener(change->{if(change==AudioManager.AUDIOFOCUS_LOSS)ducked=false;},ui)
    .setAcceptsDelayedFocusGain(false).build();
  a.view.addJavascriptInterface(new Bridge(),"EchoDevice");
  online.create();
 }
 void ready(boolean isRoom){
  room=isRoom;
  if(!room){discard();cancelBrightness();unduck();}
  watchLight();
  online.ready(room);
  if(active&&room&&suspended!=null){scheduleProbe(1200);notifyPage("echo-link-state","offline");}
 }
 void resume(){
  active=true;
  online.resume();
  watchLight();
  if(grantedScreen){
   int value=delayedBrightness;
   boolean valid=room&&SystemClock.elapsedRealtime()<=deadline;
   cancelBrightness();
   if(valid&&value>=0)
    notifyPage("echo-setting-result",Settings.System.canWrite(a)?writeBrightness(value):"許可されなかったので明るさは変えませんでした。");
  }
  notifyPage("echo-resumed","");
  if(suspended!=null&&room)scheduleProbe(1000);
 }
 void pause(){
  active=false;
  online.pause();unduck();watchLight();ui.removeCallbacks(probe);
 }
 void destroy(){
  closed=true;active=room=false;
  unduck();watchLight();discard();online.destroy();worker.shutdownNow();
  ui.removeCallbacksAndMessages(null);
 }
 private void notifyPage(String event,String message){
  if(closed)return;
  a.view.evaluateJavascript("window.dispatchEvent(new CustomEvent("+JSONObject.quote(event)+",{detail:"+JSONObject.quote(message)+"}))",null);
 }
 private void unduck(){
  if(!ducked)return;
  ducked=false;
  try{audio.abandonAudioFocusRequest(focus);}catch(RuntimeException ignored){}
 }
 private void duck(boolean on){
  if(!on||!active||!room||!prefs.getBoolean("duck",true)){unduck();return;}
  if(ducked)return;
  try{ducked=audio.requestAudioFocus(focus)==AudioManager.AUDIOFOCUS_REQUEST_GRANTED;}
  catch(RuntimeException ignored){}
 }
 private void cancelBrightness(){grantedScreen=false;deadline=0;delayedBrightness=-1;}
 private void brightness(int pct){
  if(!active||!room||pct<0||pct>100||grantedScreen)return;
  if(Settings.System.canWrite(a)){notifyPage("echo-setting-result",writeBrightness(pct));return;}
  Intent settings=new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS,Uri.fromParts("package",a.getPackageName(),null));
  delayedBrightness=pct;grantedScreen=true;deadline=SystemClock.elapsedRealtime()+120000;
  try{a.startActivity(settings);}
  catch(RuntimeException e){cancelBrightness();notifyPage("echo-setting-result","設定画面を開けませんでした。");}
 }
 private String writeBrightness(int pct){
  ContentResolver cr=a.getContentResolver();
  try{
   int level=Math.max(1,Math.round(255*pct/100f));
   if(Settings.System.putInt(cr,Settings.System.SCREEN_BRIGHTNESS,level)
    &&Settings.System.putInt(cr,Settings.System.SCREEN_BRIGHTNESS_MODE,Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)){
    prefs.edit().putBoolean("dim",false).apply();watchLight();
    return "画面の明るさを"+pct+"パーセントにしたよ。";
   }
  }catch(RuntimeException ignored){}
  return "画面の明るさを変更できませんでした。";
 }

 // Automatic brightness is scoped to this window. Never overwrite Android's
 // global brightness as the room changes, including when the screen is hidden.
 private void windowLevel(float value){
  if(override==value||closed)return;
  WindowManager.LayoutParams lp=a.getWindow().getAttributes();
  lp.screenBrightness=value;a.getWindow().setAttributes(lp);override=value;
 }
 private final Runnable useTime=new Runnable(){
  public void run(){
   if(!active||!room||!prefs.getBoolean("dim",false)||lux>=0)return;
   int hour=Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
   windowLevel(hour>=23||hour<7?.075f:-1f);
   ui.postDelayed(this,60000);
  }
 };
 private final Runnable adjust=()->{
  if(!active||!room||nextBand<0||!prefs.getBoolean("dim",false))return;
  lastBand=nextBand;
  windowLevel(new float[]{.045f,.16f,.43f,.72f,1f}[lastBand]);
 };
 private void watchLight(){
  boolean needed=active&&room&&prefs.getBoolean("dim",false);
  if(needed&&(subscribed||lux!=-1))return;
  ui.removeCallbacks(useTime);ui.removeCallbacks(adjust);
  if(subscribed&&sensors!=null)sensors.unregisterListener(this);
  subscribed=false;lastBand=nextBand=lux=-1;
  if(!needed){windowLevel(-1f);return;}
  if(light!=null)try{subscribed=sensors.registerListener(this,light,SensorManager.SENSOR_DELAY_NORMAL,ui);}catch(RuntimeException ignored){}
  ui.postDelayed(useTime,subscribed?3500:0);
 }
 public void onAccuracyChanged(Sensor sensor,int accuracy){}
 public void onSensorChanged(SensorEvent event){
  if(!subscribed||event.sensor!=light||!active||!room||event.values.length==0)return;
  float x=event.values[0];
  if(!Float.isFinite(x)||x<0)return;
  lux=Math.round(x);
  // Hysteresis and a stable dwell keep the display from hunting at dusk.
  int[] edges={4,24,120,450};
  int band=lastBand<0?0:lastBand;
  while(band<4&&x>=edges[band]*(lastBand<0?1:1.18f))band++;
  while(band>0&&x<edges[band-1]*.80f)band--;
  if(band==nextBand)return;
  nextBand=band;ui.removeCallbacks(adjust);
  if(lastBand!=band)ui.postDelayed(adjust,lastBand<0?300:band<lastBand?5000:1800);
 }

 // A failed link may restore its own authenticated client only. Phone/API
 // credentials are never reused here and interrupted calls are not replayed.
 private void discard(){
  ui.removeCallbacks(probe);
  LinkClient l=suspended;suspended=null;blocked=false;recovered=0;
  if(l!=null)l.cancel();
 }
 private void fallback(){
  if(!active||!room||a.standalone||a.client==null||a.requestingMedia||a.openingRoom)return;
  suspended=a.client;a.client=null;
  blocked=false;recovered=0;retryDelay=4;
  a.enterRoom(true);
 }
 private void scheduleProbe(int ms){
  ui.removeCallbacks(probe);
  if(!closed&&active&&room&&suspended!=null&&!blocked)ui.postDelayed(probe,ms);
 }
 private final Runnable probe=new Runnable(){
  public void run(){
   final LinkClient link=suspended;
   if(!active||closed||link==null||!room||probing||blocked)return;
   probing=true;
   worker.execute(()->{
    HttpsURLConnection c=null;int status=0;
    try{
     c=link.post("/hello",new byte[]{123,125});
     status=c.getResponseCode();
     if(status==200){
      status=0;ByteArrayOutputStream body=new ByteArrayOutputStream();
      try(InputStream stream=c.getInputStream()){
       byte[] buf=new byte[1024];int n;
       while((n=stream.read(buf))!=-1){if(body.size()+n>16384)throw new IOException();body.write(buf,0,n);}
      }
      JSONObject info=new JSONObject(body.toString("UTF-8"));
      if(info.optInt("version")==1&&(!link.wan||"https".equals(info.optString("transport"))))status=200;
     }
    }catch(Exception ignored){}finally{if(c!=null)link.release(c);}
    final int code=status;
    ui.post(()->{
     probing=false;
     if(link!=suspended||closed){if(!closed&&suspended!=null)scheduleProbe(1000);return;}
     if(!active||!room)return;
     if(code==200){
      recovered=SystemClock.elapsedRealtime();retryDelay=5;
      notifyPage("echo-link-state","ready");
     }else{
      recovered=0;
      blocked=code==401||code==403||code==409;
      notifyPage("echo-link-state",blocked?"auth":"offline");
      retryDelay=Math.min(90,retryDelay*2);
     }
     scheduleProbe(retryDelay*1000);
    });
   });
  }
 };
 private void restore(){
  if(!active||!room||!a.standalone||suspended==null||recovered==0||
     SystemClock.elapsedRealtime()-recovered>14000||a.openingRoom||a.requestingMedia)return;
  a.client=suspended;suspended=null;recovered=0;ui.removeCallbacks(probe);
  a.getPreferences(Context.MODE_PRIVATE).edit().remove("standalone").apply();
  a.enterRoom(false);
 }

 private int volume(){
  return Math.round(100f*audio.getStreamVolume(AudioManager.STREAM_MUSIC)/Math.max(1,audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)));
 }
 private int display(){
  if(override>=0)return Math.round(override*100);
  return Math.round(Settings.System.getInt(a.getContentResolver(),Settings.System.SCREEN_BRIGHTNESS,128)*100f/255);
 }
 private String snapshot(){
  JSONObject d=new JSONObject();
  try{
   ActivityManager.MemoryInfo info=new ActivityManager.MemoryInfo();
   a.getSystemService(ActivityManager.class).getMemoryInfo(info);
   ConnectivityManager cm=a.getSystemService(ConnectivityManager.class);
   d.put("free",info.availMem/1048576).put("total",info.totalMem/1048576);
   d.put("uptime",SystemClock.elapsedRealtime()/1000).put("appSeconds",(SystemClock.elapsedRealtime()-started)/1000);
   d.put("version",a.getPackageManager().getPackageInfo(a.getPackageName(),0).versionName);
   d.put("network",cm.getActiveNetwork()!=null).put("local",a.standalone);
   d.put("microphone",a.has(Manifest.permission.RECORD_AUDIO)&&!audio.isMicrophoneMute());
   d.put("light",light!=null).put("lux",lux).put("brightness",display()).put("volume",volume());
   d.put("write",Settings.System.canWrite(a)).put("dim",prefs.getBoolean("dim",false));
   d.put("duck",prefs.getBoolean("duck",true)).put("gain",prefs.getInt("gain",0));
   d.put("recovering",suspended!=null);
  }catch(Exception ignored){}
  return d.toString();
 }
 final class Bridge {
  @JavascriptInterface public String status(){return snapshot();}
  @JavascriptInterface public int volumePercent(int value){
   if(!active||!room||value<0||value>100)return -1;
   try{
    audio.setStreamVolume(AudioManager.STREAM_MUSIC,Math.round(value*audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)/100f),0);
    return volume();
   }catch(RuntimeException e){return -1;}
  }
  @JavascriptInterface public void brightnessPercent(int value){ui.post(()->brightness(value));}
  @JavascriptInterface public void duck(boolean on){ui.post(()->EchoPlatform.this.duck(on));}
  @JavascriptInterface public void autoLight(boolean enabled){
   if(!active||!room)return;
   prefs.edit().putBoolean("dim",enabled).apply();ui.post(EchoPlatform.this::watchLight);
  }
  @JavascriptInterface public void audioOptions(int gain,boolean duck){
   if(!active||!room||gain< -6||gain>9||gain%3!=0)return;
   prefs.edit().putInt("gain",gain).putBoolean("duck",duck).apply();
   if(!duck)ui.post(EchoPlatform.this::unduck);
  }
  @JavascriptInterface public void offline(){ui.post(EchoPlatform.this::fallback);}
  @JavascriptInterface public void reconnect(){ui.post(EchoPlatform.this::restore);}
  @JavascriptInterface public void stayLocal(){ui.post(()->{
   if(!active||!room||!a.standalone||suspended==null)return;
   discard();a.savedConnection=false;
   a.getPreferences(Context.MODE_PRIVATE).edit().putBoolean("standalone",true).remove("wakeSavedWAN").apply();
   online.ready(room);
  });}
  @JavascriptInterface public void scanSetup(final String data){
   if(!active||room||data==null||data.length()>1600)return;
   ui.post(()->{
    if(!active||room||applying||!(Main.BASE+"pair").equals(a.view.getUrl()))return;
    applying=true;
    worker.execute(()->{
     String message="";
     try{
      JSONObject input=new JSONObject(data);
      for(java.util.Iterator<String> keys=input.keys();keys.hasNext();){
       String key=keys.next();
       if(!key.matches("city|weatherEnabled|aiEnabled|aiKey|switchEnabled|switchToken|switchSecret|acId|lightId"))throw new IllegalArgumentException();
       Object val=input.get(key);
       if(key.endsWith("Enabled")?!(val instanceof Boolean):!(val instanceof String))throw new IllegalArgumentException();
      }
      if(input.length()==0)throw new IllegalArgumentException();
      online.configure(input);
     }catch(Exception e){message="設定を読み込めませんでした。入力を確認してください。";}
     final String result=message;
     ui.post(()->{applying=false;if(active&&!room)notifyPage("echo-setup",result);});
    });
   });
  }
 }
}
