package jp.kohaku.roomlink;

import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.os.SystemClock;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.util.Base64;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.*;
import java.util.concurrent.*;
import javax.crypto.*;
import javax.crypto.spec.*;
import javax.net.ssl.HttpsURLConnection;
import org.json.*;

/** Native encrypted store and HTTPS client for OpenAI, Open-Meteo 7-day forecast, and SwitchBot. */
final class EchoOnline {
 interface NetworkListener {
  void onNetworkAvailable();
 }

 private static final String ALIAS = "KohakuEchoOnline1";
 private final Main owner;
 private SharedPreferences prefs;
 private final ExecutorService workers = Executors.newFixedThreadPool(3);
 private volatile boolean foreground, destroyed;
 private final EchoApi.Chat chat = new EchoApi.Chat();
 private ConnectivityManager manager;
 private volatile int revision;
 private volatile NetworkListener netListener;
 private final ConnectivityManager.NetworkCallback network = new ConnectivityManager.NetworkCallback() {
  @Override public void onAvailable(Network n) {
   NetworkListener l = netListener;
   if (l != null) owner.runOnUiThread(l::onNetworkAvailable);
  }
 };

 EchoOnline(Main activity) { owner = activity; }
 void setNetworkListener(NetworkListener l) { netListener = l; }

 void create() {
  prefs = owner.getSharedPreferences("echoOnline", Context.MODE_PRIVATE);
  try {
   manager = owner.getSystemService(ConnectivityManager.class);
   if (manager != null) manager.registerDefaultNetworkCallback(network);
  } catch (RuntimeException e) { manager = null; }
 }

 void resume() { foreground = true; }
 void pause() { foreground = false; }

 void destroy() {
  destroyed = true;
  if (manager != null) try { manager.unregisterNetworkCallback(network); } catch (RuntimeException ignored) {}
  workers.shutdownNow();
  chat.reset();
 }

 private static KeyStore keyStore() throws Exception {
  KeyStore ks = KeyStore.getInstance("AndroidKeyStore");
  ks.load(null);
  return ks;
 }

 synchronized void configure(JSONObject patch) {
  try {
   JSONObject next = EchoApi.merge(read("options"), patch);
   String box = seal("options", next);
   if (!prefs.edit().putString("options", box).commit()) throw new IOException();
   revision++;
   chat.reset();
  } catch (IllegalArgumentException e) { throw e; }
  catch (Exception e) { throw new IllegalStateException("端末の保護された設定を保存できません。"); }
 }

 private JSONObject read(String name) throws Exception {
  String value = prefs.getString(name, "");
  if (value.isEmpty()) return new JSONObject();
  byte[] raw = Base64.decode(value, Base64.NO_WRAP);
  if (raw.length < 28) throw new IOException();
  Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
  cipher.init(Cipher.DECRYPT_MODE, keyStore().getKey(ALIAS, null), new GCMParameterSpec(128, raw, 0, 12));
  cipher.updateAAD(name.getBytes(StandardCharsets.UTF_8));
  return new JSONObject(new String(cipher.doFinal(raw, 12, raw.length - 12), StandardCharsets.UTF_8));
 }

