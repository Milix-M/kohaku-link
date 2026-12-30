package jp.kohaku.roomlink;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.KeyguardManager;
import android.app.NotificationManager;
import android.app.admin.DevicePolicyManager;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;

/** Pure Android Native entry point for Kohaku Link (kiosk-ready, WebView-free). */
public class Main extends Activity {
 boolean foreground;
 boolean inRoom = true;
 final EchoPlatform echo = new EchoPlatform(this);
 private NativeHost app;
 private final Handler ui = new Handler(Looper.getMainLooper());
 private final Runnable rehideBars = this::immersive;

 boolean has(String permission) {
  return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
 }

 boolean isKioskMode() {
  return getPreferences(MODE_PRIVATE).getBoolean("kioskMode", true);
 }

 void setKioskMode(boolean enabled) {
  getPreferences(MODE_PRIVATE).edit().putBoolean("kioskMode", enabled).apply();
  if (enabled) {
   immersive();
   syncLockTask();
  } else {
   stopLockTaskSafely();
  }
 }

 boolean isDefaultHome() {
  Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
  ResolveInfo info = getPackageManager().resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY);
  return info != null && info.activityInfo != null && getPackageName().equals(info.activityInfo.packageName);
 }

 void openHomeSettings() {
  stopLockTaskSafely();
  try {
   startActivity(new Intent(Settings.ACTION_HOME_SETTINGS));
  } catch (RuntimeException e) {
   openSystemSettings();
  }
 }

 void openSystemSettings() {
  stopLockTaskSafely();
  try {
   startActivity(new Intent(Settings.ACTION_SETTINGS));
  } catch (RuntimeException ignored) {}
 }

 private void syncLockTask() {
  if (!isKioskMode() || !foreground) return;
  try {
   DevicePolicyManager dpm = getSystemService(DevicePolicyManager.class);
   ActivityManager am = getSystemService(ActivityManager.class);
   if (dpm != null && dpm.isLockTaskPermitted(getPackageName())
     && am != null && am.getLockTaskModeState() == ActivityManager.LOCK_TASK_MODE_NONE) {
    startLockTask();
   }
  } catch (RuntimeException ignored) {}
 }

 private void stopLockTaskSafely() {
  try {
   ActivityManager am = getSystemService(ActivityManager.class);
   if (am != null && am.getLockTaskModeState() != ActivityManager.LOCK_TASK_MODE_NONE) {
    stopLockTask();
   }
  } catch (RuntimeException ignored) {}
 }

 void applyRotation(String mode) {
  int orientation = "portrait".equals(mode) ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT :
    "landscape".equals(mode) ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE :
    ActivityInfo.SCREEN_ORIENTATION_FULL_USER;
  if (getRequestedOrientation() != orientation) setRequestedOrientation(orientation);
 }

 void immersive() {
  ui.removeCallbacks(rehideBars);
  if (Build.VERSION.SDK_INT >= 31) {
   WindowInsetsController bars = getWindow().getInsetsController();
   if (bars != null) {
    bars.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
    bars.hide(WindowInsets.Type.systemBars());
    return;
   }
  }
  @SuppressWarnings("deprecation")
  int flags = View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY |
    View.SYSTEM_UI_FLAG_FULLSCREEN |
    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION |
    View.SYSTEM_UI_FLAG_LAYOUT_STABLE |
    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN |
    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION;
  @SuppressWarnings("deprecation")
  View decor = getWindow().getDecorView();
  decor.setSystemUiVisibility(flags);
 }

 @Override
 protected void onCreate(Bundle savedInstanceState) {
  super.onCreate(savedInstanceState);
  setShowWhenLocked(true);
  setTurnScreenOn(true);
  getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
  KeyguardManager km = getSystemService(KeyguardManager.class);
  if (km != null && km.isKeyguardLocked()) {
   try { km.requestDismissKeyguard(this, null); } catch (RuntimeException ignored) {}
  }
  getPreferences(MODE_PRIVATE).edit()
    .putBoolean("standalone", true)
    .putBoolean("wakeInRoom", true)
    .apply();
  applyRotation(getPreferences(MODE_PRIVATE).getString("orientation", "auto"));
  immersive();
  @SuppressWarnings("deprecation")
  View decor = getWindow().getDecorView();
  decor.setOnSystemUiVisibilityChangeListener(vis -> {
   if (foreground && isKioskMode() && (vis & View.SYSTEM_UI_FLAG_FULLSCREEN) == 0) {
    ui.removeCallbacks(rehideBars);
    ui.postDelayed(rehideBars, 2500L);
   }
  });
  echo.create();
  app = NativeHost.create(this);
  app.onCreate();
 }

 @Override
 public void onWindowFocusChanged(boolean focus) {
  super.onWindowFocusChanged(focus);
  if (focus) immersive();
  if (app != null) app.onWindowFocusChanged(focus);
 }

 @Override
 public boolean onKeyDown(int keyCode, KeyEvent event) {
  if (isKioskMode() && keyCode == KeyEvent.KEYCODE_APP_SWITCH) return true;
  return super.onKeyDown(keyCode, event);
 }

 @Override
 public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
  super.onRequestPermissionsResult(code, permissions, results);
  if (app != null) app.onRequestPermissionsResult(code, permissions, results);
 }

 @Override
 public void onBackPressed() {
  if (app != null && app.onBackPressed()) return;
  if (!isKioskMode()) super.onBackPressed();
 }

 @Override
 protected void onResume() {
  super.onResume();
  foreground = true;
  immersive();
  syncLockTask();
  NotificationManager nm = getSystemService(NotificationManager.class);
  if (nm != null) nm.cancel(WakeService.BOOT);
  echo.resume();
  WakeService.sync(this);
  if (app != null) app.onResume();
 }

 @Override
 protected void onPause() {
  foreground = false;
  ui.removeCallbacks(rehideBars);
  echo.pause();
  if (app != null) app.onPause();
  WakeService.sync(this);
  super.onPause();
 }

 @Override
 protected void onDestroy() {
  ui.removeCallbacks(rehideBars);
  if (app != null) app.onDestroy();
  echo.destroy();
  super.onDestroy();
 }
}
