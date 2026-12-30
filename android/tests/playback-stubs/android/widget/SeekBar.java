package android.widget;
public class SeekBar extends android.view.View {private int progress,max=100;public OnSeekBarChangeListener listener; public SeekBar(android.content.Context c){super(c);} public void setMax(int m){max=m;} public int getMax(){return max;} public void setProgress(int n){progress=n;if(listener!=null)listener.onProgressChanged(this,n,false);}public int getProgress(){return progress;}public void setOnSeekBarChangeListener(OnSeekBarChangeListener l){listener=l;}
 public void userStart(){listener.onStartTrackingTouch(this);} public void userChange(int p){progress=p;listener.onProgressChanged(this,p,true);} public void userStop(){listener.onStopTrackingTouch(this);}
 public interface OnSeekBarChangeListener{void onProgressChanged(SeekBar bar,int p,boolean fromUser);void onStartTrackingTouch(SeekBar bar);void onStopTrackingTouch(SeekBar bar);}
}
