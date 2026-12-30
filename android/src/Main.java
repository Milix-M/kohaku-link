package jp.kohaku.roomlink;

import android.app.Activity;
import android.app.NotificationManager;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;

/** Pure Android Native entry point for Kohaku Link (WebView-free). */
public class Main extends Activity {
 boolean foreground;
 boolean inRoom = true;
 final EchoPlatform echo = new EchoPlatform(this);
 private NativeHost app;

 boolean has(String permission) {
  return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
 }

 void applyRotation(String mode) {
  int orientation = "portrait".equals(mode) ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT :
    "landscape".equals(mode) ? ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE :
    ActivityInfo.SCREEN_ORIENTATION_FULL_USER;
  if (getRequestedOrientation() != orientation) setRequestedOrientation(orientation);
 }

 void immersive() {
  if (Build.VERSION.SDK_INT >= 31) {
   WindowInsetsController bars = getWindow().getInsetsController();
   if (bars != null) {
    bars.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
    bars.hide(WindowInsets.Type.systemBars());
    return;
   }
  }
  getWindow().getDecorView().setSystemUiVisibility(
    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY |
    View.SYSTEM_UI_FLAG_FULLSCREEN |
    View.SYSTEM_UI_FLAG_HIDE_NAVIGATION |
    View.SYSTEM_UI_FLAG_LAYOUT_STABLE |
    View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN |
    View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);
 }

 @Override
 protected void onCreate(Bundle savedInstanceState) {
  super.onCreate(savedInstanceState);
  getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
  getPreferences(MODE_PRIVATE).edit()
    .putBoolean("standalone", true)
    .putBoolean("wakeInRoom", true)
    .apply();
  applyRotation(getPreferences(MODE_PRIVATE).getString("orientation", "auto"));
  immersive();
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
 public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
  super.onRequestPermissionsResult(code, permissions, results);
  if (app != null) app.onRequestPermissionsResult(code, permissions, results);
 }

 @Override
 public void onBackPressed() {
  if (app != null && app.onBackPressed()) return;
  // Stay in Kohaku standalone mode on Echo Show 5 instead of exiting or switching modes.
 }

 @Override
 protected void onResume() {
  super.onResume();
  foreground = true;
  immersive();
  NotificationManager nm = getSystemService(NotificationManager.class);
  if (nm != null) nm.cancel(WakeService.BOOT);
  echo.resume();
  WakeService.sync(this);
  if (app != null) app.onResume();
 }

 @Override
 protected void onPause() {
  foreground = false;
  echo.pause();
  if (app != null) app.onPause();
  WakeService.sync(this);
  super.onPause();
 }

 @Override
 protected void onDestroy() {
  if (app != null) app.onDestroy();
  echo.destroy();
  super.onDestroy();
 }
}
