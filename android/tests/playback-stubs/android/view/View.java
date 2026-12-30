package android.view;
public class View { public static final int VISIBLE=0,INVISIBLE=4,GONE=8; protected final android.content.Context context; private boolean enabled=true; private int visibility; private OnClickListener click;
 public View(android.content.Context c){context=c;} public android.content.Context getContext(){return context;} public void setVisibility(int v){visibility=v;} public int getVisibility(){return visibility;}
 public void setEnabled(boolean b){enabled=b;} public boolean isEnabled(){return enabled;} public void setPadding(int a,int b,int c,int d){} public void setBackgroundColor(int c){} public void setBackground(Object d){}
 public void setContentDescription(CharSequence c){} public void setLayoutParams(ViewGroup.LayoutParams p){} public void setOnClickListener(OnClickListener l){click=l;} public boolean performClick(){if(click!=null&&enabled){click.onClick(this);return true;}return false;}
 public boolean isAttachedToWindow(){return true;} public interface OnClickListener {void onClick(View v);}
 public void setElevation(float f){}
}
