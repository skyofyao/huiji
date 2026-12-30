package com.skyofyao.huiji;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.drawable.GradientDrawable;
import android.media.ExifInterface;
import android.view.View;
import android.view.WindowInsets;
import android.widget.*;
import java.io.File;
import java.time.Instant;
import java.util.Locale;

final class Ui {
    static final int GREEN=Color.rgb(40,89,76), INK=Color.rgb(35,60,53), MUTED=Color.rgb(117,133,116), BG=Color.rgb(246,247,243), LINE=Color.rgb(225,231,218);
    static int dp(Context c,float n){return Math.round(n*c.getResources().getDisplayMetrics().density);}
    static LinearLayout column(Context c){LinearLayout v=new LinearLayout(c);v.setOrientation(LinearLayout.VERTICAL);return v;}
    static LinearLayout row(Context c){LinearLayout v=new LinearLayout(c);v.setOrientation(LinearLayout.HORIZONTAL);v.setGravity(android.view.Gravity.CENTER_VERTICAL);return v;}
    static TextView text(Context c,String value,int sp,int color){TextView v=new TextView(c);v.setText(value);v.setTextSize(sp);v.setTextColor(color);v.setLineSpacing(dp(c,3),1);return v;}
    static GradientDrawable bg(int color,float radius,Context c){GradientDrawable d=new GradientDrawable();d.setColor(color);d.setCornerRadius(dp(c,radius));return d;}
    static LinearLayout card(Context c){LinearLayout v=column(c);v.setPadding(dp(c,17),dp(c,17),dp(c,17),dp(c,17));GradientDrawable d=bg(Color.WHITE,12,c);d.setStroke(dp(c,1),LINE);v.setBackground(d);LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(-1,-2);p.bottomMargin=dp(c,15);v.setLayoutParams(p);return v;}
    static Button button(Context c,String label,boolean primary,Runnable action){Button b=new Button(c);b.setText(label);b.setTextSize(13);b.setAllCaps(false);b.setTextColor(primary?Color.WHITE:GREEN);b.setMinHeight(dp(c,46));b.setMinimumWidth(0);b.setPadding(dp(c,11),dp(c,3),dp(c,11),dp(c,3));GradientDrawable d=bg(primary?GREEN:Color.rgb(235,241,231),8,c);b.setBackground(d);b.setOnClickListener(v->action.run());return b;}
    static void gap(LinearLayout v,int dp){View g=new View(v.getContext());v.addView(g,new LinearLayout.LayoutParams(1,dp(v.getContext(),dp)));}
    static void equal(LinearLayout row,View v){LinearLayout.LayoutParams p=new LinearLayout.LayoutParams(0,-2,1);p.setMargins(dp(row.getContext(),3),0,dp(row.getContext(),3),0);row.addView(v,p);}
    static String iso(){return Instant.now().toString();}
    static String clock(long ms){long seconds=Math.max(0,ms)/1000;return String.format(Locale.ROOT,"%02d:%02d",seconds/60,seconds%60);}
    static void insets(Activity a,View root){if(android.os.Build.VERSION.SDK_INT>=30){a.getWindow().setDecorFitsSystemWindows(false);root.setOnApplyWindowInsetsListener((v,i)->{android.graphics.Insets b=i.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout());v.setPadding(b.left,b.top,b.right,b.bottom);return i;});}else root.setFitsSystemWindows(true);}
    static Bitmap bitmap(File file,int max,int rotation){BitmapFactory.Options size=new BitmapFactory.Options();size.inJustDecodeBounds=true;BitmapFactory.decodeFile(file.getAbsolutePath(),size);int sample=1;while(Math.max(size.outWidth,size.outHeight)/sample>max*2)sample*=2;BitmapFactory.Options options=new BitmapFactory.Options();options.inSampleSize=sample;Bitmap b=BitmapFactory.decodeFile(file.getAbsolutePath(),options);if(b==null)return null;int deg=rotation;try{ExifInterface exif=new ExifInterface(file.getAbsolutePath());int o=exif.getAttributeInt(ExifInterface.TAG_ORIENTATION,ExifInterface.ORIENTATION_NORMAL);if(o==ExifInterface.ORIENTATION_ROTATE_90)deg+=90;else if(o==ExifInterface.ORIENTATION_ROTATE_180)deg+=180;else if(o==ExifInterface.ORIENTATION_ROTATE_270)deg+=270;}catch(Exception ignored){}if(deg%360!=0){Matrix m=new Matrix();m.postRotate(deg);Bitmap out=Bitmap.createBitmap(b,0,0,b.getWidth(),b.getHeight(),m,true);if(out!=b)b.recycle();return out;}return b;}
}
