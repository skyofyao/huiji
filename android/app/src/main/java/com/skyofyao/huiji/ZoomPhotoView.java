package com.skyofyao.huiji;

import android.content.Context;
import android.graphics.*;
import android.media.ExifInterface;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.view.GestureDetector;
import android.view.MotionEvent;
import android.view.ScaleGestureDetector;
import android.view.View;
import java.io.File;
import java.io.IOException;
import java.util.Locale;

/** Read-only region-decoded photograph. No full-resolution full-image allocation. */
public final class ZoomPhotoView extends View {
    public interface Listener {void changed(String status);}
    private static final long PREVIEW_PIXELS=2_000_000,DETAIL_PIXELS=4_000_000;
    private final Paint paint=new Paint(Paint.ANTI_ALIAS_FLAG|Paint.FILTER_BITMAP_FLAG);
    private final Paint messagePaint=new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Handler ui=new Handler(Looper.getMainLooper()),worker;
    private final HandlerThread thread=new HandlerThread("huiji-photo-regions");
    private final ScaleGestureDetector pinch;
    private final GestureDetector gestures;
    private Bitmap preview,detail;
    private Rect detailRect;
    private ZoomGeometry geometry;
    private double[] pendingState;
    private Listener listener;
    private String message="正在读取图片…";
    private volatile boolean closed;
    private boolean multiTouch;
    private volatile int generation;
    private volatile RegionRequest requested;
    // Accessed exclusively by the worker: decoder never races with recycle.
    private BitmapRegionDecoder decoder;
    private int decoderGeneration;
    private final Runnable decodeJob=this::decodeRequested;
    private final Runnable requestJob=this::requestDetail;
    private static final class RegionRequest {
        final int generation,sample;final Rect rect;
        RegionRequest(int g,int s,Rect r){generation=g;sample=s;rect=r;}
    }
    public ZoomPhotoView(Context context){
        super(context);setBackgroundColor(Color.rgb(20,29,25));setFocusable(true);setContentDescription("大图：双指缩放，单指拖动，双击放大或适合画面");
        messagePaint.setColor(Color.WHITE);messagePaint.setTextSize(Ui.dp(context,16));
        thread.start();worker=new Handler(thread.getLooper());
        pinch=new ScaleGestureDetector(context,new ScaleGestureDetector.SimpleOnScaleGestureListener(){
            @Override public boolean onScale(ScaleGestureDetector d){if(geometry!=null){geometry.zoom(geometry.scale*d.getScaleFactor(),d.getFocusX(),d.getFocusY());changed();}return true;}
        });
        pinch.setQuickScaleEnabled(false);
        gestures=new GestureDetector(context,new GestureDetector.SimpleOnGestureListener(){
            @Override public boolean onDown(MotionEvent e){return true;}
            @Override public boolean onScroll(MotionEvent e1,MotionEvent e2,float dx,float dy){if(geometry!=null&&!multiTouch&&!pinch.isInProgress()&&e2.getPointerCount()==1){geometry.pan(-dx,-dy);changed();}return true;}
            @Override public boolean onDoubleTap(MotionEvent e){if(geometry!=null){if(geometry.scale>geometry.fitScale()*1.6)geometry.fit();else geometry.zoom(Math.max(1,geometry.fitScale()*2.5),e.getX(),e.getY());changed();}return true;}
            @Override public boolean onSingleTapUp(MotionEvent e){performClick();return true;}
        });
    }
    public void setListener(Listener l){listener=l;}
    public void setImage(File file,int rotation,double[] state){
        final int token=++generation;pendingState=state;geometry=null;message="正在读取图片…";recycleDisplayed();invalidate();
        ui.removeCallbacks(requestJob);worker.removeCallbacks(decodeJob);requested=null;
        worker.post(()->{
            if(closed||token!=generation)return;
            if(decoder!=null){decoder.recycle();decoder=null;}
            Bitmap decoded=null;
            try{
                if(file==null||!file.isFile())throw new IOException("图片文件已移走或删除");
                BitmapRegionDecoder opened=BitmapRegionDecoder.newInstance(file.getAbsolutePath(),false);
                if(opened==null)throw new IOException("无法解码图片");
                decoder=opened;decoderGeneration=token;
                int w=opened.getWidth(),h=opened.getHeight();
                if(w<1||h<1||w>100000||h>100000||(long)w*h>1_000_000_000L)throw new IOException("图片尺寸过大，暂时无法安全查看");
                int orientation=1;try{orientation=new ExifInterface(file.getAbsolutePath()).getAttributeInt(ExifInterface.TAG_ORIENTATION,1);}catch(IOException ignored){}
                final ZoomGeometry model=new ZoomGeometry(w,h,orientation,rotation);
                BitmapFactory.Options options=options(ZoomGeometry.sample(w,h,PREVIEW_PIXELS,4096));
                decoded=opened.decodeRegion(new Rect(0,0,w,h),options);
                if(decoded==null)throw new IOException("无法读取图片像素");
                final Bitmap result=decoded;decoded=null;
                ui.post(()->{if(closed||token!=generation){result.recycle();return;}preview=result;geometry=model;geometry.resize(getWidth(),getHeight());geometry.restore(pendingState);pendingState=null;message="";changed();});
            }catch(Exception|OutOfMemoryError error){
                if(decoded!=null)decoded.recycle();if(decoder!=null){decoder.recycle();decoder=null;}
                ui.post(()->{if(!closed&&token==generation){message="无法读取图片\n文件可能已删除、损坏或内存不足";invalidate();notifyStatus("图片无法读取");}});
            }
        });
    }
    private static BitmapFactory.Options options(int sample){BitmapFactory.Options o=new BitmapFactory.Options();o.inSampleSize=sample;o.inPreferredConfig=Bitmap.Config.ARGB_8888;o.inScaled=false;return o;}
    public double[] saveViewport(){return geometry==null?pendingState:geometry.save();}
    public void fit(){if(geometry!=null){geometry.fit();changed();}}
    public void actualSize(){if(geometry!=null){geometry.zoom(1,getWidth()/2.0,getHeight()/2.0);changed();}}
    private void changed(){invalidate();if(geometry!=null)notifyStatus(String.format(Locale.ROOT,"%.0f%% · %d × %d",geometry.scale*100,geometry.imageWidth,geometry.imageHeight));ui.removeCallbacks(requestJob);ui.postDelayed(requestJob,100);}
    private void notifyStatus(String status){if(listener!=null)listener.changed(status);}
    @Override protected void onSizeChanged(int w,int h,int oldw,int oldh){if(geometry!=null){geometry.resize(w,h);changed();}}
    @Override public boolean onTouchEvent(MotionEvent event){if(event.getActionMasked()==MotionEvent.ACTION_DOWN)multiTouch=false;if(event.getPointerCount()>1)multiTouch=true;pinch.onTouchEvent(event);gestures.onTouchEvent(event);if(event.getActionMasked()==MotionEvent.ACTION_UP||event.getActionMasked()==MotionEvent.ACTION_CANCEL){ui.removeCallbacks(requestJob);requestDetail();}return true;}
    @Override public boolean performClick(){super.performClick();return true;}
    @Override protected void onDraw(Canvas canvas){
        super.onDraw(canvas);
        if(geometry!=null&&preview!=null){draw(canvas,preview,new Rect(0,0,geometry.rawWidth,geometry.rawHeight));if(detail!=null&&detailRect!=null)draw(canvas,detail,detailRect);}
        if(!message.isEmpty()){messagePaint.setTextAlign(Paint.Align.CENTER);String[] lines=message.split("\n");for(int i=0;i<lines.length;i++)canvas.drawText(lines[i],getWidth()/2f,getHeight()/2f+(i-(lines.length-1)/2f)*Ui.dp(getContext(),27),messagePaint);}
    }
    private void draw(Canvas canvas,Bitmap bitmap,Rect rect){
        ZoomGeometry g=geometry;double sx=rect.width()/(double)bitmap.getWidth(),sy=rect.height()/(double)bitmap.getHeight(),s=g.scale;
        Matrix matrix=new Matrix();matrix.setValues(new float[]{(float)(g.a*s*sx),(float)(g.b*s*sy),(float)((g.a*rect.left+g.b*rect.top+g.c)*s+g.left),(float)(g.d*s*sx),(float)(g.e*s*sy),(float)((g.d*rect.left+g.e*rect.top+g.f)*s+g.top),0,0,1});canvas.drawBitmap(bitmap,matrix,paint);
    }
    private void requestDetail(){
        if(closed||geometry==null||preview==null)return;
        ZoomGeometry g=geometry;double[] bounds=g.visibleRaw();
        Rect rect=new Rect(Math.max(0,(int)Math.floor(bounds[0])-4),Math.max(0,(int)Math.floor(bounds[1])-4),Math.min(g.rawWidth,(int)Math.ceil(bounds[2])+4),Math.min(g.rawHeight,(int)Math.ceil(bounds[3])+4));
        if(rect.isEmpty())return;
        int sample=ZoomGeometry.sample(rect.width(),rect.height(),DETAIL_PIXELS,4096);
        // Do not decode substantially more raw pixels than a screen can show.
        while(sample<1024&&sample*2*g.scale<=1)sample*=2;
        RegionRequest next=new RegionRequest(generation,sample,rect);requested=next;worker.removeCallbacks(decodeJob);worker.post(decodeJob);
    }
    private void decodeRequested(){
        RegionRequest request=requested;if(closed||request==null||request.generation!=generation||decoder==null||decoderGeneration!=request.generation)return;
        Bitmap region=null;
        try{
            region=decoder.decodeRegion(request.rect,options(request.sample));if(region==null)return;
            final Bitmap result=region;region=null;
            ui.post(()->{if(closed||request.generation!=generation||requested!=request){result.recycle();return;}Bitmap old=detail;detail=result;detailRect=request.rect;if(old!=null)old.recycle();invalidate();});
        }catch(RuntimeException|OutOfMemoryError ignored){if(region!=null)region.recycle();/* Preview remains usable; no original is changed. */}
    }
    private void recycleDisplayed(){if(preview!=null){preview.recycle();preview=null;}if(detail!=null){detail.recycle();detail=null;}detailRect=null;}
    public void close(){if(closed)return;closed=true;++generation;ui.removeCallbacks(requestJob);worker.removeCallbacks(decodeJob);recycleDisplayed();worker.post(()->{if(decoder!=null){decoder.recycle();decoder=null;}thread.quitSafely();});}
}
