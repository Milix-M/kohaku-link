package jp.kohaku.roomlink;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;

/** Auto-launch Kohaku Link in kiosk/resident mode on boot or package update. */
public final class BootReceiver extends BroadcastReceiver {
 @Override public void onReceive(Context context,Intent intent){
  String action=intent==null?null:intent.getAction();
  if(!Intent.ACTION_BOOT_COMPLETED.equals(action)&&!Intent.ACTION_MY_PACKAGE_REPLACED.equals(action))return;
  SharedPreferences prefs=WakeService.prefs(context);
  if(!prefs.getBoolean("wakeBoot",true))return;
  if(!WakeService.open(context))WakeService.bootNotification(context);
 }
}
