package jp.kohaku.roomlink;

import android.Manifest;
import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.ActivityManager;
import android.content.*;
import android.hardware.*;
import android.media.*;
import android.net.*;
import android.os.*;
import android.provider.Settings;
import android.view.WindowManager;
import android.view.animation.AccelerateDecelerateInterpolator;
import org.json.JSONObject;
import java.util.Calendar;
import java.util.concurrent.*;

/** Native platform controls: smooth auto-dimming, audio focus ducking, volume, brightness, status. */
final class EchoPlatform implements SensorEventListener {
 interface Listener {
  void onBrightnessResult(String message);
  void onStateChanged();
 }

 private final Main a;
 private final Handler ui = new Handler(Looper.getMainLooper());
 final EchoOnline online;
 final PhoneSetup phone;
 final ExecutorService worker = Executors.newSingleThreadExecutor();
 private final long started = SystemClock.elapsedRealtime();
 private SharedPreferences prefs;
 private SensorManager sensors;
 private Sensor light;
 private AudioManager audio;
 private AudioFocusRequest focus;
 private boolean ducked, subscribed;
 private volatile boolean active, closed;
 private volatile int lux = -1;
 private volatile float override = -1f;
 private ValueAnimator dimmer;
 private float targetOverride = -1f;
 private int lastBand = -1, nextBand = -1, delayedBrightness = -1;
 private long deadline = 0;
 private boolean grantedScreen;
 private volatile Listener listener;

 EchoPlatform(Main activity) {
  a = activity;
  online = new EchoOnline(activity);
  phone = new PhoneSetup(activity, online, worker);
 }

 void setListener(Listener l) {
  listener = l;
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
  online.create();
 }

 void resume() {
  active = true;
  online.resume();
  watchLight();
  if (grantedScreen) {
   int value = delayedBrightness;
   boolean valid = SystemClock.elapsedRealtime() <= deadline;
   cancelBrightness();
   if (valid && value >= 0) {
    String msg = Settings.System.canWrite(a) ? writeBrightness(value) : "許可されなかったので明るさは変えませんでした。";
    Listener l = listener;
    if (l != null) l.onBrightnessResult(msg);
   }
  }
  Listener l = listener;
  if (l != null) l.onStateChanged();
 }

 void pause() {
  active = false;
  phone.stop();
  online.pause();
  unduck();
  watchLight();
 }

 void destroy() {
  closed = true;
  active = false;
  cancelDimmer();
  phone.stop();
  unduck();
  watchLight();
  online.destroy();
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

 private void cancelBrightness() {
  grantedScreen = false;
  deadline = 0;
  delayedBrightness = -1;
 }

 String setBrightnessPercent(int pct) {
  if (pct < 0 || pct > 100) return "0から100の間で指定してね。";
  if (Settings.System.canWrite(a)) {
   String res = writeBrightness(pct);
   Listener l = listener;
   if (l != null) ui.post(l::onStateChanged);
   return res;
  }
  ui.post(() -> {
   if (!active || grantedScreen) return;
   Intent settings = new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.fromParts("package", a.getPackageName(), null));
   delayedBrightness = pct;
   grantedScreen = true;
   deadline = SystemClock.elapsedRealtime() + 120000;
   try { a.startActivity(settings); }
   catch (RuntimeException e) {
    cancelBrightness();
    Listener l = listener;
    if (l != null) l.onBrightnessResult("設定画面を開けませんでした。");
   }
  });
  return "明るさを変えるには、システム設定の変更を許可してね。";
 }

