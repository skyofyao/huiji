package android.content;
public class Context {
 public static final String AUDIO_SERVICE="audio"; public static final int RECEIVER_NOT_EXPORTED=4;
 public android.media.AudioManager audioManager=new android.media.AudioManager();
 public Object getSystemService(String key){return audioManager;}
 public void registerReceiver(BroadcastReceiver r,IntentFilter f){} public void registerReceiver(BroadcastReceiver r,IntentFilter f,int flags){}
 public void unregisterReceiver(BroadcastReceiver r){} public void startActivity(Intent i){}
 public Context getApplicationContext(){return this;}
 public android.content.res.Resources getResources(){return new android.content.res.Resources();}
}
