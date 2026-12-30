package com.skyofyao.huiji;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.widget.*;
import org.json.JSONObject;
import java.io.File;

/** Isolated read-only viewer; recording service and store are never modified. */
public final class PhotoViewerActivity extends Activity {
    public static final String EXTRA_SLIDE_ID="slideId";
    private static final String KEY_CROPPED="viewerCropped",KEY_ORIGINAL_VIEW="viewerOriginalView",KEY_CROP_VIEW="viewerCropView";
    private ZoomPhotoView photo;
    private TextView status;
    private Button switchButton;
    private NativeStore store;
    private String slideId;
    private JSONObject slide;
    private boolean cropped;
    private double[] originalState,cropState;

    public static void open(Activity parent,String slideId){parent.startActivity(new Intent(parent,PhotoViewerActivity.class).putExtra(EXTRA_SLIDE_ID,slideId));}
    @Override protected void onCreate(Bundle saved){
        super.onCreate(saved);getWindow().setStatusBarColor(Color.TRANSPARENT);getWindow().setNavigationBarColor(Color.TRANSPARENT);
        LinearLayout root=Ui.column(this);root.setBackgroundColor(Color.rgb(20,29,25));
        photo=new ZoomPhotoView(this);root.addView(photo,new LinearLayout.LayoutParams(-1,0,1));
        LinearLayout controls=Ui.column(this);controls.setPadding(Ui.dp(this,10),Ui.dp(this,7),Ui.dp(this,10),Ui.dp(this,7));controls.setBackgroundColor(Color.argb(225,246,247,243));
        status=Ui.text(this,"正在读取图片…",12,Ui.INK);controls.addView(status);
        LinearLayout actions=Ui.row(this);
        switchButton=Ui.button(this,"裁剪图",false,this::switchImage);Ui.equal(actions,switchButton);
        Ui.equal(actions,Ui.button(this,"适合画面",false,()->photo.fit()));
        Ui.equal(actions,Ui.button(this,"1:1",false,()->photo.actualSize()));
        Ui.equal(actions,Ui.button(this,"关闭",true,this::finish));controls.addView(actions);
        TextView hint=Ui.text(this,"双指缩放 · 单指拖动 · 双击放大 / 还原 · 返回关闭",11,Ui.MUTED);controls.addView(hint);
        root.addView(controls,new LinearLayout.LayoutParams(-1,-2));setContentView(root);
        photo.setListener(value->status.setText((cropped?"裁剪图 · ":"原图 · ")+value));
        if(Build.VERSION.SDK_INT>=30){getWindow().setDecorFitsSystemWindows(false);root.setOnApplyWindowInsetsListener((v,insets)->{android.graphics.Insets b=insets.getInsets(WindowInsets.Type.displayCutout());android.graphics.Insets nav=insets.getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars());controls.setPadding(Ui.dp(this,10)+Math.max(b.left,nav.left),Ui.dp(this,7),Ui.dp(this,10)+Math.max(b.right,nav.right),Ui.dp(this,7)+Math.max(b.bottom,nav.bottom));return insets;});}
        else controls.setPadding(Ui.dp(this,10),Ui.dp(this,7),Ui.dp(this,10),Ui.dp(this,20));
        try{
            store=NativeStore.get(this);slideId=getIntent().getStringExtra(EXTRA_SLIDE_ID);slide=store.get("slides",slideId);
            if(slide==null)throw new IllegalArgumentException("这页图片已删除或不存在");
            boolean hasCrop=slide.optJSONObject("pptCrop")!=null&&store.processedPhotoFile(slideId).isFile();
            cropped=saved==null?hasCrop:saved.getBoolean(KEY_CROPPED,hasCrop)&&hasCrop;
            if(saved!=null){originalState=saved.getDoubleArray(KEY_ORIGINAL_VIEW);cropState=saved.getDoubleArray(KEY_CROP_VIEW);}
            switchButton.setEnabled(hasCrop);showImage();
        }catch(RuntimeException failure){status.setText("这页图片已删除或无法读取，请返回重试");switchButton.setEnabled(false);}
        immersive();
    }
    private void showImage(){
        File file=cropped?store.processedPhotoFile(slideId):store.photoFile(slideId);int rotation=slide.optInt("rotation",0);
        if(cropped){JSONObject crop=slide.optJSONObject("pptCrop");rotation-=crop==null?0:crop.optInt("baseRotation",0);}
        switchButton.setText(cropped?"看原图":"看裁剪图");status.setText(cropped?"裁剪图 · 正在读取…":"原图 · 正在读取…");photo.setImage(file,rotation,cropped?cropState:originalState);
    }
    private void switchImage(){if(slide==null||!switchButton.isEnabled())return;if(cropped)cropState=photo.saveViewport();else originalState=photo.saveViewport();cropped=!cropped;showImage();}
    @Override protected void onSaveInstanceState(Bundle out){if(photo!=null){if(cropped)cropState=photo.saveViewport();else originalState=photo.saveViewport();}out.putBoolean(KEY_CROPPED,cropped);out.putDoubleArray(KEY_ORIGINAL_VIEW,originalState);out.putDoubleArray(KEY_CROP_VIEW,cropState);super.onSaveInstanceState(out);}
    @Override public void onWindowFocusChanged(boolean focused){super.onWindowFocusChanged(focused);if(focused)immersive();}
    private void immersive(){if(Build.VERSION.SDK_INT>=30){WindowInsetsController c=getWindow().getInsetsController();if(c!=null){c.hide(WindowInsets.Type.systemBars());c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);}}else getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY|View.SYSTEM_UI_FLAG_FULLSCREEN|View.SYSTEM_UI_FLAG_HIDE_NAVIGATION|View.SYSTEM_UI_FLAG_LAYOUT_STABLE|View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN|View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION);}
    @Override protected void onDestroy(){if(photo!=null)photo.close();super.onDestroy();}
}