 private String writeBrightness(int pct) {
  ContentResolver cr = a.getContentResolver();
  try {
   int level = Math.max(1, Math.round(255 * pct / 100f));
   if (Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, level)
     && Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)) {
    prefs.edit().putBoolean("dim", false).apply();
    ui.post(this::watchLight);
    return "画面の明るさを" + pct + "パーセントにしたよ。";
   }
  } catch (RuntimeException ignored) {}
  return "画面の明るさを変更できませんでした。";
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

 void autoLight(boolean enabled) {
  prefs.edit().putBoolean("dim", enabled).apply();
  ui.post(this::watchLight);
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

 boolean isAutoLight() {
  return prefs != null && prefs.getBoolean("dim", false);
 }

 boolean canWriteSettings() {
  return Settings.System.canWrite(a);
 }

 private void cancelDimmer() {
  if (dimmer != null) { dimmer.cancel(); dimmer = null; }
 }

 private void applyWindowLevel(float value) {
  if (closed) return;
  WindowManager.LayoutParams lp = a.getWindow().getAttributes();
  lp.screenBrightness = value;
  a.getWindow().setAttributes(lp);
  override = value;
 }

 private float systemLevel() {
  return Math.max(0.02f, Math.min(1f, Settings.System.getInt(a.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, 128) / 255f));
 }

 private void windowLevel(float value) {
  if (closed) return;
  if (targetOverride == value && (dimmer != null || override == value)) return;
  targetOverride = value;
  cancelDimmer();
  if (!active) { applyWindowLevel(value); return; }
  float start = override >= 0f ? override : systemLevel();
  float end = value >= 0f ? value : systemLevel();
  if (Math.abs(end - start) < 0.01f) { applyWindowLevel(value); return; }
  final float finalValue = value;
  ValueAnimator anim = ValueAnimator.ofFloat(start, end);
  anim.setDuration(end > start ? 1200L : 900L);
  anim.setInterpolator(new AccelerateDecelerateInterpolator());
  anim.addUpdateListener(v -> applyWindowLevel((Float) v.getAnimatedValue()));
  anim.addListener(new AnimatorListenerAdapter() {
   private boolean cancelled;
   @Override public void onAnimationCancel(Animator animation) { cancelled = true; }
   @Override public void onAnimationEnd(Animator animation) {
    if (dimmer == animation) dimmer = null;
    if (!cancelled && !closed) applyWindowLevel(finalValue);
   }
  });
  dimmer = anim;
  anim.start();
 }

 private final Runnable useTime = new Runnable() {
  public void run() {
   if (!active || !prefs.getBoolean("dim", false) || lux >= 0) return;
   int hour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY);
   windowLevel(hour >= 23 || hour < 7 ? .075f : -1f);
   ui.postDelayed(this, 60000);
  }
 };

 private final Runnable adjust = () -> {
  if (!active || nextBand < 0 || !prefs.getBoolean("dim", false)) return;
  lastBand = nextBand;
  windowLevel(new float[]{.045f, .16f, .43f, .72f, 1f}[lastBand]);
 };

 private void watchLight() {
  boolean needed = active && prefs != null && prefs.getBoolean("dim", false);
  if (needed && (subscribed || lux != -1)) return;
  ui.removeCallbacks(useTime);
  ui.removeCallbacks(adjust);
  if (subscribed && sensors != null) sensors.unregisterListener(this);
  subscribed = false;
  lastBand = nextBand = lux = -1;
  if (!needed) { windowLevel(-1f); return; }
  if (light != null) {
   try { subscribed = sensors.registerListener(this, light, SensorManager.SENSOR_DELAY_NORMAL, ui); }
   catch (RuntimeException ignored) {}
  }
  ui.postDelayed(useTime, subscribed ? 3500 : 0);
 }

 @Override public void onAccuracyChanged(Sensor sensor, int accuracy) {}

 @Override public void onSensorChanged(SensorEvent event) {
  if (!subscribed || event.sensor != light || !active || event.values.length == 0) return;
  float x = event.values[0];
  if (!Float.isFinite(x) || x < 0) return;
  lux = Math.round(x);
  int[] edges = {4, 24, 120, 450};
  int band = lastBand < 0 ? 0 : lastBand;
  while (band < 4 && x >= edges[band] * (lastBand < 0 ? 1 : 1.18f)) band++;
  while (band > 0 && x < edges[band - 1] * .80f) band--;
  if (band == nextBand) return;
  nextBand = band;
  ui.removeCallbacks(adjust);
  if (lastBand != band) ui.postDelayed(adjust, lastBand < 0 ? 300 : band < lastBand ? 5000 : 1800);
 }

 int volume() {
  return Math.round(100f * audio.getStreamVolume(AudioManager.STREAM_MUSIC)
    / Math.max(1, audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)));
 }

 int displayBrightness() {
  if (override >= 0) return Math.round(override * 100);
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
   d.put("light", light != null).put("lux", lux)
     .put("brightness", displayBrightness()).put("volume", volume());
   d.put("write", Settings.System.canWrite(a)).put("dim", isAutoLight());
   d.put("duck", isDuckEnabled()).put("gain", gainDb());
  } catch (Exception ignored) {}
  return d;
 }
}