 private String seal(String name, JSONObject data) throws Exception {
  KeyStore store = keyStore();
  SecretKey key = (SecretKey) store.getKey(ALIAS, null);
  if (key == null) {
   KeyGenerator gen = KeyGenerator.getInstance("AES", "AndroidKeyStore");
   gen.init(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
     .setKeySize(256).setBlockModes("GCM").setEncryptionPaddings("NoPadding").build());
   key = gen.generateKey();
  }
  Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
  cipher.init(Cipher.ENCRYPT_MODE, key);
  cipher.updateAAD(name.getBytes(StandardCharsets.UTF_8));
  ByteArrayOutputStream out = new ByteArrayOutputStream();
  if (cipher.getIV().length != 12) throw new IOException();
  out.write(cipher.getIV());
  out.write(cipher.doFinal(data.toString().getBytes(StandardCharsets.UTF_8)));
  return Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP);
 }

 synchronized JSONObject status() throws Exception {
  JSONObject config = read("options");
  JSONObject view = EchoApi.safeView(config);
  view.put("canChat", true);
  if (config.optBoolean("weatherEnabled")) {
   JSONObject cache = null;
   try { cache = read("forecast"); } catch (Exception ignored) {}
   if (cache != null && cache.optString("city").equals(config.optString("city"))) view.put("forecast", cache);
  }
  return view;
 }

 void forgetChat() { chat.reset(); }

 private EchoApi.Transport transport() {
  final int ver = revision;
  return new EchoApi.Transport() {
   @Override public JSONObject request(String url, JSONObject body, Map<String, String> headers) throws Exception {
    if (destroyed || ver != revision) throw new InterruptedIOException();
    HttpsURLConnection c = (HttpsURLConnection) new URL(url).openConnection();
    try {
     c.setConnectTimeout(6500);
     c.setReadTimeout(url.startsWith(EchoApi.AI) ? 23000 : 8500);
     c.setInstanceFollowRedirects(false);
     c.setUseCaches(false);
     c.setRequestProperty("Accept", "application/json");
     for (Map.Entry<String, String> h : headers.entrySet()) c.setRequestProperty(h.getKey(), h.getValue());
     if (body != null) {
      byte[] data = body.toString().getBytes(StandardCharsets.UTF_8);
      c.setDoOutput(true);
      c.setRequestMethod("POST");
      c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
      c.setFixedLengthStreamingMode(data.length);
      try (OutputStream stream = c.getOutputStream()) { stream.write(data); }
     }
     int code = c.getResponseCode();
     if (code != 200) throw EchoApi.httpError(url, code);
     ByteArrayOutputStream bytes = new ByteArrayOutputStream();
     byte[] buffer = new byte[4096];
     try (InputStream stream = c.getInputStream()) {
      for (int n; (n = stream.read(buffer)) != -1; ) {
       if (bytes.size() + n > 524288) throw new IOException();
       bytes.write(buffer, 0, n);
      }
     }
     return new JSONObject(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
    } finally { c.disconnect(); }
   }

   @Override public boolean confirm(String appliance, String name, boolean on) throws Exception {
    if (!foreground || destroyed || ver != revision) return false;
    CompletableFuture<Boolean> answer = new CompletableFuture<>();
    final AlertDialog[] holder = new AlertDialog[1];
    owner.runOnUiThread(() -> {
     if (!foreground || destroyed || ver != revision) { answer.complete(false); return; }
     String target = appliance.equals(name) ? appliance : appliance + "（" + name + "）";
     holder[0] = new AlertDialog.Builder(owner)
       .setTitle("SwitchBot")
       .setMessage(target + "を" + (on ? "つけますか？" : "消しますか？"))
       .setPositiveButton(on ? "つける" : "消す", (d, w) -> answer.complete(true))
       .setNegativeButton("キャンセル", (d, w) -> answer.complete(false))
       .setOnCancelListener(d -> answer.complete(false))
       .create();
     holder[0].show();
    });
    try { return answer.get(24, TimeUnit.SECONDS); }
    catch (TimeoutException e) { answer.complete(false); return false; }
    finally {
     owner.runOnUiThread(() -> { if (holder[0] != null) holder[0].dismiss(); });
    }
   }
  };
 }

 JSONObject refreshForecast() throws Exception {
  JSONObject config = read("options");
  JSONObject value = EchoApi.forecast(transport(), config);
  synchronized (this) {
   prefs.edit().putString("forecast", seal("forecast", value)).apply();
  }
  return value;
 }

 String answerOpenAi(String line) throws Exception {
  JSONObject config = read("options");
  Object res = chat.answer(transport(), config, line, SystemClock.elapsedRealtime());
  return res instanceof String ? (String) res : null;
 }

 String controlSwitch(String device, boolean on) throws Exception {
  return EchoApi.control(transport(), read("options"), device, on);
 }

 JSONArray listSwitchDevices() throws Exception {
  return EchoApi.list(transport(), read("options"));
 }
}
