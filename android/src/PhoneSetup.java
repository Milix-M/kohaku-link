package jp.kohaku.roomlink;

import android.net.*;
import android.os.Handler;
import android.os.Looper;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.ExecutorService;
import org.json.JSONObject;

/** Native QR phone-setup controller backed by PhoneSetupServer (AES-GCM one-shot Wi-Fi). */
final class PhoneSetup {
 interface Listener {
  void onQrReady(String url);
  void onProposal(String summary, boolean isMuseToken);
  void onSaved(boolean isMuseToken);
  void onError(String message);
  void onClosed();
 }

 interface TokenSink {
  boolean validToken(String value);
  void saveToken(String value);
 }

 interface ConfigBridge {
  JSONObject snapshot();
  String validateAndSummarize(JSONObject proposed) throws Exception;
  void apply(JSONObject approved) throws Exception;
 }

 private static final int LIFETIME = 300;
 private final Main a;
 private final ExecutorService worker;
 private final Handler ui = new Handler(Looper.getMainLooper());
 private int generation;
 private PhoneSetupServer server;
 private JSONObject pending;
 private boolean showing, saving;
 private Listener listener;
 private TokenSink tokenSink;
 private ConfigBridge configBridge;
 private final Runnable timeout = () -> { if (showing && !saving) error("確認の時間が切れました。"); };

 PhoneSetup(Main activity, ExecutorService worker) {
  a = activity;
  this.worker = worker;
 }

 void setCallbacks(Listener listener, TokenSink tokenSink, ConfigBridge configBridge) {
  this.listener = listener;
  this.tokenSink = tokenSink;
  this.configBridge = configBridge;
 }

 private boolean visible() {
  return !a.isDestroyed() && !a.isFinishing() && a.foreground;
 }

 private void clear() {
  generation++;
  ui.removeCallbacks(timeout);
  if (server != null) { server.close(); server = null; }
  pending = null;
  showing = false;
 }

 void stop() {
  boolean wasShowing = showing;
  clear();
  if (wasShowing && listener != null && !a.isDestroyed()) listener.onClosed();
 }

 private void error(String message) {
  clear();
  if (visible() && listener != null) listener.onError(message);
 }

 private Inet4Address wifi() {
  ConnectivityManager manager = a.getSystemService(ConnectivityManager.class);
  if (manager == null) return null;
  Network network = manager.getActiveNetwork();
  if (network == null) return null;
  NetworkCapabilities caps = manager.getNetworkCapabilities(network);
  LinkProperties props = manager.getLinkProperties(network);
  if (caps == null || props == null || !caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) return null;
  for (LinkAddress entry : props.getLinkAddresses()) {
   InetAddress ip = entry.getAddress();
   if (ip instanceof Inet4Address && ip.isSiteLocalAddress()) return (Inet4Address) ip;
  }
  return null;
 }

 private static String safeScriptJson(JSONObject obj) {
  if (obj == null) return "{}";
  return obj.toString()
    .replace("<", "\\u003c")
    .replace(">", "\\u003e")
    .replace("&", "\\u0026")
    .replace("\u2028", "\\u2028")
    .replace("\u2029", "\\u2029");
 }

 private byte[] page() throws IOException {
  try (InputStream in = a.getAssets().open("phone.html"); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
   byte[] buf = new byte[8192];
   int n;
   while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
   String html = new String(out.toByteArray(), StandardCharsets.UTF_8);
   JSONObject snap = configBridge != null ? configBridge.snapshot() : new JSONObject();
   html = html.replace("/* INITIAL_STATE */", safeScriptJson(snap));
   return html.getBytes(StandardCharsets.UTF_8);
  }
 }

 enum Focus { DEFAULT, MUSE, PC, HOME }

 void open(Focus focus) {
  ui.post(() -> {
   if (!visible() || saving) return;
   clear();
   showing = true;
   int id = generation;
   worker.execute(() -> {
    try {
     Inet4Address address = wifi();
     if (address == null) {
      ui.post(() -> { if (id == generation) error("こはくを自宅の Wi-Fi に接続してください。"); });
      return;
     }
     PhoneSetupServer next = PhoneSetupServer.start(address, page(), LIFETIME, new PhoneSetupServer.Listener() {
      @Override public void received(String payload) {
       ui.post(() -> { if (id == generation && visible()) review(payload); });
      }
      @Override public void expired() {
       ui.post(() -> { if (id == generation) error("QR の有効期限が切れました。"); });
      }
     });
     ui.post(() -> {
      if (id != generation || !visible()) { next.close(); return; }
      server = next;
      String targetUrl = next.url() + (focus == Focus.MUSE ? ".muse" : focus == Focus.PC ? ".pc" : focus == Focus.HOME ? ".home" : "");
      if (listener != null) listener.onQrReady(targetUrl);
     });
    } catch (Exception e) {
     ui.post(() -> { if (id == generation) error("設定ページを開けません。Wi-Fi を確認してください。"); });
    }
   });
  });
 }

 private void review(String payload) {
  server = null;
  try {
   if (!payload.startsWith("KSET1|")) throw new IllegalArgumentException();
   byte[] json = Base64.getDecoder().decode(payload.substring(6));
   JSONObject proposed = new JSONObject(new String(json, StandardCharsets.UTF_8));
   if (proposed.length() == 0) throw new IllegalArgumentException();
   boolean hasMuseToken = proposed.has("museToken");
   if (hasMuseToken) {
    if (tokenSink == null || !tokenSink.validToken(proposed.optString("museToken", "")))
     throw new IllegalArgumentException();
   }
   String summary;
   if (configBridge != null) {
    summary = configBridge.validateAndSummarize(proposed);
   } else if (hasMuseToken && proposed.length() == 1) {
    summary = "Muse の SDK トークン\n保存後、Muse アプリで端末を追加します。";
   } else {
    throw new IllegalArgumentException();
   }
   if (summary == null || summary.trim().isEmpty()) throw new IllegalArgumentException();
   pending = proposed;
   if (listener != null) listener.onProposal(summary, hasMuseToken);
   ui.postDelayed(timeout, 90000);
  } catch (Exception e) {
   error("入力内容を確認して、もう一度お試しください。");
  }
 }

 void cancel() {
  ui.post(this::clear);
 }

 void approve() {
  ui.post(() -> {
   if (!visible() || saving) return;
   if (!showing || pending == null) {
    error("確認の有効期限が切れました。もう一度お試しください。");
    return;
   }
   JSONObject approved = pending;
   pending = null;
   saving = true;
   int id = generation;
   boolean hasMuseToken = approved.has("museToken");
   worker.execute(() -> {
    String problem = "";
    try {
     if (hasMuseToken) {
      if (tokenSink == null) throw new IllegalStateException();
      tokenSink.saveToken(approved.getString("museToken"));
     }
     if (configBridge != null) {
      configBridge.apply(approved);
     }
    } catch (IllegalArgumentException e) {
     problem = hasMuseToken ? "登録済みの場合は先に Muse の連携を解除してください。" : String.valueOf(e.getMessage());
    } catch (Exception e) {
     problem = "保存できませんでした。もう一度お試しください。";
    }
    final String failure = problem;
    ui.post(() -> {
     saving = false;
     if (id != generation || !visible()) return;
     if (!failure.isEmpty()) { error(failure); return; }
     clear();
     if (listener != null) listener.onSaved(hasMuseToken);
    });
   });
  });
 }
}
