package jp.kohaku.roomlink;
import android.Manifest;
import android.app.Activity;
import android.os.Bundle;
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
 String device;
 boolean foreground;
 static final int LOCATION_REQUEST=5;
 GeolocationPermissions.Callback locationCallback;
 String locationOrigin;
 static final class Job{
  final LinkClient owner;final String path;final byte[] bytes;final long start=android.os.SystemClock.elapsedRealtime();
  Job(LinkClient l,String p,String b){owner=l;path=p;bytes=b.getBytes(StandardCharsets.UTF_8);}
 }
 final Map<String,Job> jobs=new HashMap<>();
 final class Bridge {
  @JavascriptInterface public boolean pair(String ip,String pin){
   try{client=new LinkClient(ip,pin,device);return true;}catch(Exception e){client=null;return false;}
  }
  @JavascriptInterface public String savedHost(){return getPreferences(MODE_PRIVATE).getString("wanHost","");}
  @JavascriptInterface public boolean resumeSaved(){
   try{client=WanVault.restore(getPreferences(MODE_PRIVATE),device);return true;}
   catch(Exception e){client=null;return false;}
  }
  @JavascriptInterface public boolean remember(){
   LinkClient l=client;
   if(l==null||!l.wan)return false;
   try{return WanVault.save(getPreferences(MODE_PRIVATE),l);}catch(Exception e){return false;}
  }
  @JavascriptInterface public boolean clearSaved(){
   try{return WanVault.clear(getPreferences(MODE_PRIVATE));}catch(Exception e){return false;}
  }
  @JavascriptInterface public String stage(String path,String body){
   LinkClient l=client;
   if(l==null||body==null||body.length()>LinkClient.limit(path)||!LinkClient.allowed(path))return "";
   synchronized(jobs){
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
  @JavascriptInterface public void enter(){runOnUiThread(()->{if(client!=null)view.loadUrl(BASE+"room");});}
  @JavascriptInterface public void leave(){runOnUiThread(()->leaveRoom());}
 }
 void leaveRoom(){client=null;synchronized(jobs){jobs.clear();}view.loadUrl(BASE+"pair");}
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
  if(job==null||client!=job.owner)return error(403);
  try{
   final HttpsURLConnection conn=job.owner.post(job.path,job.bytes);
   int code=conn.getResponseCode();
   if(code<200||code>=300){
    String label=conn.getHeaderField("X-Kohaku-Error");
    conn.disconnect();return error(code>=400&&code<600?code:502,label);
   }
   if(code==204){conn.disconnect();return new WebResourceResponse("text/plain","utf-8",new ByteArrayInputStream(new byte[0]));}
   Map<String,String> headers=new HashMap<>();headers.put("Cache-Control","no-store");headers.put("X-Content-Type-Options","nosniff");
   String lead=conn.getHeaderField("X-First-Bytes");if(lead!=null)headers.put("X-First-Bytes",lead);
   boolean audio=job.path.equals("/iro/say");
   if(audio&&"1".equals(conn.getHeaderField("X-Kohaku-Stream")))headers.put("X-Kohaku-Stream","1");
   InputStream in=new FilterInputStream(conn.getInputStream()){
    public void close()throws IOException{try{super.close();}finally{conn.disconnect();}}
   };
   return new WebResourceResponse(audio?"application/octet-stream":"text/plain",audio?null:"utf-8",200,"OK",headers,in);
  }catch(Exception e){return error(503);}
 }
 void applyRotation(String mode){
  int orientation="portrait".equals(mode)?ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT:
   "landscape".equals(mode)?ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE:ActivityInfo.SCREEN_ORIENTATION_FULL_USER;
  if(getRequestedOrientation()!=orientation)setRequestedOrientation(orientation);
 }
 @Override public void onCreate(Bundle b){
  super.onCreate(b);
  device=getPreferences(MODE_PRIVATE).getString("id",null);
  if(device==null){device=UUID.randomUUID().toString().replace("-","");getPreferences(MODE_PRIVATE).edit().putString("id",device).apply();}
  getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
  FrameLayout frame=new FrameLayout(this);
  frame.setBackgroundColor(0xff171730);
  frame.setOnApplyWindowInsetsListener((v,i)->{v.setPadding(i.getSystemWindowInsetLeft(),i.getSystemWindowInsetTop(),i.getSystemWindowInsetRight(),i.getSystemWindowInsetBottom());return i;});
  view=new WebView(this);frame.addView(view);setContentView(frame);
  WebSettings s=view.getSettings();s.setJavaScriptEnabled(true);s.setUseWideViewPort(true);s.setSupportZoom(false);s.setDomStorageEnabled(true);
  s.setAllowFileAccess(false);s.setAllowContentAccess(false);s.setGeolocationEnabled(true);s.setMediaPlaybackRequiresUserGesture(false);
  s.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
  view.setBackgroundColor(0xff171730);
  view.addJavascriptInterface(new Bridge(),"Kohaku");
  view.setWebChromeClient(new WebChromeClient(){
   @Override public void onGeolocationPermissionsShowPrompt(String origin,GeolocationPermissions.Callback callback){
    if(!foreground||client==null||!(BASE.equals(origin)||BASE.equals(origin+"/"))||
       !(BASE+"room").equals(view.getUrl())||locationCallback!=null){
     callback.invoke(origin,false,false);return;
    }
    if(checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION)==PackageManager.PERMISSION_GRANTED){
     callback.invoke(origin,true,false);return;
    }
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
   @Override public WebResourceResponse shouldInterceptRequest(WebView v,WebResourceRequest req){
    Uri u=req.getUrl();String url=u.toString();
    if(!req.getMethod().equals("GET"))return error(403);
    if(url.startsWith(BASE+"rpc/")&&!req.isForMainFrame())return send(u.getLastPathSegment());
    if(url.equals(BASE+"pair")||url.equals(BASE+"room")||url.equals(BASE+"jsQR.js")){
     boolean js=url.endsWith(".js");
     String name=js?"jsQR.js":url.endsWith("pair")?"pair.html":"room.html";
     try{
      Map<String,String> h=new HashMap<>();h.put("Cache-Control","no-store");
      h.put("Content-Security-Policy","frame-src 'none'; object-src 'none'; base-uri 'none'; form-action 'none'; script-src 'self' blob: 'unsafe-inline' 'unsafe-eval'; connect-src 'self' blob: data: https://api.open-meteo.com https://geocoding-api.open-meteo.com");
      return new WebResourceResponse(js?"application/javascript":"text/html","utf-8",200,"OK",h,getAssets().open(name));
     }catch(IOException e){return error(404);}
    }
    if(!req.isForMainFrame()&&"https".equals(u.getScheme())&&("api.open-meteo.com".equals(u.getHost())||"geocoding-api.open-meteo.com".equals(u.getHost())))return null;
    return error(403);
   }
  });
  applyRotation(getPreferences(MODE_PRIVATE).getString("orientation","auto"));
  view.loadUrl(BASE+"pair");
  if(checkSelfPermission(Manifest.permission.CAMERA)!=0||checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=0)requestPermissions(new String[]{Manifest.permission.CAMERA,Manifest.permission.RECORD_AUDIO},4);
 }
 @Override public void onRequestPermissionsResult(int code,String[] permissions,int[] results){
  super.onRequestPermissionsResult(code,permissions,results);
  if(code==LOCATION_REQUEST&&locationCallback!=null){
   GeolocationPermissions.Callback callback=locationCallback;
   locationCallback=null;
   boolean granted=results.length>0&&results[0]==PackageManager.PERMISSION_GRANTED&&
                   client!=null&&(BASE+"room").equals(view.getUrl());
   callback.invoke(locationOrigin,granted,false);
   locationOrigin=null;
  }
 }
 @Override public void onBackPressed(){if(client!=null)leaveRoom();else finish();}
 @Override protected void onPause(){
  foreground=false;view.evaluateJavascript("if(window.pauseAssistant)window.pauseAssistant();else window.shutAll?.();window.stopScan?.()",null);view.onPause();super.onPause();
 }
 @Override protected void onResume(){super.onResume();foreground=true;view.onResume();view.evaluateJavascript("window.resumeAssistant?.()",null);}
 @Override protected void onDestroy(){client=null;view.destroy();super.onDestroy();}
}
