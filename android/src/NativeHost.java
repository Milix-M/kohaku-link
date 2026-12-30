package jp.kohaku.roomlink;

/** Lifecycle bridge from Main Activity (Java) to NativeApp (Kotlin). */
interface NativeHost {
 static NativeHost create(Main activity) {
  try {
   return (NativeHost) Class.forName("jp.kohaku.roomlink.NativeApp")
     .getConstructor(Main.class).newInstance(activity);
  } catch (ReflectiveOperationException e) {
   throw new RuntimeException("Failed to start NativeApp", e);
  }
 }
 void onCreate();
 void onResume();
 void onPause();
 void onDestroy();
 void onWindowFocusChanged(boolean focus);
 void onRequestPermissionsResult(int code, String[] permissions, int[] results);
 boolean onBackPressed();
}
