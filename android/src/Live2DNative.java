package jp.kohaku.roomlink;

import android.content.res.AssetManager;
import android.util.Log;

/** JNI bridge to libkohaku_live2d.so (Cubism 4 Core + OpenGL ES 2.0). */
public final class Live2DNative {
 private static final boolean AVAILABLE = load();

 private static boolean load() {
  try {
   System.loadLibrary("kohaku_live2d");
   return true;
  } catch (UnsatisfiedLinkError | SecurityException e) {
   Log.e("KohakuL2D", "Failed to load libkohaku_live2d: " + e.getMessage());
   return false;
  }
 }

 public static boolean isAvailable() {
  return AVAILABLE;
 }

 public static native long create(AssetManager assets, String assetPath);
 public static native void destroy(long handle);
 public static native boolean initGl(long handle, int textureId, int width, int height);
 public static native void resize(long handle, int width, int height);
 public static native int findParam(long handle, String paramName);
 public static native void applyParams(long handle, int[] indices, float[] values);
 public static native void render(long handle, float scale, float offsetX, float offsetY);
}
