package jp.kohaku.roomlink;
import android.Manifest;
import android.app.Activity;
import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.content.pm.PackageManager;
import android.content.pm.ActivityInfo;
import android.net.Uri;
import android.view.*;
import android.webkit.*;
import android.widget.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import javax.net.ssl.HttpsURLConnection;

public class Main extends Activity {
 static final String BASE="https://appassets.androidplatform.net/";
 WebView view;
 volatile LinkClient client;
 volatile boolean standalone;
 final LocalSpeech speech=new LocalSpeech(this);
 final EchoPlatform echo=new EchoPlatform(this);
 final BroadcastReceiver muteReceiver=new BroadcastReceiver(){
  @Override public void onReceive(Context c,Intent i){publishMute(false);}
 };
 boolean inRoom,wasMuted,pageFinished;
 volatile boolean savedConnection;
 boolean localRoomLoaded;
 String device;
 boolean foreground;
 boolean locationPromptRequested;
 static final int ROOM_REQUEST=4, LOCATION_REQUEST=5, SCAN_REQUEST=6;
 boolean openingRoom,requestingMedia,scanReady;
 GeolocationPermissions.Callback locationCallback;
 String locationOrigin;
 static final class Job{
  final LinkClient owner;final String path;final byte[] bytes;final long start=android.os.SystemClock.elapsedRealtime();
  Job(LinkClient l,String p,String b){owner=l;path=p;bytes=b.getBytes(StandardCharsets.UTF_8);}
 }
 final Map<String,Job> jobs=new HashMap<>();
 final class Bridge {
  @JavascriptInterface public String wakeSettings(){
   SharedPreferences p=getPreferences(MODE_PRIVATE);
   try{return new org.json.JSONObject()
     .put("boot",p.getBoolean("wakeBoot",true))
     .put("background",p.getBoolean("wakeBackground",false))
     .put("enabled",p.getBoolean("wakeEnabled",false))
     .put("threshold",(double)p.getFloat("wakeThreshold",1))
     .put("muted",WakeService.muted(Main.this))
     .put("overlay",WakeService.canOpen(Main.this))
     .put("active",WakeService.active()).put("listening",WakeService.listening()).toString();}
   catch(Exception e){return "{}";}
  }
  @JavascriptInterface public void wakeOptions(boolean boot,boolean background){
   runOnUiThread(()->{
    if(!foreground||isDestroyed())return;
    SharedPreferences p=getPreferences(MODE_PRIVATE);
    boolean ask=background&&!p.getBoolean("wakeBackground",false);
    p.edit().putBoolean("wakeBoot",boot).putBoolean("wakeBackground",background).apply();
    WakeService.sync(Main.this);
    if(ask&&Build.VERSION.SDK_INT>=33&&!has(Manifest.permission.POST_NOTIFICATIONS)&&!requestingMedia)
     requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS},7);
   });
  }
  @JavascriptInterface public void wakeSync(boolean enabled,double threshold){
   if(!Double.isFinite(threshold)||threshold< -20||threshold>30)return;
   runOnUiThread(()->{
    if(isDestroyed()||!(BASE+"room").equals(view.getUrl()))return;
    getPreferences(MODE_PRIVATE).edit().putBoolean("wakeEnabled",enabled).putFloat("wakeThreshold",(float)threshold).apply();
    WakeService.sync(Main.this);
   });
  }
  @JavascriptInterface public void wakeOverlay(){
   runOnUiThread(()->{
    if(!foreground||isDestroyed()||WakeService.canOpen(Main.this))return;
    try{startActivity(new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,Uri.parse("package:"+getPackageName())));}
    catch(RuntimeException e){Toast.makeText(Main.this,"他のアプリの上に表示する設定を開けません",Toast.LENGTH_SHORT).show();}
   });
  }
  @JavascriptInterface public boolean isStandalone(){return standalone;}
  @JavascriptInterface public boolean startRecognition(int id,String pcm){return speech.start(id,pcm);}
  @JavascriptInterface public void cancelRecognition(int id){speech.cancel(id);}
  @JavascriptInterface public void enterStandalone(){
   runOnUiThread(()->{if((BASE+"pair").equals(view.getUrl()))enterRoom(true);});
  }
  @JavascriptInterface public void requestScan(){
   runOnUiThread(()->{
    if(!foreground||openingRoom||requestingMedia||!(BASE+"pair").equals(view.getUrl()))return;
    if(has(Manifest.permission.CAMERA)){scanReady=true;continueScreen();return;}
    requestingMedia=true;
    requestPermissions(new String[]{Manifest.permission.CAMERA},SCAN_REQUEST);
   });
  }
  @JavascriptInterface public boolean pair(String ip,String pin){
   if(standalone)return false;
   clearClient();savedConnection=false;
   try{client=new LinkClient(ip,pin,device);return true;}catch(Exception e){client=null;return false;}
  }
  @JavascriptInterface public String savedHost(){return getPreferences(MODE_PRIVATE).getString("wanHost","");}
  @JavascriptInterface public boolean resumeSaved(){
   if(standalone)return false;
   clearClient();
   try{client=WanVault.restore(getPreferences(MODE_PRIVATE),device);savedConnection=true;return true;}
   catch(Exception e){client=null;return false;}
  }
  @JavascriptInterface public boolean remember(){
   LinkClient l=client;
   if(l==null||!l.wan)return false;
   try{savedConnection=WanVault.save(getPreferences(MODE_PRIVATE),l);return savedConnection;}catch(Exception e){return false;}
  }
  @JavascriptInterface public boolean clearSaved(){
   try{
    savedConnection=false;
    getPreferences(MODE_PRIVATE).edit().remove("wakeSavedWAN").apply();
    return WanVault.clear(getPreferences(MODE_PRIVATE));
   }catch(Exception e){return false;}
  }
  @JavascriptInterface public String stage(String path,String body){
   LinkClient l=client;
   if(standalone||l==null||body==null||body.length()>LinkClient.limit(path)||!LinkClient.allowed(path))return "";
   synchronized(jobs){
    if(client!=l||standalone)return "";
    long now=android.os.SystemClock.elapsedRealtime();
    Iterator<Job> it=jobs.values().iterator();
    while(it.hasNext())if(now-it.next().start>15000)it.remove();
    if(jobs.size()>24)return "";
    String key=UUID.randomUUID().toString();jobs.put(key,new Job(l,path,body));return key;
   }
  }
  @JavascriptInterface public void rotate(String mode){
   if(!"auto".equals(mode)&&!"portrait".equals(mode)&&!"landscape".equals(mode))return;
   runOnUiThread(()->{
    getPreferences(MODE_PRIVATE).edit().putString("orientation",mode).apply();
    applyRotation(mode);
   });
  }
  @JavascriptInterface public String orientation(){return getPreferences(MODE_PRIVATE).getString("orientation","auto");}
  @JavascriptInterface public void enter(){runOnUiThread(()->{if(client!=null&&!standalone)enterRoom(false);});}
  @JavascriptInterface public void leave(){runOnUiThread(()->leaveRoom());}
 }
 boolean has(String permission){return checkSelfPermission(permission)==PackageManager.PERMISSION_GRANTED;}
 void clearClient(){
  LinkClient old=client;client=null;
  // During offline fallback EchoPlatform holds the previous client. Keep its
  // opt-in save flag until a real disconnect or an explicit new pairing.
  if(old!=null)savedConnection=false;
  synchronized(jobs){jobs.clear();}
  if(old!=null)old.cancel();
 }
 void enterRoom(boolean local){
  if(openingRoom||requestingMedia)return;
  standalone=local;
  if(local)clearClient();
  openingRoom=true;
  List<String> ask=new ArrayList<>();
  for(String p:new String[]{Manifest.permission.CAMERA,Manifest.permission.RECORD_AUDIO}){
   if(!has(p)&&!getPreferences(MODE_PRIVATE).getBoolean("denied."+p,false))ask.add(p);
  }
  if(!ask.isEmpty()){
   requestingMedia=true;
   requestPermissions(ask.toArray(new String[0]),ROOM_REQUEST);
  }else continueScreen();
 }
 // Android may deliver permission results before onResume. Wait until the
 // WebView can handle getUserMedia, even if one or both grants were declined.
 void continueScreen(){
  if(!foreground||requestingMedia||isFinishing()||isDestroyed())return;
  if(openingRoom){
   openingRoom=false;
   view.loadUrl(BASE+"room");
  }else if(scanReady){
   scanReady=false;
   if((BASE+"pair").equals(view.getUrl()))view.evaluateJavascript("window.beginScan?.("+has(Manifest.permission.CAMERA)+")",null);
  }
 }
 void leaveRoom(){
  inRoom=false;
  localRoomLoaded=false;speech.enable(false);
  clearClient();savedConnection=false;standalone=false;openingRoom=false;scanReady=false;
  getPreferences(MODE_PRIVATE).edit().remove("standalone").remove("wakeInRoom").remove("wakeSavedWAN").apply();
  WakeService.sync(this);
  view.loadUrl(BASE+"pair");
 }
 WebResourceResponse localAsset(String name){
  if(!name.matches("chibi/([a-zA-Z0-9_-][a-zA-Z0-9_.-]*/)*[a-zA-Z0-9_-][a-zA-Z0-9_.-]*"))return error(403);
  String mime;
  if(name.endsWith(".js")||name.endsWith(".mjs"))mime="text/javascript";
  else if(name.endsWith(".wasm"))mime="application/wasm";
  else if(name.endsWith(".gguf"))mime="application/octet-stream";
  else if(name.endsWith(".tsv")||name.endsWith(".txt"))mime="text/plain";
  else return error(403);
  Map<String,String> h=new HashMap<>();
  h.put("Cache-Control","no-store");
  h.put("X-Content-Type-Options","nosniff");
  h.put("Content-Security-Policy","default-src 'none'; script-src 'self' 'wasm-unsafe-eval'; connect-src 'self'");
  try{
   InputStream in=getAssets().open(name);
   return new WebResourceResponse(mime,mime.startsWith("text/")?"utf-8":null,200,"OK",h,in);
  }catch(IOException e){return error(404);}
 }
 static WebResourceResponse error(int code){
  return error(code,null);
 }
 static WebResourceResponse error(int code,String label){
  Map<String,String> headers=new HashMap<>();headers.put("Cache-Control","no-store");
  if(label!=null&&label.matches("network|timeout|invalid|answer|incomplete|refusal|empty|upstream"))
   headers.put("X-Kohaku-Error",label);
  return new WebResourceResponse("text/plain","utf-8",code,"Unavailable",headers,new ByteArrayInputStream(new byte[0]));
 }
 WebResourceResponse send(String key){
  Job job; synchronized(jobs){job=jobs.remove(key);}
  if(standalone||job==null||client!=job.owner)return error(403);
  final HttpsURLConnection conn;
  try{conn=job.owner.post(job.path,job.bytes);}catch(Exception e){return error(503);}
  boolean streaming=false;
  try{
   if(standalone||client!=job.owner)return error(403);
   int code=conn.getResponseCode();
   if(code<200||code>=300){
    String label=conn.getHeaderField("X-Kohaku-Error");
    return error(code>=400&&code<600?code:502,label);
   }
   if(code==204)return new WebResourceResponse("text/plain","utf-8",new ByteArrayInputStream(new byte[0]));
   Map<String,String> headers=new HashMap<>();headers.put("Cache-Control","no-store");headers.put("X-Content-Type-Options","nosniff");
   String lead=conn.getHeaderField("X-First-Bytes");if(lead!=null)headers.put("X-First-Bytes",lead);
   boolean audio=job.path.equals("/iro/say");
   if(audio&&"1".equals(conn.getHeaderField("X-Kohaku-Stream")))headers.put("X-Kohaku-Stream","1");
   InputStream in=new FilterInputStream(conn.getInputStream()){
    public void close()throws IOException{try{super.close();}finally{job.owner.release(conn);}}
   };
   if(standalone||client!=job.owner)return error(403);
   WebResourceResponse response=new WebResourceResponse(audio?"application/octet-stream":"text/plain",audio?null:"utf-8",200,"OK",headers,in);
   streaming=true;
   return response;
  }catch(Exception e){return error(503);}
  finally{if(!streaming)job.owner.release(conn);}
 }
 void applyRotation(String mode){
  int orientation="portrait".equals(mode)?ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT:
   "landscape".equals(mode)?ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE:ActivityInfo.SCREEN_ORIENTATION_FULL_USER;
  if(getRequestedOrientation()!=orientation)setRequestedOrientation(orientation);
 }
 void immersive(){
  // Android 11 on cronos drops the first touch after a WindowInsets-only
  // hide. Its legacy sticky flags keep touches going to the WebView.
  if(Build.VERSION.SDK_INT>=31){
   WindowInsetsController bars=getWindow().getInsetsController();
   if(bars!=null){
    bars.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
    bars.hide(WindowInsets.Type.systemBars());
    return;
   }
  }
  getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY|
   View.SYSTEM_UI_FLAG_FULLSCREEN|View.SYSTEM_UI_FLAG_HIDE_NAVIGATION|View.SYSTEM_UI_FLAG_LAYOUT_STABLE|
   View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN|View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
 }
 @Override public void onWindowFocusChanged(boolean focus){
  super.onWindowFocusChanged(focus);
  if(focus){immersive();publishMute(false);}
 }
 void publishMute(boolean force){
  if(!inRoom||!foreground||isDestroyed())return;
  boolean muted=WakeService.muted(this);
  if(!force&&muted==wasMuted)return;
  wasMuted=muted;
  view.evaluateJavascript("window.dispatchEvent(new CustomEvent('kohaku-mute',{detail:"+muted+"}))",null);
 }
 void deliverWake(){
  if(!inRoom||!foreground||!WakeService.takeWake()||WakeService.muted(this))return;
  view.evaluateJavascript("window.dispatchEvent(new CustomEvent('kohaku-background-wake'))",null);
 }
 @Override public void onCreate(Bundle b){
  super.onCreate(b);
  device=getPreferences(MODE_PRIVATE).getString("id",null);
  if(device==null){device=UUID.randomUUID().toString().replace("-","");getPreferences(MODE_PRIVATE).edit().putString("id",device).apply();}
  getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
  FrameLayout frame=new FrameLayout(this);
  frame.setBackgroundColor(0xff171730);
  frame.setOnApplyWindowInsetsListener((v,i)->{
   int keyboard=Build.VERSION.SDK_INT>=30?i.getInsets(WindowInsets.Type.ime()).bottom:
    Math.max(0,i.getSystemWindowInsetBottom()-i.getStableInsetBottom());
   v.setPadding(0,0,0,keyboard);return i;
  });
  view=new WebView(this);frame.addView(view);setContentView(frame);
  getWindow().getDecorView().setOnSystemUiVisibilityChangeListener(flags->{
   if((flags&View.SYSTEM_UI_FLAG_FULLSCREEN)==0&&Build.VERSION.SDK_INT<=30)
    view.postDelayed(()->{if(foreground&&hasWindowFocus()&&!isDestroyed())immersive();},2200);
  });
  immersive();
  WebSettings s=view.getSettings();s.setJavaScriptEnabled(true);s.setUseWideViewPort(true);s.setSupportZoom(false);s.setDomStorageEnabled(true);
  s.setAllowFileAccess(false);s.setAllowContentAccess(false);s.setGeolocationEnabled(true);s.setMediaPlaybackRequiresUserGesture(false);
  s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
  view.setBackgroundColor(0xff171730);
  view.addJavascriptInterface(new Bridge(),"Kohaku");
  echo.create();
  WakeService.watch(this,muteReceiver);
  view.setWebChromeClient(new WebChromeClient(){
   @Override public void onGeolocationPermissionsShowPrompt(String origin,GeolocationPermissions.Callback callback){
    if(!foreground||standalone||client==null||!(BASE.equals(origin)||BASE.equals(origin+"/"))||
       !(BASE+"room").equals(view.getUrl())||locationCallback!=null){
     callback.invoke(origin,false,false);return;
    }
    if(checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)==PackageManager.PERMISSION_GRANTED){
     callback.invoke(origin,true,false);return;
    }
    // The permission dialog itself pauses and resumes the WebView. Do not
    // prompt again on visibility changes after a denial or cancellation.
    if(locationPromptRequested){
     callback.invoke(origin,false,false);return;
    }
    locationPromptRequested=true;
    locationCallback=callback;locationOrigin=origin;
    requestPermissions(new String[]{Manifest.permission.ACCESS_COARSE_LOCATION},LOCATION_REQUEST);
   }
   @Override public void onGeolocationPermissionsHidePrompt(){locationCallback=null;locationOrigin=null;}
   @Override public void onPermissionRequest(PermissionRequest req){
    if(!foreground||!(req.getOrigin().toString()+"/").replaceAll("//$","/").equals(BASE)){req.deny();return;}
    List<String> yes=new ArrayList<>();
    for(String name:req.getResources()){
     if(name.equals(PermissionRequest.RESOURCE_VIDEO_CAPTURE)&&checkSelfPermission(Manifest.permission.CAMERA)==PackageManager.PERMISSION_GRANTED)yes.add(name);
     if(name.equals(PermissionRequest.RESOURCE_AUDIO_CAPTURE)&&checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED)yes.add(name);
    }
    if(yes.isEmpty())req.deny();else req.grant(yes.toArray(new String[0]));
   }
  });
  view.setWebViewClient(new WebViewClient(){
   @Override public boolean shouldOverrideUrlLoading(WebView v,WebResourceRequest req){return true;}
   @Override public void onPageStarted(WebView v,String url,android.graphics.Bitmap icon){
    pageFinished=false;inRoom=false;localRoomLoaded=false;speech.enable(false);
    echo.navigating();
   }
   @Override public void onPageFinished(WebView v,String url){
    if(pageFinished||!url.equals(v.getUrl()))return;
    pageFinished=true;
    inRoom=(BASE+"room").equals(url);
    localRoomLoaded=standalone&&inRoom;
    speech.enable(localRoomLoaded&&foreground);
    // A temporary outage is not an explicit mode change. If Android kills
    // the process restore only the user's saved mode and connection.
    if(!echo.recovering()||!inRoom)
     getPreferences(MODE_PRIVATE).edit().putBoolean("standalone",localRoomLoaded).putBoolean("wakeInRoom",inRoom)
       .putBoolean("wakeSavedWAN",inRoom&&!standalone&&savedConnection).apply();
    echo.ready(inRoom);
    WakeService.sync(Main.this);publishMute(true);deliverWake();
   }
   @Override public WebResourceResponse shouldInterceptRequest(WebView v,WebResourceRequest req){
    Uri u=req.getUrl();String url=u.toString();
    if(!req.getMethod().equals("GET"))return error(403);
    if(!req.isForMainFrame()&&standalone&&url.startsWith(BASE+"chibi/"))return localAsset(url.substring(BASE.length()));
    if(!req.isForMainFrame()&&!standalone&&url.startsWith(BASE+"rpc/"))return send(u.getLastPathSegment());
    if(url.equals(BASE+"pair")||url.equals(BASE+"room")||url.equals(BASE+"jsQR.js")){
     boolean js=url.endsWith(".js");
     String name=js?"jsQR.js":url.endsWith("pair")?"pair.html":"room.html";
     try{
      Map<String,String> h=new HashMap<>();h.put("Cache-Control","no-store");
      h.put("Content-Security-Policy","default-src 'self' blob: data:; style-src 'self' blob: 'unsafe-inline'; frame-src 'none'; object-src 'none'; base-uri 'none'; form-action 'none'; worker-src 'self' blob:; script-src 'self' blob: 'unsafe-inline' 'unsafe-eval'; connect-src 'self' blob: data:"+
       (standalone?"":" https://api.open-meteo.com https://geocoding-api.open-meteo.com"));
      return new WebResourceResponse(js?"application/javascript":"text/html","utf-8",200,"OK",h,getAssets().open(name));
     }catch(IOException e){return error(404);}
    }
    if(!standalone&&!req.isForMainFrame()&&"https".equals(u.getScheme())&&("api.open-meteo.com".equals(u.getHost())||"geocoding-api.open-meteo.com".equals(u.getHost())))return null;
    return error(403);
   }
  });
  applyRotation(getPreferences(MODE_PRIVATE).getString("orientation","auto"));
  SharedPreferences p=getPreferences(MODE_PRIVATE);
  if(p.getBoolean("standalone",false)){enterRoom(true);return;}
  if(p.getBoolean("wakeSavedWAN",false)){
   try{client=WanVault.restore(p,device);savedConnection=true;}
   catch(Exception ignored){client=null;}
   if(client!=null){enterRoom(false);return;}
  }
  view.loadUrl(BASE+"pair");
 }
 @Override public void onRequestPermissionsResult(int code,String[] permissions,int[] results){
  super.onRequestPermissionsResult(code,permissions,results);
  if(code==ROOM_REQUEST||code==SCAN_REQUEST){
   requestingMedia=false;
   for(int i=0;i<permissions.length&&i<results.length;i++)
    getPreferences(MODE_PRIVATE).edit().putBoolean("denied."+permissions[i],results[i]!=PackageManager.PERMISSION_GRANTED).apply();
   scanReady=code==SCAN_REQUEST;
   continueScreen();
   return;
  }
  if(code==LOCATION_REQUEST&&locationCallback!=null){
   GeolocationPermissions.Callback callback=locationCallback;
   locationCallback=null;
   boolean granted=results.length>0&&results[0]==PackageManager.PERMISSION_GRANTED&&
                   !standalone&&client!=null&&(BASE+"room").equals(view.getUrl());
   callback.invoke(locationOrigin,granted,false);
   locationOrigin=null;
  }
 }
 private boolean backPending;
 @Override public void onBackPressed(){
  if(backPending||!foreground)return;
  if(!inRoom){if(standalone||client!=null)leaveRoom();else finish();return;}
  backPending=true;
  view.evaluateJavascript("(()=>{"+
   "const modals=Array.from(document.querySelectorAll(CSS.supports('selector(:modal)')?'dialog:modal':'dialog[open]'));"+
   "const active=document.activeElement?.closest('dialog');"+
   "const top=modals.includes(active)?active:modals[modals.length-1];"+
   "if(!top)return false;"+
   "if(top.dispatchEvent(new Event('cancel',{cancelable:true}))&&top.open)top.close();"+
   "return true})()",result->{
    backPending=false;
    if(foreground&&!isDestroyed()&&inRoom&&"false".equals(result))leaveRoom();
   });
 }
 @Override protected void onPause(){
  speech.enable(false);
  foreground=false;echo.pause();
  view.evaluateJavascript("if(window.pauseAssistant)window.pauseAssistant();else window.shutAll?.();window.stopScan?.()",null);
  view.onPause();WakeService.sync(this);super.onPause();
 }
 @Override protected void onResume(){
  super.onResume();foreground=true;immersive();
  getSystemService(NotificationManager.class).cancel(WakeService.BOOT);
  WakeService.sync(this);
  view.onResume();continueScreen();speech.enable(localRoomLoaded&&standalone);
  echo.resume();publishMute(false);
  view.evaluateJavascript("window.resumeAssistant?.()",null);deliverWake();
 }
 @Override protected void onDestroy(){
  unregisterReceiver(muteReceiver);
  echo.destroy();speech.enable(false);clearClient();view.destroy();super.onDestroy();
 }
}
