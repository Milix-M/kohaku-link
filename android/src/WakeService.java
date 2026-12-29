package jp.kohaku.roomlink;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.*;
import android.provider.Settings;
import android.util.Base64;
import android.util.Log;
import java.io.*;
import org.json.JSONArray;

/** Foreground service for the optional, local "ねぇ、こはく" detector.
 *  It must be started while the room is visible. AudioRecord is only opened
 *  once the WebView has released the mic and another app is on screen.
 */
public final class WakeService extends Service {
 private static final String CHANNEL="kohaku-wake",STOP="jp.kohaku.roomlink.STOP_WAKE";
 static final int BOOT=4201,WAKE=4202;
 private static volatile WakeService current;
 private static boolean visible;
 private static long pendingUntil;
 private final Handler main=new Handler(Looper.getMainLooper());
 private volatile boolean recording;
 private volatile int generation;
 private volatile double threshold;
 private boolean closing;
 private Thread worker;
 private String notice="";
 private final BroadcastReceiver receiver=new BroadcastReceiver(){
  public void onReceive(Context c,Intent i){refresh();}
 };
 private final Runnable start=this::beginListening;
 private final Runnable refreshLater=this::refresh;

 static SharedPreferences prefs(Context c){return c.getSharedPreferences(Main.class.getSimpleName(),MODE_PRIVATE);}
 static boolean active(){return current!=null;}
 static boolean listening(){WakeService s=current;return s!=null&&s.recording;}
 static boolean muted(Context c){return c.getSystemService(AudioManager.class).isMicrophoneMute();}
 static boolean canOpen(Context c){return Build.VERSION.SDK_INT<29||Settings.canDrawOverlays(c);}
 static boolean eligible(Context c){
  SharedPreferences p=prefs(c);
  return p.getBoolean("wakeInRoom",false)&&p.getBoolean("wakeBackground",false)&&p.getBoolean("wakeEnabled",false)
    &&c.checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED;
 }
 static void watch(Context c,BroadcastReceiver r){
  IntentFilter f=new IntentFilter(AudioManager.ACTION_MICROPHONE_MUTE_CHANGED);
  f.addAction(Intent.ACTION_SCREEN_OFF);f.addAction(Intent.ACTION_SCREEN_ON);f.addAction(Intent.ACTION_USER_PRESENT);
  if(Build.VERSION.SDK_INT>=33)c.registerReceiver(r,f,Context.RECEIVER_NOT_EXPORTED);
  else c.registerReceiver(r,f);
 }
 static void sync(Main owner){
  visible=owner.foreground;
  if(current!=null&&!current.closing){current.refresh();return;}
  if(!visible||!owner.inRoom||!eligible(owner))return;
  try{owner.startForegroundService(new Intent(owner,WakeService.class));}
  catch(RuntimeException e){Log.w("KohakuWake","Cannot start microphone service: "+e.getClass().getSimpleName());}
 }
 static boolean takeWake(){
  boolean ok=pendingUntil>SystemClock.elapsedRealtime();
  pendingUntil=0;return ok;
 }
 private static Intent launch(Context c){
  return new Intent(c,Main.class).setAction(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
   .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK|Intent.FLAG_ACTIVITY_CLEAR_TOP|Intent.FLAG_ACTIVITY_SINGLE_TOP);
 }
 static boolean open(Context c){
  if(!canOpen(c))return false;
  try{c.startActivity(launch(c));return true;}catch(RuntimeException e){return false;}
 }
 private static Notification.Builder notification(Context c,String message){
  NotificationManager nm=c.getSystemService(NotificationManager.class);
  NotificationChannel channel=new NotificationChannel(CHANNEL,"呼びかけの待機",NotificationManager.IMPORTANCE_LOW);
  channel.setShowBadge(false);nm.createNotificationChannel(channel);
  return new Notification.Builder(c,CHANNEL).setSmallIcon(android.R.drawable.ic_btn_speak_now)
    .setContentTitle("こはく Link").setContentText(message).setOnlyAlertOnce(true)
    .setContentIntent(PendingIntent.getActivity(c,0,launch(c),PendingIntent.FLAG_UPDATE_CURRENT|PendingIntent.FLAG_IMMUTABLE));
 }
 static void bootNotification(Context c){
  try{c.getSystemService(NotificationManager.class).notify(BOOT,notification(c,"タップしてこはくを起動").setAutoCancel(true).build());}
  catch(SecurityException ignored){}
 }
 private Notification build(String label){
  Intent i=new Intent(this,WakeService.class).setAction(STOP);
  PendingIntent stop=PendingIntent.getService(this,1,i,PendingIntent.FLAG_UPDATE_CURRENT|PendingIntent.FLAG_IMMUTABLE);
  return notification(this,label).setOngoing(true).addAction(new Notification.Action.Builder(
      (android.graphics.drawable.Icon)null,"背面待機を停止",stop).build()).build();
 }
 private void update(String label){
  if(label.equals(notice)||closing)return;
  notice=label;
  try{getSystemService(NotificationManager.class).notify(WAKE,build(label));}
  catch(SecurityException ignored){}
 }
 @Override public void onCreate(){
  super.onCreate();current=this;watch(this,receiver);
 }
 @Override public IBinder onBind(Intent i){return null;}
 @Override public int onStartCommand(Intent i,int flags,int id){
  if(i!=null&&STOP.equals(i.getAction()))prefs(this).edit().putBoolean("wakeBackground",false).apply();
  if(!eligible(this)){finish();return START_NOT_STICKY;}
  closing=false;notice="呼びかけを準備中";
  try{startForeground(WAKE,build(notice));}
  catch(RuntimeException e){
   Log.w("KohakuWake","Foreground permission unavailable: "+e.getClass().getSimpleName());
   finish();return START_NOT_STICKY;
  }
  refresh();return START_STICKY;
 }
 private void finish(){
  closing=true;pendingUntil=0;generation++;
  main.removeCallbacksAndMessages(null);
  stopForeground(STOP_FOREGROUND_REMOVE);stopSelf();
 }
 @Override public void onDestroy(){
  closing=true;generation++;main.removeCallbacksAndMessages(null);
  if(current==this)current=null;
  unregisterReceiver(receiver);super.onDestroy();
 }
 private boolean screenReady(){
  return getSystemService(PowerManager.class).isInteractive()&&!getSystemService(KeyguardManager.class).isDeviceLocked();
 }
 private void refresh(){
  if(closing)return;
  if(!eligible(this)){finish();return;}
  main.removeCallbacks(start);main.removeCallbacks(refreshLater);
  threshold=prefs(this).getFloat("wakeThreshold",1);
  boolean mute=muted(this),screen=screenReady();
  if(mute||visible||!screen){
   generation++;
   if(mute||!screen)pendingUntil=0;
   update(mute?"マイクはオフです":visible?"こはくを表示中":"画面がオフのため待機を休止中");
   return;
  }
  long left=pendingUntil-SystemClock.elapsedRealtime();
  if(left>0){
   update("タップして話す");main.postDelayed(refreshLater,left+20);return;
  }
  if(worker==null){
   update("呼びかけを準備中");
   main.postDelayed(start,450);
  }
 }
 private void beginListening(){
  if(closing||visible||worker!=null||!eligible(this)||muted(this)||!screenReady())return;
  int epoch=++generation;
  worker=new Thread(()->capture(epoch),"Kohaku-wake");
  worker.start();
 }
 private void capture(int epoch){
  AudioRecord audio=null;
  boolean match=false;
  try{
   WakeDetector detector=loadDetector();
   int rate=16000,mask=AudioFormat.CHANNEL_IN_MONO,pcm=AudioFormat.ENCODING_PCM_16BIT;
   int min=AudioRecord.getMinBufferSize(rate,mask,pcm);
   if(min<=0)throw new IllegalStateException();
   if(generation!=epoch)return;
   audio=new AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION,rate,mask,pcm,Math.max(min*2,6400));
   if(audio.getState()!=AudioRecord.STATE_INITIALIZED)throw new IllegalStateException();
   if(generation!=epoch||muted(this))return;
   audio.startRecording();
   if(audio.getRecordingState()!=AudioRecord.RECORDSTATE_RECORDING)throw new IllegalStateException();
   recording=true;
   main.post(()->{if(epoch==generation)update("「ねぇ、こはく」を待っています");});
   short[] frame=new short[WakeDetector.FRAME];
   int filled=0,ticks=0;
   while(generation==epoch){
    int n=audio.read(frame,filled,frame.length-filled,AudioRecord.READ_BLOCKING);
    if(n<=0)break;
    filled+=n;
    if(filled==frame.length){
     filled=0;
     if(++ticks%25==0&&muted(this))break;
     if(detector.feed(frame)>=threshold){match=true;break;}
    }
   }
   detector.reset();
  }catch(Exception e){Log.w("KohakuWake","Local detector waiting: "+e.getClass().getSimpleName());}
  finally{
   recording=false;
   if(audio!=null){try{audio.stop();}catch(IllegalStateException ignored){}audio.release();}
   final boolean detected=match;
   main.post(()->finished(epoch,detected));
  }
 }
 private void finished(int epoch,boolean detected){
  worker=null;
  if(closing)return;
  if(generation!=epoch||visible||!eligible(this)||muted(this)||!screenReady()){refresh();return;}
  if(detected){
   pendingUntil=SystemClock.elapsedRealtime()+12000;
   // If the OS doesn't allow a background activity launch the notification
   // still hands this one interaction to the user. No intent can forge it.
   open(this);refresh();
  }else{
   update("マイクの再接続を待っています");main.postDelayed(refreshLater,3000);
  }
 }
 private WakeDetector loadDetector()throws Exception{
  ByteArrayOutputStream bytes=new ByteArrayOutputStream();
  try(InputStream in=getAssets().open("wake-model.json")){
   byte[] buf=new byte[4096];
   for(int n;(n=in.read(buf))>0;)bytes.write(buf,0,n);
  }
  JSONArray layers=new JSONArray(bytes.toString("UTF-8"));
  float[][] w=new float[4][];
  double[][] b=new double[4][];
  for(int i=0;i<4;i++){
   JSONArray layer=layers.getJSONArray(i),bias=layer.getJSONArray(1);
   byte[] packed=Base64.decode(layer.getString(2),Base64.DEFAULT);
   double scale=layer.getDouble(0);
   w[i]=new float[packed.length];b[i]=new double[bias.length()];
   for(int j=0;j<w[i].length;j++)w[i][j]=(float)(packed[j]*scale);
   for(int j=0;j<b[i].length;j++)b[i][j]=bias.getDouble(j);
  }
  return new WakeDetector(b,w);
 }
}
