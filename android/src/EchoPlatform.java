package jp.kohaku.roomlink;

import android.Manifest;
import android.app.ActivityManager;
import android.content.*;
import android.hardware.*;
import android.media.*;
import android.net.*;
import android.os.*;
import android.provider.Settings;
import org.json.JSONObject;
import java.util.concurrent.*;

/** Audio controls, read-only device status and ambient light sensing. */
final class EchoPlatform implements SensorEventListener {
 private final Main a;
 private final Handler ui = new Handler(Looper.getMainLooper());
 final PhoneSetup phone;
 final ExecutorService worker = Executors.newSingleThreadExecutor();
 private final long started = SystemClock.elapsedRealtime();
 private SharedPreferences prefs;
 private SensorManager sensors;
 private Sensor light;
 private AudioManager audio;
 private AudioFocusRequest focus;
 private boolean ducked, subscribed;
 private volatile boolean active;
 private final AmbientLight ambient = new AmbientLight();

 EchoPlatform(Main activity) {
  a = activity;
  phone = new PhoneSetup(activity, worker);
 }

 void create() {
  prefs = a.getSharedPreferences("echo_display", Context.MODE_PRIVATE);
  audio = a.getSystemService(AudioManager.class);
  sensors = a.getSystemService(SensorManager.class);
  if (sensors != null) light = sensors.getDefaultSensor(Sensor.TYPE_LIGHT);
  focus = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
    .setAudioAttributes(new AudioAttributes.Builder()
      .setUsage(AudioAttributes.USAGE_ASSISTANT)
      .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
    .setOnAudioFocusChangeListener(change -> { if (change == AudioManager.AUDIOFOCUS_LOSS) ducked = false; }, ui)
    .setAcceptsDelayedFocusGain(false).build();
 }

 void resume() {
  active = true;
  watchLight();
 }

 void pause() {
  active = false;
  phone.stop();
  unduck();
  watchLight();
 }

 void destroy() {
  active = false;
  phone.stop();
  unduck();
  watchLight();
  worker.shutdownNow();
  ui.removeCallbacksAndMessages(null);
 }

 private void unduck() {
  if (!ducked) return;
  ducked = false;
  try { audio.abandonAudioFocusRequest(focus); } catch (RuntimeException ignored) {}
 }

 void duck(boolean on) {
  ui.post(() -> {
   if (!on || !active || !prefs.getBoolean("duck", true)) { unduck(); return; }
   if (ducked) return;
   try { ducked = audio.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED; }
   catch (RuntimeException ignored) {}
  });
 }

 int volumePercent(int value) {
  if (value < 0 || value > 100) return -1;
  try {
   int max = Math.max(1, audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
   audio.setStreamVolume(AudioManager.STREAM_MUSIC, Math.round(value * max / 100f), 0);
   return volume();
  } catch (RuntimeException e) {
   return -1;
  }
 }

 void audioOptions(int gain, boolean duck) {
  if (gain < -6 || gain > 9 || gain % 3 != 0) return;
  prefs.edit().putInt("gain", gain).putBoolean("duck", duck).apply();
  if (!duck) ui.post(this::unduck);
 }

 int gainDb() {
  return prefs != null ? prefs.getInt("gain", 0) : 0;
 }

 boolean isDuckEnabled() {
  return prefs == null || prefs.getBoolean("duck", true);
 }

 boolean isDarkRoom() {
  return ambient.isDark(SystemClock.elapsedRealtime());
 }

 private void watchLight() {
  if (!active) {
   if (subscribed) sensors.unregisterListener(this);
   subscribed = false;
   ambient.reset();
  } else if (!subscribed && light != null) {
   try { subscribed = sensors.registerListener(this, light, SensorManager.SENSOR_DELAY_NORMAL, ui); }
   catch (RuntimeException ignored) {}
  }
 }

 @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {}

 @Override public void onSensorChanged(SensorEvent event) {
  if (!subscribed || event.sensor != light || !active || event.values.length == 0) return;
  ambient.observe(event.values[0], SystemClock.elapsedRealtime());
 }

 int volume() {
  return Math.round(100f * audio.getStreamVolume(AudioManager.STREAM_MUSIC)
    / Math.max(1, audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)));
 }

 int displayBrightness() {
  return Math.round(Settings.System.getInt(a.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, 128) * 100f / 255);
 }

 JSONObject status() {
  JSONObject d = new JSONObject();
  try {
   ActivityManager.MemoryInfo info = new ActivityManager.MemoryInfo();
   a.getSystemService(ActivityManager.class).getMemoryInfo(info);
   ConnectivityManager cm = a.getSystemService(ConnectivityManager.class);
   d.put("free", info.availMem / 1048576).put("total", info.totalMem / 1048576);
   d.put("uptime", SystemClock.elapsedRealtime() / 1000)
     .put("appSeconds", (SystemClock.elapsedRealtime() - started) / 1000);
   d.put("version", a.getPackageManager().getPackageInfo(a.getPackageName(), 0).versionName);
   d.put("network", cm != null && cm.getActiveNetwork() != null).put("local", true);
   d.put("microphone", a.has(Manifest.permission.RECORD_AUDIO) && !audio.isMicrophoneMute());
   d.put("light", light != null).put("lux", ambient.lux())
     .put("brightness", displayBrightness()).put("volume", volume());
   d.put("darkRoom", isDarkRoom()).put("brightnessMode", "system");
   d.put("duck", isDuckEnabled()).put("gain", gainDb());
  } catch (Exception ignored) {}
  return d;
 }
}
