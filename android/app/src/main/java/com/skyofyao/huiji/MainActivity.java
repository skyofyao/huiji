package com.skyofyao.huiji;

import android.Manifest;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.database.Cursor;
import android.graphics.Color;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.*;
import android.provider.Settings;
import android.text.InputType;
import android.view.*;
import android.widget.*;
import org.json.*;
import java.io.*;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;

public final class MainActivity extends Activity {
    private NativeStore store;
    private LinearLayout shell,body,recBar;
    private TextView recTitle,recDetail;
    private Button recStart,recPause,recStop;
    private Spinner meetingSelect,talkSelect;
    private EditText quickText,summaryText;
    private String quickTalkId,quickMeetingId,summaryTalkId;
    private String pendingGalleryMeetingId,pendingGalleryTalkId;
    private String meetingId,talkId,tab="现场",exportTalkId;
    private int pageLimit=20;
    private final Handler ui=new Handler(Looper.getMainLooper());
    private final ExecutorService work=Executors.newSingleThreadExecutor();
    private ReviewPlaybackPanel reviewPlayback;
    private Bundle restoredReviewState;
    private VideoView videoPlayer;
    private Dialog videoDialog;
    private Runnable permissionAction;
    private boolean busy,permissionStarting;
    private int fileOperationOrientation=android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
    private long startRequested;
    private String lastRecKey="";
    private String lastVideoStates="";
    private long videoPollAt;
    private final Runnable ticker=new Runnable(){public void run(){if(!isFinishing()){updateRecording();updateVideoCards();ui.postDelayed(this,500);}}};
    private static final int REQ_CAMERA=101,REQ_AUDIO=102,REQ_GALLERY=103,REQ_EXPORT=104,REQ_IMPORT=105,REQ_VIDEO=106;

    @Override public void onCreate(Bundle saved){super.onCreate(saved);try{store=NativeStore.get(this);}catch(Exception e){new AlertDialog.Builder(this).setTitle("本地数据无法读取").setMessage(e.getMessage()).setPositiveButton("关闭",(d,w)->finish()).show();return;}meetingId=getPreferences(0).getString("meeting",null);talkId=getPreferences(0).getString("talk",null);if(saved!=null){exportTalkId=saved.getString("exportTalkId");meetingId=saved.getString("meetingId",meetingId);talkId=saved.getString("talkId",talkId);tab=saved.getString("tab","现场");pageLimit=saved.getInt("pageLimit",20);pendingGalleryMeetingId=saved.getString("pendingGalleryMeetingId");pendingGalleryTalkId=saved.getString("pendingGalleryTalkId");}restoredReviewState=saved;selectValid();build();}
    @Override protected void onSaveInstanceState(Bundle b){persistDrafts();if(reviewPlayback!=null)reviewPlayback.saveState(b,"mainReview");super.onSaveInstanceState(b);b.putString("exportTalkId",exportTalkId);b.putString("meetingId",meetingId);b.putString("talkId",talkId);b.putString("tab",tab);b.putInt("pageLimit",pageLimit);b.putString("pendingGalleryMeetingId",pendingGalleryMeetingId);b.putString("pendingGalleryTalkId",pendingGalleryTalkId);}
    @Override protected void onResume(){super.onResume();if(store!=null){selectValid();if(body!=null)renderBody();if(reviewPlayback!=null)reviewPlayback.onResume();ui.removeCallbacks(ticker);ui.post(ticker);}}
    @Override protected void onPause(){persistDrafts();ui.removeCallbacks(ticker);if(reviewPlayback!=null)reviewPlayback.onPause();releaseVideo();super.onPause();}
    @Override protected void onDestroy(){ui.removeCallbacksAndMessages(null);if(reviewPlayback!=null)reviewPlayback.release();releaseVideo();work.shutdown();super.onDestroy();}
    private boolean landscape(){return getResources().getConfiguration().orientation==Configuration.ORIENTATION_LANDSCAPE;}
    private Button compact(Button button){if(landscape()){button.setMinHeight(dp(36));button.setMinimumHeight(dp(36));button.setTextSize(12);}return button;}
    private void build(){
        boolean wide=landscape();
        shell=Ui.column(this);shell.setBackgroundColor(Ui.BG);Ui.insets(this,shell);setContentView(shell);
        LinearLayout top=Ui.row(this);top.setPadding(dp(18),dp(wide?3:10),dp(14),dp(wide?3:8));
        TextView title=Ui.text(this,"会记  ·  安卓版",wide?17:22,Ui.INK);title.setTypeface(null,1);
        top.addView(title,new LinearLayout.LayoutParams(0,-2,1));top.addView(compact(Ui.button(this,"＋ 会议",false,()->editEntity(true,false))));shell.addView(top);
        recBar=wide?Ui.row(this):Ui.column(this);recBar.setPadding(dp(18),dp(wide?4:10),dp(18),dp(wide?4:12));recBar.setBackgroundColor(Color.rgb(231,239,225));
        LinearLayout recText=Ui.column(this);recTitle=Ui.text(this,"现场录音",wide?15:18,Ui.GREEN);recTitle.setSingleLine(true);recTitle.setEllipsize(android.text.TextUtils.TruncateAt.END);
        recDetail=Ui.text(this,"锁屏、切应用和拍照时由独立服务继续录音",11,Ui.MUTED);if(wide){recDetail.setMaxLines(1);recDetail.setEllipsize(android.text.TextUtils.TruncateAt.END);}
        recText.addView(recTitle);recText.addView(recDetail);
        if(wide)recBar.addView(recText,new LinearLayout.LayoutParams(0,-2,1));else recBar.addView(recText);
        if(!wide)Ui.gap(recBar,9);
        LinearLayout controls=Ui.row(this);
        recStart=compact(Ui.button(this,"开始录音",true,this::requestRecord));
        recPause=compact(Ui.button(this,"暂停",false,()->{RecordingService.Snapshot r=RecordingService.snapshot();if("recording".equals(r.state))RecordingService.pause(this);else RecordingService.resume(this);}));
        recStop=compact(Ui.button(this,wide?"结束":"结束并保存",false,()->RecordingService.stop(this)));
        if(wide){for(Button v:new Button[]{recStart,recPause,recStop}){LinearLayout.LayoutParams lp=new LinearLayout.LayoutParams(-2,dp(36));lp.leftMargin=dp(7);controls.addView(v,lp);}}else{Ui.equal(controls,recStart);Ui.equal(controls,recPause);Ui.equal(controls,recStop);}
        recBar.addView(controls);shell.addView(recBar);
        LinearLayout nav=Ui.row(this);nav.setPadding(dp(14),dp(wide?4:10),dp(14),dp(wide?4:10));
        for(String t:new String[]{"现场","整理","备份"})Ui.equal(nav,compact(Ui.button(this,t,false,()->{if(!persistDrafts())return;if(reviewPlayback!=null&&!Objects.equals(tab,t))reviewPlayback.onPause();tab=t;renderBody();if(reviewPlayback!=null&&"整理".equals(tab))reviewPlayback.onResume();})));shell.addView(nav);
        // Direct shell child: playback never moves with the report ScrollView.
        reviewPlayback=new ReviewPlaybackPanel(this,store);
        reviewPlayback.setContext(meetingId,talkId);
        if(restoredReviewState!=null){reviewPlayback.restoreState(restoredReviewState,"mainReview");restoredReviewState=null;}
        LinearLayout.LayoutParams playbackParams=new LinearLayout.LayoutParams(-1,-2);
        playbackParams.setMargins(dp(8),0,dp(8),dp(4));
        shell.addView(reviewPlayback.getView(),playbackParams);
        ScrollView scroll=new ScrollView(this);scroll.setFillViewport(true);body=Ui.column(this);body.setPadding(dp(18),dp(6),dp(18),dp(30));scroll.addView(body);shell.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));renderBody();updateRecording();
    }
    private void updateRecording(){if(recTitle==null)return;RecordingService.Snapshot s=RecordingService.snapshot();recBar.setVisibility("整理".equals(tab)&&!s.active?View.GONE:View.VISIBLE);syncReviewVisibility(s.active);if(s.active||SystemClock.elapsedRealtime()-startRequested>5000)permissionStarting=false;recStart.setVisibility(s.active?View.GONE:View.VISIBLE);recStart.setEnabled(!permissionStarting);recPause.setVisibility(s.active?View.VISIBLE:View.GONE);recStop.setVisibility(s.active?View.VISIBLE:View.GONE);recPause.setEnabled(!"saving".equals(s.state));recStop.setEnabled(!"saving".equals(s.state));recPause.setText("recording".equals(s.state)?"暂停":"继续录音");String label="recording".equals(s.state)?"● 正在录音":"paused".equals(s.state)?"Ⅱ 已暂停":"interrupted".equals(s.state)?"录音中断":"saving".equals(s.state)?"正在保存":"现场录音";recTitle.setText(label+(s.active?"   "+Ui.clock(s.elapsedMs):""));recDetail.setVisibility(landscape()&&(s.error==null||s.error.isEmpty())?View.GONE:View.VISIBLE);recDetail.setText(s.error!=null&&!s.error.isEmpty()?s.error:s.active?"已保存 "+Ui.clock(s.persistedMs)+" · 通知栏也可控制录音":"锁屏、切应用和拍照时由独立服务继续录音");String key=s.id+":"+s.state;if(!key.equals(lastRecKey)){String previous=lastRecKey;lastRecKey=key;if(!previous.isEmpty()&&!s.active&&"整理".equals(tab))renderBody();}}
    private void selectValid(){List<JSONObject> meetings=list("meetings",null);if(find(meetings,meetingId)==null)meetingId=meetings.isEmpty()?null:meetings.get(0).optString("id");List<JSONObject> talks=list("talks",meetingId);if(find(talks,talkId)==null)talkId=talks.isEmpty()?null:talks.get(0).optString("id");getPreferences(0).edit().putString("meeting",meetingId).putString("talk",talkId).apply();}
    private void renderBody(){if(body==null)return;if(!persistDrafts())return;if(reviewPlayback!=null)reviewPlayback.setContext(meetingId,talkId);syncReviewVisibility(RecordingService.snapshot().active);body.removeAllViews();quickText=null;summaryText=null;quickTalkId=null;quickMeetingId=null;summaryTalkId=null;if("备份".equals(tab)){renderBackup();return;}renderSelectors();if(talkId==null){TextView t=Ui.text(this,"先新建一场会议。\n每位讲者单独建报告，照片和讲解更容易找回。",15,Ui.MUTED);body.addView(t);return;}if("现场".equals(tab))renderCapture();else renderLibrary();}
    private void renderSelectors(){LinearLayout card=Ui.card(this);card.addView(Ui.text(this,"当前会议 / 报告",11,Ui.MUTED));meetingSelect=new Spinner(this);List<JSONObject> meetings=list("meetings",null);bindSpinner(meetingSelect,meetings,meetingId,id->{if(!Objects.equals(id,meetingId))switchContext(()->{meetingId=id;talkId=null;selectValid();renderBody();});});card.addView(meetingSelect);talkSelect=new Spinner(this);List<JSONObject> talks=list("talks",meetingId);bindSpinner(talkSelect,talks,talkId,id->{if(!Objects.equals(id,talkId))switchContext(()->{talkId=id;selectValid();renderBody();});});card.addView(talkSelect);Ui.gap(card,9);LinearLayout buttons=Ui.row(this);Ui.equal(buttons,Ui.button(this,"报告信息",false,()->editEntity(false,true)));Ui.equal(buttons,Ui.button(this,"下一场报告",false,()->editEntity(false,false)));card.addView(buttons);body.addView(card);}
    private interface IdChoice{void choose(String id);}
    private void bindSpinner(Spinner s,List<JSONObject> values,String current,IdChoice onChange){List<String> labels=new ArrayList<>();int selected=0;for(int i=0;i<values.size();i++){JSONObject v=values.get(i);labels.add(v.optString("title")+(v.optString("speaker").isEmpty()?"":" · "+v.optString("speaker")));if(v.optString("id").equals(current))selected=i;}if(labels.isEmpty())labels.add("尚未创建");ArrayAdapter<String>a=new ArrayAdapter<>(this,android.R.layout.simple_spinner_item,labels);a.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);s.setAdapter(a);s.setSelection(selected);s.setOnItemSelectedListener(new android.widget.AdapterView.OnItemSelectedListener(){public void onNothingSelected(android.widget.AdapterView<?> p){}public void onItemSelected(android.widget.AdapterView<?> p,View v,int i,long id){if(i<values.size())onChange.choose(values.get(i).optString("id"));}});}
    private void renderCapture(){LinearLayout c=Ui.card(this);c.addView(Ui.text(this,"拍下 PPT，留下讲解。",21,Ui.INK));Ui.gap(c,8);c.addView(Ui.text(this,"应用内相机拍照不会暂停录音。每页保留对应录音与时间点。",12,Ui.MUTED));Ui.gap(c,19);c.addView(Ui.button(this,"拍摄 PPT",true,this::openCamera));Ui.gap(c,10);c.addView(Ui.button(this,"拍摄视频",false,this::openVideo));Ui.gap(c,10);c.addView(Ui.button(this,"用系统相机拍摄",false,this::openSystemCamera));Ui.gap(c,10);c.addView(Ui.button(this,"导入原图并匹配讲解",false,this::gallery));body.addView(c);
        LinearLayout note=Ui.card(this);note.addView(Ui.text(this,"记下一个想法",16,Ui.INK));quickTalkId=talkId;quickMeetingId=meetingId;quickText=edit("例如：这个方法能否用于我们的研究？",false);quickText.setMinLines(2);note.addView(quickText);LinearLayout row=Ui.row(this);for(String type:new String[]{"想法","重点","疑问"})Ui.equal(row,Ui.button(this,type,false,()->saveQuick(type)));note.addView(row);body.addView(note);body.addView(Ui.text(this,"刚刚拍下的",14,Ui.MUTED));List<JSONObject> slides=slides();Collections.reverse(slides);for(int i=0;i<Math.min(3,slides.size());i++)addSlideCard(slides.get(i));if(slides.isEmpty())body.addView(Ui.text(this,"拍摄后的 PPT 会出现在这里。",13,Ui.MUTED));}
    private void renderLibrary(){LinearLayout manage=Ui.card(this);manage.addView(Ui.text(this,"当前演讲资料",17,Ui.INK));manage.addView(Ui.text(this,"点开图片后，可再点预览图全屏查看，双指缩放、单指拖动。",12,Ui.MUTED));manage.addView(Ui.button(this,"删除当前演讲…",false,()->requestCleanup(false)));body.addView(manage);renderVideos();List<JSONObject> images=slides();body.addView(Ui.text(this,"PPT · "+images.size()+" 页",18,Ui.INK));Ui.gap(body,12);for(int i=0;i<Math.min(pageLimit,images.size());i++)addSlideCard(images.get(i));if(images.size()>pageLimit)body.addView(Ui.button(this,"再显示 20 页",false,()->{pageLimit+=20;renderBody();}));LinearLayout audio=Ui.card(this);audio.addView(Ui.text(this,"报告录音",17,Ui.INK));for(JSONObject r:listForTalk("recordings")){Ui.gap(audio,12);String status=r.optString("status");audio.addView(Ui.text(this,Ui.clock(r.optLong("durationMs"))+" · "+("complete".equals(status)?"已保存":"interrupted".equals(status)?"曾中断":"录制中"),13,Ui.MUTED));String id=r.optString("id");audio.addView(Ui.button(this,"回听原录音",false,()->playRecording(id,false)));boolean enhanced=r.optJSONObject("enhancement")!=null&&store.enhancedAudioFile(id).isFile();if(enhanced)audio.addView(Ui.button(this,"回听增强音频",false,()->playRecording(id,true)));audio.addView(Ui.button(this,enhanced?"重新生成增强音频":"生成增强音频",false,()->enhanceAudio(id)));audio.addView(Ui.button(this,"自动字幕 / 校对",false,()->afterStopped(()->{if(persistDrafts())startActivity(new Intent(this,SubtitleActivity.class).putExtra("recordingId",id));})));if(enhanced)audio.addView(Ui.text(this,r.optJSONObject("enhancement").optString("warning"),11,Ui.MUTED));}if(listForTalk("recordings").isEmpty())audio.addView(Ui.text(this,"还没有录音。",12,Ui.MUTED));body.addView(audio);
        LinearLayout notes=Ui.card(this);notes.addView(Ui.text(this,"现场想法",17,Ui.INK));for(JSONObject m:listForTalk("marks")){Ui.gap(notes,10);TextView text=Ui.text(this,m.optString("text"),13,Ui.INK);notes.addView(text);if(!m.isNull("recordingId")&&!m.optString("recordingId").isEmpty()){String id=m.optString("recordingId");long offset=m.optLong("audioOffsetMs");notes.addView(Ui.button(this,"回听 "+Ui.clock(offset),false,()->play(id,offset)));}}body.addView(notes);
        LinearLayout summary=Ui.card(this);summary.addView(Ui.text(this,"会后总结",17,Ui.INK));summaryTalkId=talkId;summaryText=edit("主要结论、研究启发、待查资料",false);JSONObject t=store.get("talks",talkId);summaryText.setText(t.optString("notes"));summaryText.setMinLines(4);summary.addView(summaryText);summary.addView(Ui.button(this,"保存总结",true,()->{persistDrafts();toast("总结已保存");}));body.addView(summary);}
    private void addSlideCard(JSONObject s){LinearLayout c=Ui.card(this);ImageView image=new ImageView(this);image.setScaleType(ImageView.ScaleType.FIT_CENTER);image.setBackgroundColor(Color.rgb(236,240,230));c.addView(image,new LinearLayout.LayoutParams(-1,dp(185)));String id=s.optString("id");File photo=displayPhoto(s);work.execute(()->{android.graphics.Bitmap b=Ui.bitmap(photo,700,displayRotation(s));ui.post(()->{if(image.isAttachedToWindow())image.setImageBitmap(b);else if(b!=null)b.recycle();});});Ui.gap(c,10);TextView title=Ui.text(this,"第 "+(slides().indexOf(s)+1)+" 页",13,Ui.INK);int position=1;for(JSONObject v:slides()){if(v.optString("id").equals(id))break;position++;}title.setText("第 "+position+" 页"+(s.optBoolean("important")?"  ☆ 重点":"")+(s.optBoolean("question")?"  ？疑问":""));c.addView(title);String relation=s.isNull("recordingId")||s.optString("recordingId").isEmpty()?"未关联录音":("shutter_estimate".equals(s.optString("alignmentSource"))?"快门估计 · ":"")+"讲解 "+Ui.clock(s.optLong("audioOffsetMs"));if("system_photo_time".equals(s.optString("alignmentSource")))relation="按拍摄时间匹配 · "+relation;else if("manual".equals(s.optString("alignmentSource")))relation="手动校准 · "+relation;c.addView(Ui.text(this,relation,11,Ui.MUTED));JSONObject proof=s.optJSONObject("timeMatch");if(proof!=null&&!proof.optBoolean("matched")&&!proof.optString("warning").isEmpty())c.addView(Ui.text(this,proof.optString("warning"),11,Ui.MUTED));if(!s.optString("note").isEmpty())c.addView(Ui.text(this,s.optString("note"),13,Ui.INK));c.addView(Ui.button(this,s.optJSONObject("pptCrop")==null?"识别 / 裁剪 PPT":"调整裁剪 / 恢复原图",false,()->{if(persistDrafts())PptCropDialog.show(this,store,id,this::renderBody);}));c.setOnClickListener(v->slideDialog(id));image.setOnClickListener(v->slideDialog(id));c.addView(Ui.button(this,"全屏查看图片",false,()->openPhoto(id)));body.addView(c);}
    private void renderBackup(){renderSelectors();LinearLayout c=Ui.card(this);c.addView(Ui.text(this,"导出这一场报告",22,Ui.INK));Ui.gap(c,10);JSONObject current=talkId==null?null:store.get("talks",talkId);c.addView(Ui.text(this,current==null?"请先选择一场报告。":"当前报告："+current.optString("title"),15,Ui.INK));Ui.gap(c,8);c.addView(Ui.text(this,"ZIP 仅包含所选报告的原始照片、裁剪页面、视频、原录音、增强音频、已完成字幕、想法、总结和离线阅读页。每场报告单独导出，未完成的云端任务不进入备份。",14,Ui.MUTED));Ui.gap(c,18);c.addView(Ui.button(this,"导出当前报告 ZIP",true,this::exportReport));Ui.gap(c,10);c.addView(Ui.button(this,"从 ZIP 恢复 / 迁移网页版",false,()->afterStopped(()->startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE),REQ_IMPORT))));Ui.gap(c,10);c.addView(Ui.button(this,"导出当前报告到百度网盘",false,()->shareReport(true)));Ui.gap(c,8);c.addView(Ui.button(this,"导出当前报告到其他应用",false,()->shareReport(false)));c.addView(Ui.text(this,"生成ZIP后由网盘客户端选择目标位置；共享空间是否可选及上传结果，以百度网盘显示为准。",11,Ui.MUTED));body.addView(c);
        LinearLayout cloud=Ui.card(this);cloud.addView(Ui.text(this,"自动字幕与会后整理",18,Ui.INK));cloud.addView(Ui.text(this,"结束录音后，在“整理 → 报告录音”生成增强音频、上传讯飞生成字幕。PPT 页可识别四角并预览裁剪。增强和裁剪会保留原始媒体与页时间点；删除资料需另行确认。",13,Ui.MUTED));cloud.addView(Ui.button(this,"讯飞自动字幕设置 / 开通入口",false,()->XfyunSettings.show(this,()->toast("讯飞配置已保存"))));body.addView(cloud);
        LinearLayout space=Ui.card(this);space.addView(Ui.text(this,"储存空间",18,Ui.INK));space.addView(Ui.text(this,"永久清空本 APP 内的全部会议、演讲、照片、录音、视频、字幕和内部分享缓存。执行前会显示数量与预计释放空间。系统相册、外部已保存的 ZIP 和讯飞设置保留。",13,Ui.MUTED));space.addView(Ui.button(this,"清空全部会议资料…",false,()->requestCleanup(true)));body.addView(space);
        LinearLayout reliability=Ui.card(this);reliability.addView(Ui.text(this,"录音与省电设置",18,Ui.INK));Ui.gap(reliability,9);reliability.addView(Ui.text(this,"录音服务可在锁屏、切换应用、拍摄 PPT 时工作。通知栏提供控制。来电、其他应用抢占麦克风或厂商强制清理可能造成中断，应用会标明状态，已有音频保留。",13,Ui.MUTED));Ui.gap(reliability,12);reliability.addView(Ui.button(this,"查看系统电池优化设置",false,()->{try{startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));}catch(Exception e){appSettings();}}));Ui.gap(reliability,9);reliability.addView(Ui.button(this,"权限与应用设置",false,this::appSettings));Ui.gap(reliability,15);reliability.addView(Ui.text(this,"建议先试录：开始录音 → 锁屏一分钟 → 切换应用 → 连拍数页 → 结束并按页回听。\n\n照片与录音保存在本机；生成字幕时由你选择上传该段音频至讯飞。卸载会删除本机资料，重要会议结束后请导出。音频为 16 kHz 单声道 WAV，约每小时 110 MB。",12,Ui.MUTED));body.addView(reliability);}
    private void renderVideos(){
        List<JSONObject> videos=listForTalk("videos");videos.sort(Comparator.comparing(v->v.optString("startedAt")));
        body.addView(Ui.text(this,"视频 · "+videos.size()+" 段",18,Ui.INK));Ui.gap(body,10);
        if(videos.isEmpty())body.addView(Ui.text(this,"在现场页选择“拍摄视频”，保存后会出现在这里。",12,Ui.MUTED));
        for(JSONObject video:videos)addVideoCard(video);
        Ui.gap(body,12);
    }
    private void updateVideoCards(){
        long now=SystemClock.elapsedRealtime();if(now-videoPollAt<1500||store==null||body==null)return;videoPollAt=now;
        StringBuilder states=new StringBuilder(String.valueOf(talkId));for(JSONObject video:listForTalk("videos"))states.append('|').append(video.optString("id")).append(':').append(video.optString("status")).append(':').append(video.optString("muxStatus")).append(':').append(video.optBoolean("hasAudio")).append(':').append(video.optString("error"));
        String next=states.toString();boolean changed=!lastVideoStates.isEmpty()&&!lastVideoStates.equals(next);lastVideoStates=next;
        if(changed&&!busy&&"整理".equals(tab))renderBody();
    }
    private void addVideoCard(JSONObject video){
        String id=video.optString("id");boolean saving=videoBusy(video);File file=store.videoFile(id);
        LinearLayout card=Ui.card(this);card.addView(Ui.text(this,video.optString("filename","报告视频"),15,Ui.INK));
        card.addView(Ui.text(this,Ui.clock(video.optLong("durationMs"))+" · "+(saving?"正在保存视频":"interrupted".equals(video.optString("status"))?"上次保存曾中断":video.optBoolean("hasAudio")?"视频内含讲解":"视频画面 · 讲解在报告录音中"),12,Ui.MUTED));
        if(video.optBoolean("audioHasGaps"))card.addView(Ui.text(this,"录音暂停或未采集到声音的区间在视频中保留为静音。",11,Ui.MUTED));
        if("start_estimate".equals(video.optString("alignmentSource")))card.addView(Ui.text(this,"声音按录像起始时刻对齐，可能有轻微音画偏移。",11,Ui.MUTED));
        if(!video.optString("error").isEmpty())card.addView(Ui.text(this,video.optString("error"),11,Ui.MUTED));
        if(!video.optString("note").isEmpty())card.addView(Ui.text(this,video.optString("note"),13,Ui.INK));
        LinearLayout row=Ui.row(this);Button play=Ui.button(this,"播放视频",true,()->playVideo(id));play.setEnabled(!saving&&file.isFile());Ui.equal(row,play);
        Button edit=Ui.button(this,"备注",false,()->editVideoNote(id));edit.setEnabled(!saving);Ui.equal(row,edit);card.addView(row);
        if(!saving&&!video.optBoolean("hasAudio")&&!video.isNull("recordingId")&&!video.optString("recordingId").isEmpty()&&file.isFile()){
            Ui.gap(card,8);card.addView(Ui.button(this,"重新合入讲解声音",false,()->retryVideoAudio(id)));
        }
        Ui.gap(card,6);Button delete=Ui.button(this,"删除这段视频",false,()->deleteVideo(id));delete.setEnabled(!saving);card.addView(delete);
        if(saving){Button refresh=Ui.button(this,"刷新保存状态",false,this::renderBody);card.addView(refresh);}
        body.addView(card);
    }
    private boolean videoBusy(JSONObject video){String state=video.optString("status");return "recording".equals(state)||"saving".equals(state);}
    private void editVideoNote(String id){JSONObject video=store.get("videos",id);if(video==null||videoBusy(video))return;EditText note=edit("视频内容、重点与问题",false);note.setText(video.optString("note"));new AlertDialog.Builder(this).setTitle("视频备注").setView(note).setNegativeButton("取消",null).setPositiveButton("保存",(d,w)->safe(()->{store.patch("videos",id,NativeStore.json("note",note.getText().toString()));renderBody();})).show();}
    private void deleteVideo(String id){JSONObject video=store.get("videos",id);if(video==null||videoBusy(video))return;new AlertDialog.Builder(this).setTitle("删除这段视频？").setMessage("报告的原始录音和 PPT 会继续保留。").setNegativeButton("取消",null).setPositiveButton("删除",(d,w)->safe(()->{File file=store.videoFile(id);store.remove("videos",id);file.delete();File[] leftovers=file.getParentFile().listFiles();if(leftovers!=null)for(File leftover:leftovers){String name=leftover.getName();if(name.equals(file.getName()+".pending")||(name.startsWith(file.getName()+".audio-")||name.startsWith(file.getName()+".mux-"))&&name.endsWith(".pending"))leftover.delete();}renderBody();})).show();}
    private void playVideo(String id){
        JSONObject video=store.get("videos",id);if(video==null||videoBusy(video))return;
        if(RecordingService.snapshot().active){toast("请先结束录音再播放视频，避免回放声音被录入");return;}
        File file=store.videoFile(id);if(!file.isFile()){toast("视频文件未完成，请先重新录制或删除此记录");return;}
        releasePlayer();releaseVideo();Dialog dialog=new Dialog(this);videoDialog=dialog;LinearLayout content=Ui.column(this);content.setPadding(dp(12),dp(12),dp(12),dp(12));content.setBackgroundColor(Color.BLACK);
        VideoView view=new VideoView(this);videoPlayer=view;FrameLayout frame=new FrameLayout(this);frame.addView(view,new FrameLayout.LayoutParams(-1,-1,Gravity.CENTER));content.addView(frame,new LinearLayout.LayoutParams(-1,dp(landscape()?200:290)));
        MediaController controller=new MediaController(this);controller.setAnchorView(frame);view.setMediaController(controller);
        if(!video.optBoolean("hasAudio"))content.addView(Ui.text(this,"此文件目前仅有画面，可在报告录音中回听讲解。",12,Color.WHITE));
        content.addView(Ui.button(this,"关闭",false,dialog::dismiss));dialog.setContentView(content);dialog.setOnDismissListener(d->{view.stopPlayback();if(videoPlayer==view)videoPlayer=null;if(videoDialog==dialog)videoDialog=null;});
        view.setOnErrorListener((p,a,b)->{toast("此视频未完成或当前设备无法播放，原文件已保留");dialog.dismiss();return true;});
        view.setOnPreparedListener(p->{if(videoPlayer==view)view.start();});view.setVideoPath(file.getAbsolutePath());dialog.show();if(dialog.getWindow()!=null)dialog.getWindow().setLayout(-1,-2);
    }
    private void releaseVideo(){Dialog dialog=videoDialog;videoDialog=null;if(videoPlayer!=null){videoPlayer.stopPlayback();videoPlayer=null;}if(dialog!=null)dialog.dismiss();}
    private void retryVideoAudio(String id){
        JSONObject video=store.get("videos",id);if(video==null||videoBusy(video))return;
        async("正在合入视频讲解…",()->{
            String rid=video.isNull("recordingId")?null:video.optString("recordingId");if(rid==null||rid.isEmpty())throw new IOException("这段视频没有关联的讲解录音");
            JSONObject timing=store.get("recordings",rid),live=RecordingService.snapshotTiming();if(live!=null&&rid.equals(live.optString("id")))timing=live;
            if(timing==null)throw new IOException("关联录音不存在");File original=store.videoFile(id),pending=new File(original.getPath()+".mux-"+NativeStore.newId()+".pending");
            store.patch("videos",id,NativeStore.json("status","saving","muxStatus","pending","error",""));
            try{
                VideoAudioMuxer.Result result=VideoAudioMuxer.finish(original,store.audioFile(rid),timing,video.optLong("videoStartBootTimeNs"),video.optLong("videoEndBootTimeNs"),pending);
                if(!result.hasAudio)throw new IOException("没有可合入的已保存讲解，视频画面和录音仍保留");
                try{java.nio.file.Files.move(pending.toPath(),original.toPath(),java.nio.file.StandardCopyOption.ATOMIC_MOVE,java.nio.file.StandardCopyOption.REPLACE_EXISTING);}catch(java.nio.file.AtomicMoveNotSupportedException unsupported){java.nio.file.Files.move(pending.toPath(),original.toPath(),java.nio.file.StandardCopyOption.REPLACE_EXISTING);}
                store.patch("videos",id,NativeStore.json("status","complete","muxStatus","embedded","hasAudio",true,"audioHasGaps",result.hasGaps,"error",result.warning));return "视频讲解已合入，原始报告录音保留";
            }catch(Exception error){store.patch("videos",id,NativeStore.json("status",video.optString("status","complete"),"muxStatus","failed","error",error.getMessage()==null?"合入未完成，原视频和录音保留":error.getMessage()));throw error;}
            finally{pending.delete();}
        });
    }
    private void appSettings(){startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,Uri.parse("package:"+getPackageName())));}
    private void editEntity(boolean isMeeting,boolean editing){if(!isMeeting&&meetingId==null){editEntity(true,false);return;}JSONObject old=editing?store.get(isMeeting?"meetings":"talks",isMeeting?meetingId:talkId):null;if(editing&&old==null)return;LinearLayout form=Ui.column(this);form.setPadding(dp(22),dp(8),dp(22),dp(2));EditText title=edit(isMeeting?"会议名称":"报告题目",true),extra=edit(isMeeting?"地点 / 分会场（选填）":"讲者 / 单位（选填）",true);form.addView(title);form.addView(extra);EditText tags=edit("标签（选填）",true);if(!isMeeting)form.addView(tags);if(old!=null){title.setText(old.optString("title"));extra.setText(old.optString(isMeeting?"location":"speaker"));tags.setText(old.optString("tags"));}else if(!isMeeting)title.setText("报告 "+(list("talks",meetingId).size()+1));AlertDialog d=new AlertDialog.Builder(this).setTitle((editing?"编辑":"新建")+(isMeeting?"会议":"报告")).setView(form).setNegativeButton("取消",null).setPositiveButton("保存",null).create();d.setOnShowListener(v->d.getButton(-1).setOnClickListener(b->{String name=title.getText().toString().trim();if(name.isEmpty()){title.setError("请填写名称");return;}Runnable save=()->safe(()->{persistDrafts();String id=old==null?NativeStore.newId():old.optString("id");if(isMeeting){JSONObject m=NativeStore.json("id",id,"title",name,"date",old==null?LocalDate.now().toString():old.optString("date"),"location",extra.getText().toString(),"createdAt",old==null?Ui.iso():old.optString("createdAt"),"updatedAt",Ui.iso());if(old==null){String tid=NativeStore.newId();store.batch(new JSONArray().put(op("meetings",m)).put(op("talks",NativeStore.json("id",tid,"meetingId",id,"title","报告 1","speaker","","tags","","notes","","createdAt",Ui.iso()))));talkId=tid;}else store.put("meetings",m);meetingId=id;}else{JSONObject t=NativeStore.json("id",id,"meetingId",meetingId,"title",name,"speaker",extra.getText().toString(),"tags",tags.getText().toString(),"notes",old==null?"":store.get("talks",old.optString("id")).optString("notes"),"createdAt",old==null?Ui.iso():old.optString("createdAt"));store.put("talks",t);talkId=id;}d.dismiss();selectValid();renderBody();});if(old==null)afterStopped(save);else save.run();}));d.show();}
    private JSONObject op(String collection,JSONObject value){return NativeStore.json("type","put","collection",collection,"value",value);}
    private void requestRecord(){if(!requireTalk())return;releasePlayer();permissionAction=()->safe(()->{permissionStarting=true;startRequested=SystemClock.elapsedRealtime();RecordingService.start(this,meetingId,talkId);updateRecording();});List<String> permissions=new ArrayList<>();if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED)permissions.add(Manifest.permission.RECORD_AUDIO);if(Build.VERSION.SDK_INT>=33&&checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED)permissions.add(Manifest.permission.POST_NOTIFICATIONS);if(permissions.isEmpty()){permissionAction.run();permissionAction=null;}else requestPermissions(permissions.toArray(new String[0]),REQ_AUDIO);}
    private void openCamera(){if(!requireTalk())return;persistDrafts();if(checkSelfPermission(Manifest.permission.CAMERA)!=PackageManager.PERMISSION_GRANTED){requestPermissions(new String[]{Manifest.permission.CAMERA},REQ_CAMERA);return;}startActivity(new Intent(this,CameraActivity.class).putExtra("meetingId",meetingId).putExtra("talkId",talkId));}
    private void openVideo(){
        if(!requireTalk()||!persistDrafts())return;
        RecordingService.Snapshot audio=RecordingService.snapshot();
        if(audio.active&&(!Objects.equals(talkId,audio.talkId)||!"recording".equals(audio.state))){toast("请先返回当前录音的报告并继续录音，或结束后再拍摄视频");return;}
        List<String> permissions=new ArrayList<>();
        if(checkSelfPermission(Manifest.permission.CAMERA)!=PackageManager.PERMISSION_GRANTED)permissions.add(Manifest.permission.CAMERA);
        if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)!=PackageManager.PERMISSION_GRANTED)permissions.add(Manifest.permission.RECORD_AUDIO);
        if(Build.VERSION.SDK_INT>=33&&checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)!=PackageManager.PERMISSION_GRANTED)permissions.add(Manifest.permission.POST_NOTIFICATIONS);
        if(!permissions.isEmpty()){requestPermissions(permissions.toArray(new String[0]),REQ_VIDEO);return;}
        launchVideo();
    }
    private void launchVideo(){if(!requireTalk())return;releasePlayer();releaseVideo();startActivity(new Intent(this,VideoCaptureActivity.class).putExtra("meetingId",meetingId).putExtra("talkId",talkId));}
    @Override public void onRequestPermissionsResult(int req,String[] p,int[] grants){super.onRequestPermissionsResult(req,p,grants);if(req==REQ_CAMERA){if(checkSelfPermission(Manifest.permission.CAMERA)==PackageManager.PERMISSION_GRANTED)openCamera();else toast("需要允许相机权限，也可从相册添加");}else if(req==REQ_VIDEO){if(checkSelfPermission(Manifest.permission.CAMERA)==PackageManager.PERMISSION_GRANTED&&checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED)launchVideo();else toast("录像需要相机和麦克风权限");}else if(req==REQ_AUDIO){if(checkSelfPermission(Manifest.permission.RECORD_AUDIO)==PackageManager.PERMISSION_GRANTED){if(permissionAction!=null)permissionAction.run();}else toast("未获得麦克风权限，录音未开始");permissionAction=null;}}
    private void gallery(){if(!requireTalk())return;if(!persistDrafts())return;pendingGalleryMeetingId=meetingId;pendingGalleryTalkId=talkId;Intent i=new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_ALLOW_MULTIPLE,true);startActivityForResult(i,REQ_GALLERY);}
    @Override protected void onActivityResult(int request,int result,Intent intent){super.onActivityResult(request,result,intent);if(result!=RESULT_OK||intent==null)return;Uri uri=intent.getData();if(request==REQ_EXPORT&&uri!=null){String id=exportTalkId;exportTalkId=null;if(id==null||store.get("talks",id)==null){toast("报告导出选择已失效，请重新选择报告");return;}async("正在导出当前报告…",()->{try(OutputStream out=getContentResolver().openOutputStream(uri,"w")){if(out==null)throw new IOException("无法写入所选文件");new MeetingArchive(store).exportTalk(id,out);}return "此报告导出完成，请保留 ZIP 备份";});}else if(request==REQ_IMPORT&&uri!=null){async("正在校验并恢复…",()->{JSONObject r;try(InputStream in=getContentResolver().openInputStream(uri)){r=new MeetingArchive(store).importMeeting(in);}meetingId=r.getString("meetingId");talkId=null;return "已恢复 "+r.optInt("slideCount")+" 页 PPT、"+r.optInt("videoCount")+" 段视频，原有资料保留";});}else if(request==REQ_GALLERY){List<Uri> inputs=new ArrayList<>();if(intent.getClipData()!=null)for(int i=0;i<intent.getClipData().getItemCount();i++)inputs.add(intent.getClipData().getItemAt(i).getUri());else if(uri!=null)inputs.add(uri);String mid=pendingGalleryMeetingId,tid=pendingGalleryTalkId;pendingGalleryMeetingId=null;pendingGalleryTalkId=null;if(mid==null||tid==null){toast("导入所属报告无法确认，请重新选择相册照片");return;}async("正在保存并匹配原图…",()->{if(inputs.size()>50)throw new IOException("一次最多添加50张照片");int count=0,matched=0;for(Uri u:inputs){if(importPhoto(u,mid,tid))matched++;count++;}return "已保存 "+count+" 页，自动匹配 "+matched+" 页，其余可在照片详情校准";});}}
    private JSONArray matchingRecordings() throws Exception{
        JSONArray records=store.all("recordings");JSONObject live=RecordingService.snapshotTiming();
        if(live!=null&&!live.optString("id").isEmpty())for(int i=0;i<records.length();i++){JSONObject r=records.optJSONObject(i);if(r!=null&&r.optString("id").equals(live.optString("id"))){Iterator<String> keys=live.keys();while(keys.hasNext()){String key=keys.next();r.put(key,live.get(key));}break;}}
        return records;
    }
    private boolean importPhoto(Uri uri,String mid,String tid)throws Exception{
        String mime=getContentResolver().getType(uri);if(!Arrays.asList("image/jpeg","image/png","image/webp").contains(mime))throw new IOException("请选择 JPG、PNG 或 WebP 原图");
        String id=NativeStore.newId();File file=store.mediaFile("slides",id,mime);boolean committed=false;
        try{
            try(InputStream in=getContentResolver().openInputStream(uri);FileOutputStream out=new FileOutputStream(file)){if(in==null)throw new IOException("无法读取所选原图");byte[] bytes=new byte[65536];int n;long total=0;while((n=in.read(bytes))!=-1){total+=n;if(total>30*1024*1024)throw new IOException("照片不能超过30MB");out.write(bytes,0,n);}out.getFD().sync();}
            android.graphics.BitmapFactory.Options bounds=new android.graphics.BitmapFactory.Options();bounds.inJustDecodeBounds=true;android.graphics.BitmapFactory.decodeFile(file.getPath(),bounds);if(bounds.outWidth<=0)throw new IOException("无法读取照片");
            PhotoTimeReader.Result photoTime=PhotoTimeReader.read(this,uri,file);
            RecordingTimeMatcher.Result match=RecordingTimeMatcher.match(photoTime,matchingRecordings(),tid);
            String originalName=id+"."+NativeStore.extension(mime);
            try(Cursor cursor=getContentResolver().query(uri,new String[]{OpenableColumns.DISPLAY_NAME},null,null,null)){if(cursor!=null&&cursor.moveToFirst()){String v=cursor.getString(0);if(v!=null&&!v.isEmpty()&&v.length()<=2000&&!v.contains("\u0000"))originalName=v;}}catch(Exception ignored){}
            JSONObject metadata=NativeStore.json("id",id,"meetingId",mid,"talkId",tid,"createdAt",Ui.iso(),"capturedAt",photoTime.captureEpochMs>=0?java.time.Instant.ofEpochMilli(photoTime.captureEpochMs).toString():null,"filename",originalName,"mime",mime,"note","","important",false,"question",false,"order",nextOrder(tid),"rotation",0,"source","gallery","recordingId",match.matched?match.recordingId:null,"audioOffsetMs",match.matched?match.audioOffsetMs:null,"captureTime",photoTime.toJson(),"timeMatch",match.toJson());
            if(match.matched)metadata.put("alignmentSource","system_photo_time");
            store.put("slides",metadata);committed=true;return match.matched;
        }finally{if(!committed)file.delete();}
    }
    private void openSystemCamera(){if(!requireTalk()||!persistDrafts())return;try{startActivity(new Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA));toast("拍摄后返回会记，选择“导入原图并匹配讲解”。");}catch(ActivityNotFoundException e){toast("没有找到系统相机，请从桌面相机拍摄后导入。");}}
    private void exportReport(){
        final String target=talkId;
        if(target==null||store.get("talks",target)==null){toast("请先在上方选择一场报告");return;}
        afterStopped(()->{if(!persistDrafts())return;exportTalkId=target;safe(()->{
            Intent i=new Intent(Intent.ACTION_CREATE_DOCUMENT).setType("application/zip").addCategory(Intent.CATEGORY_OPENABLE)
                    .putExtra(Intent.EXTRA_TITLE,reportArchiveName(target));startActivityForResult(i,REQ_EXPORT);
        });});
    }
    private String reportArchiveName(String id){
        JSONObject talk=store.get("talks",id);String title=talk==null?"报告":talk.optString("title","报告");
        title=title.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]","_").trim();if(title.isEmpty())title="报告";
        if(title.length()>60)title=title.substring(0,title.offsetByCodePoints(0,Math.min(40,title.codePointCount(0,title.length()))));
        return "会记_"+title+"_"+LocalDate.now()+".zip";
    }
    private void shareReport(boolean baidu){final String target=talkId;if(target==null||store.get("talks",target)==null){toast("请先在上方选择一场报告");return;}afterStopped(()->{if(!persistDrafts())return;if(busy)return;busy=true;lockFileOrientation();ProgressDialog d=new ProgressDialog(this);d.setMessage("正在生成当前报告 ZIP…");d.setCancelable(false);d.show();String activityKey="share:"+UUID.randomUUID();store.beginActivity(activityKey);work.execute(()->{File zip=null;Exception failure=null;try{zip=MeetingShare.prepareTalk(this,store,target);}catch(Exception e){failure=e;}finally{store.endActivity(activityKey);}File result=zip;Exception error=failure;ui.post(()->{busy=false;restoreFileOrientation();if(isFinishing()||isDestroyed())return;d.dismiss();if(error!=null){toast("导出未完成："+error.getMessage());return;}safe(()->{MeetingShare.open(this,result,baidu);toast("已交给所选应用；请选择保存位置并在网盘确认上传结果。");});});});});}
    private void saveQuick(String kind){safe(()->{saveQuickDraft(kind);toast("已保存想法");});}
    private void saveQuickDraft(String kind){if(quickText==null||quickTalkId==null)return;String text=quickText.getText().toString().trim();if(text.isEmpty())return;RecordingService.Snapshot r=RecordingService.snapshot();boolean linked=r.active&&"recording".equals(r.state)&&Objects.equals(quickTalkId,r.talkId);store.put("marks",NativeStore.json("id",NativeStore.newId(),"meetingId",quickMeetingId,"talkId",quickTalkId,"type","重点".equals(kind)?"important":"疑问".equals(kind)?"question":"note","text",text,"createdAt",Ui.iso(),"recordingId",linked?r.id:null,"audioOffsetMs",linked?r.elapsedMs:null));quickText.setText("");}
    private boolean persistDrafts(){if(store==null)return true;try{saveQuickDraft("想法");if(summaryText!=null&&summaryTalkId!=null){JSONObject current=store.get("talks",summaryTalkId);String text=summaryText.getText().toString();if(current!=null&&!Objects.equals(current.optString("notes"),text))store.patch("talks",summaryTalkId,NativeStore.json("notes",text));}return true;}catch(Exception e){toast("草稿尚未保存："+e.getMessage());return false;}}
    private void switchContext(Runnable next){if(!persistDrafts())return;releasePlayer();afterStopped(next);}
    private void afterStopped(Runnable next){if(busy){toast("请等待当前文件操作完成");return;}if(permissionStarting){toast("录音正在启动，请稍候");return;}if(!RecordingService.snapshot().active){next.run();return;}new AlertDialog.Builder(this).setTitle("先保存当前录音").setMessage("此操作将结束当前录音，已拍摄页面与录音的关联会保留。").setNegativeButton("继续录音",(d,w)->renderBody()).setPositiveButton("结束并继续",(d,w)->{RecordingService.stop(this);waitStopped(next,SystemClock.elapsedRealtime());}).show();}
    private void waitStopped(Runnable next,long start){if(!RecordingService.snapshot().active){next.run();return;}if(SystemClock.elapsedRealtime()-start>15000){toast("录音仍在保存，请稍候重试");return;}ui.postDelayed(()->waitStopped(next,start),150);}
    private void openPhoto(String id){if(busy)return;if(persistDrafts())PhotoViewerActivity.open(this,id);}
    private void slideDialog(String id){JSONObject s=store.get("slides",id);if(s==null)return;LinearLayout c=Ui.column(this);c.setPadding(dp(17),dp(7),dp(17),dp(10));ImageView image=new ImageView(this);image.setScaleType(ImageView.ScaleType.FIT_CENTER);c.addView(image,new LinearLayout.LayoutParams(-1,dp(220)));image.setContentDescription("点击全屏查看，可双指缩放");image.setOnClickListener(v->openPhoto(id));c.addView(Ui.text(this,"点击图片全屏查看 · 双指缩放",12,Ui.MUTED));work.execute(()->{android.graphics.Bitmap b=Ui.bitmap(displayPhoto(s),1200,displayRotation(s));ui.post(()->image.setImageBitmap(b));});EditText note=edit("这页的备注与关键词",false);note.setText(s.optString("note"));c.addView(note);LinearLayout flags=Ui.row(this);CheckBox important=new CheckBox(this),question=new CheckBox(this);important.setText("重点");question.setText("疑问");important.setChecked(s.optBoolean("important"));question.setChecked(s.optBoolean("question"));flags.addView(important);flags.addView(question);c.addView(flags);List<JSONObject> recs=listForTalk("recordings");Spinner audios=new Spinner(this);List<String> labels=new ArrayList<>();labels.add("未关联录音");int selected=0;for(int i=0;i<recs.size();i++){JSONObject r=recs.get(i);labels.add(r.optString("name","录音")+" · "+Ui.clock(r.optLong("durationMs")));if(r.optString("id").equals(s.optString("recordingId")))selected=i+1;}audios.setAdapter(new ArrayAdapter<>(this,android.R.layout.simple_spinner_dropdown_item,labels));audios.setSelection(selected);c.addView(audios);EditText offset=edit("音频时间（秒）",true);offset.setInputType(InputType.TYPE_CLASS_NUMBER|InputType.TYPE_NUMBER_FLAG_DECIMAL);offset.setText(String.format(Locale.ROOT,"%.1f",s.optDouble("audioOffsetMs",0)/1000));c.addView(offset);JSONObject captureProof=s.optJSONObject("captureTime"),matchProof=s.optJSONObject("timeMatch");if(captureProof!=null)c.addView(Ui.text(this,captureProof.optString("warning"),11,Ui.MUTED));if(matchProof!=null&&!matchProof.optString("warning").isEmpty())c.addView(Ui.text(this,matchProof.optString("warning"),11,Ui.MUTED));c.addView(Ui.text(this,"回听自动提前 5 秒；可手动选择录音并校准秒数。",11,Ui.MUTED));LinearLayout controls=Ui.row(this);final int[] rotation={s.optInt("rotation")};Button rotate=Ui.button(this,"旋转",false,()->{rotation[0]=(rotation[0]+90)%360;image.setRotation(image.getRotation()+90);});Ui.equal(controls,rotate);Ui.equal(controls,Ui.button(this,"前移",false,()->move(id,-1)));Ui.equal(controls,Ui.button(this,"后移",false,()->move(id,1)));c.addView(controls);ScrollView scroll=new ScrollView(this);scroll.addView(c);AlertDialog dialog=new AlertDialog.Builder(this).setTitle("PPT 页与讲解").setView(scroll).setNegativeButton("删除",null).setNeutralButton("回听",null).setPositiveButton("保存",null).create();Checked save=()->{int ix=audios.getSelectedItemPosition();String rid=ix>0?recs.get(ix-1).optString("id"):null;double seconds=0;try{seconds=Double.parseDouble(offset.getText().toString());}catch(Exception ignored){}seconds=Math.min(2592000,Math.max(0,Double.isFinite(seconds)?seconds:0));String previous=s.isNull("recordingId")?null:s.optString("recordingId");long editedOffset=Math.round(seconds*1000);long displayedOriginal=Math.round(s.optLong("audioOffsetMs")/100.0)*100;boolean changed=!Objects.equals(previous,rid)||(rid!=null&&editedOffset!=displayedOriginal);long selectedOffset=!changed&&rid!=null?s.optLong("audioOffsetMs"):editedOffset;JSONObject fields=NativeStore.json("note",note.getText().toString(),"important",important.isChecked(),"question",question.isChecked(),"rotation",rotation[0],"recordingId",rid,"audioOffsetMs",rid==null?null:selectedOffset);if(changed){fields.put("alignmentSource","manual");fields.put("timeMatch",JSONObject.NULL);}store.patch("slides",id,fields);};image.setOnClickListener(v->safe(()->{save.run();openPhoto(id);}));c.addView(Ui.button(this,"识别 / 校正 PPT 页面",false,()->safe(()->{save.run();dialog.dismiss();PptCropDialog.show(this,store,id,this::renderBody);})));dialog.setOnShowListener(v->{dialog.getButton(-1).setOnClickListener(b->safe(()->{save.run();dialog.dismiss();renderBody();}));dialog.getButton(-3).setOnClickListener(b->safe(()->{save.run();JSONObject updated=store.get("slides",id);if(updated.isNull("recordingId")){toast("请先关联录音");return;}dialog.dismiss();play(updated.optString("recordingId"),updated.optLong("audioOffsetMs"));}));dialog.getButton(-2).setOnClickListener(b->new AlertDialog.Builder(this).setMessage("删除这一页和备注？录音会保留。").setNegativeButton("取消",null).setPositiveButton("删除",(a,w)->safe(()->{File f=store.photoFile(id);store.remove("slides",id);f.delete();store.processedPhotoFile(id).delete();dialog.dismiss();renderBody();})).show());});dialog.setOnCancelListener(d->safe(()->{save.run();renderBody();}));dialog.show();}
    private void move(String id,int delta){safe(()->{List<JSONObject> ss=slides();for(int i=0;i<ss.size();i++)if(ss.get(i).optString("id").equals(id)&&i+delta>=0&&i+delta<ss.size()){JSONObject a=ss.get(i),b=ss.get(i+delta);long order=a.optLong("order");a.put("order",b.optLong("order"));b.put("order",order);store.batch(new JSONArray().put(op("slides",a)).put(op("slides",b)));toast("顺序已调整");break;}});}
    private File displayPhoto(JSONObject slide){File cropped=store.processedPhotoFile(slide.optString("id"));return slide.optJSONObject("pptCrop")!=null&&cropped.isFile()?cropped:store.photoFile(slide.optString("id"));}
    private int displayRotation(JSONObject slide){JSONObject crop=slide.optJSONObject("pptCrop");return crop!=null&&store.processedPhotoFile(slide.optString("id")).isFile()?(slide.optInt("rotation")-crop.optInt("baseRotation")+360)%360:slide.optInt("rotation");}
    private void enhanceAudio(String id){afterStopped(()->new AlertDialog.Builder(this).setTitle("生成增强音频？").setMessage("在本机适度降低稳定底噪与低频杂音，另存一份增强 WAV。原录音、采样时长与 PPT 时间点保留。无法恢复没有录下的声音或完全消除会场混响；生成字幕时仍默认使用原录音。").setNegativeButton("取消",null).setPositiveButton("开始增强",(dialog,which)->async("正在本机处理音频…",()->{
        JSONObject recording=store.get("recordings",id);if(recording==null||!("complete".equals(recording.optString("status"))||"interrupted".equals(recording.optString("status"))))throw new IOException("请先结束并保存录音");
        File target=store.enhancedAudioFile(id),pending=new File(target.getPath()+"."+NativeStore.newId()+".pending"),backup=new File(target.getPath()+"."+NativeStore.newId()+".previous");boolean moved=false,installed=false,committed=false;
        try{AudioEnhancer.Result result=AudioEnhancer.enhance(store.audioFile(id),pending);
            synchronized(store){try{if(target.exists()){java.nio.file.Files.move(target.toPath(),backup.toPath(),java.nio.file.StandardCopyOption.ATOMIC_MOVE);moved=true;}java.nio.file.Files.move(pending.toPath(),target.toPath(),java.nio.file.StandardCopyOption.ATOMIC_MOVE);installed=true;store.patch("recordings",id,NativeStore.json("enhancement",NativeStore.json("version",1,"method",AudioEnhancer.METHOD_ID,"createdAt",Ui.iso(),"frames",result.frames,"durationMs",result.durationMs,"warning",result.warning)));committed=true;}
            catch(Exception error){if(installed)target.delete();if(moved)java.nio.file.Files.move(backup.toPath(),target.toPath(),java.nio.file.StandardCopyOption.ATOMIC_MOVE);throw error;}}
            return "增强音频已保存，请先对比回听。"+result.warning;
        }finally{pending.delete();if(committed)backup.delete();}
    })).show());}
    private boolean cleanupBlocked() {
        if (busy || permissionStarting) { toast("请等待当前操作完成"); return true; }
        if (RecordingService.snapshot().active) { toast("请先结束并保存录音，再删除资料"); return true; }
        for (JSONObject video : list("videos", null)) if (videoBusy(video)) {
            toast("请等待视频保存完成，再删除资料"); return true;
        }
        return false;
    }

    private void requestCleanup(final boolean all) {
        if (cleanupBlocked() || !persistDrafts()) return;
        final String target = talkId;
        if (!all && store.get("talks", target) == null) { toast("请先选择要删除的演讲"); return; }
        final List<String> labels = new ArrayList<>();
        for (JSONObject talk : list("talks", null)) if (all || Objects.equals(target, talk.optString("id")))
            labels.add(talk.optString("title", "未命名演讲") + (talk.optString("speaker").isEmpty() ? "" : " · " + talk.optString("speaker")));
        busy = true; lockFileOrientation();
        ProgressDialog progress = new ProgressDialog(this);
        progress.setMessage("正在统计资料与储存空间…"); progress.setCancelable(false); progress.show();
        work.execute(() -> {
            MeetingDataCleanup.Plan plan = null; Exception failure = null;
            try { plan = all ? MeetingDataCleanup.planAll(store) : MeetingDataCleanup.planTalk(store, target); }
            catch (Exception error) { failure = error; }
            final MeetingDataCleanup.Plan ready = plan; final Exception error = failure;
            ui.post(() -> {
                if (isFinishing() || isDestroyed()) return;
                progress.dismiss();
                if (error != null) { busy = false; restoreFileOrientation(); toast("无法删除：" + error.getMessage()); return; }
                reviewCleanup(ready, labels);
            });
        });
    }

    private void reviewCleanup(final MeetingDataCleanup.Plan plan, List<String> labels) {
        StringBuilder text = new StringBuilder();
        text.append(plan.all ? "清空本 APP 内的全部会议与演讲。\n\n" : "删除所选演讲及其照片、录音、视频、字幕、笔记与总结。\n\n");
        text.append(plan.talkCount).append(" 场演讲 · ").append(plan.mediaCount).append(" 份媒体\n")
                .append(plan.fileCount).append(" 个本机文件 · 预计释放 ").append(formatBytes(plan.bytes)).append("\n\n");
        for (int i = 0; i < Math.min(8, labels.size()); i++) text.append("• ").append(labels.get(i)).append('\n');
        if (labels.size() > 8) text.append("…另有 ").append(labels.size() - 8).append(" 场\n");
        text.append('\n');
        for (String warning : plan.warnings) text.append(warning).append("\n\n");
        text.append("确认后永久删除，无法在 APP 内撤销。重要资料请先完成导出备份。");
        TextView detail = Ui.text(this, text.toString(), 14, Ui.INK);
        detail.setPadding(dp(22), dp(10), dp(22), dp(10));
        ScrollView scroll = new ScrollView(this); scroll.addView(detail);
        AlertDialog confirm = new AlertDialog.Builder(this)
                .setTitle(plan.all ? "清空全部会议资料？" : "删除当前演讲？")
                .setView(scroll).setNegativeButton("取消", (d, w) -> finishCleanupReview())
                .setPositiveButton("永久删除", (d, w) -> executeCleanup(plan))
                .setOnCancelListener(d -> finishCleanupReview()).create();
        confirm.setOnShowListener(d -> confirm.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(Color.rgb(160, 44, 39)));
        confirm.show();
    }

    private void finishCleanupReview() { busy = false; restoreFileOrientation(); }

    private void executeCleanup(MeetingDataCleanup.Plan plan) {
        if (RecordingService.snapshot().active) { finishCleanupReview(); toast("录音状态已变化，请结束录音后重新确认"); return; }
        releasePlayer(); releaseVideo();
        // Drafts were saved before the plan. Detached views must never write
        // deleted talks back when onPause or renderBody runs after the commit.
        quickText = summaryText = null;
        quickTalkId = quickMeetingId = summaryTalkId = null;
        pendingGalleryMeetingId = pendingGalleryTalkId = exportTalkId = null;
        ProgressDialog progress = new ProgressDialog(this);
        progress.setMessage("正在删除已确认的资料…"); progress.setCancelable(false); progress.show();
        work.execute(() -> {
            MeetingDataCleanup.Result result = null; Exception failure = null;
            try { result = MeetingDataCleanup.execute(plan); } catch (Exception error) { failure = error; }
            final MeetingDataCleanup.Result done = result; final Exception error = failure;
            ui.post(() -> {
                busy = false; restoreFileOrientation();
                if (isFinishing() || isDestroyed()) return;
                progress.dismiss(); pageLimit = 20; selectValid(); renderBody();
                if (error != null) { toast("删除未完成：" + error.getMessage()); return; }
                String message = "已删除 " + done.deletedTalks + " 场演讲、" + done.deletedFiles + " 个文件，已清理 " + formatBytes(done.releasedBytes) + "。";
                if (!done.failures.isEmpty()) message += "\n\n还有 " + done.failures.size() + " 项文件未清理。可在‘备份 → 清空全部会议资料’重新确认并重试。";
                new AlertDialog.Builder(this).setTitle(done.failures.isEmpty() ? "资料已清理" : "部分资料已清理")
                        .setMessage(message).setPositiveButton("知道了", null).show();
            });
        });
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024) return bytes + " B";
        double value = bytes; String[] units = {"B", "KB", "MB", "GB"}; int unit = 0;
        while (value >= 1024 && unit < units.length - 1) { value /= 1024; unit++; }
        return String.format(Locale.ROOT, "%.1f %s", value, units[unit]);
    }

    private void syncReviewVisibility(boolean recordingActive) {
        if(reviewPlayback==null)return;
        boolean visible="整理".equals(tab)&&talkId!=null&&!recordingActive&&!listForTalk("recordings").isEmpty();
        reviewPlayback.getView().setVisibility(visible?View.VISIBLE:View.GONE);
    }
    private boolean showReviewPlayer() {
        if(reviewPlayback==null)return false;
        if(RecordingService.snapshot().active){toast("请先结束录音，再回听，避免回放声音被录入");return false;}
        if(!"整理".equals(tab)){if(!persistDrafts())return false;tab="整理";renderBody();}
        releaseVideo();reviewPlayback.setContext(meetingId,talkId);reviewPlayback.onResume();syncReviewVisibility(false);return true;
    }
    private void playRecording(String id,boolean enhanced){if(showReviewPlayer())reviewPlayback.playPreservingPosition(id,enhanced);}
    private void play(String id,long offset){playAudio(id,Math.max(0,offset-5000),false);}
    private void playAudio(String id,long offset,boolean enhanced){if(showReviewPlayer())reviewPlayback.play(id,Math.max(0,offset),enhanced);}
    private void releasePlayer(){if(reviewPlayback!=null)reviewPlayback.stop();}
    private boolean requireTalk(){if(meetingId==null||talkId==null){editEntity(true,false);return false;}return true;}
    private EditText edit(String hint,boolean single){EditText e=new EditText(this);e.setHint(hint);e.setTextColor(Ui.INK);e.setTextSize(14);e.setSingleLine(single);if(!single)e.setInputType(InputType.TYPE_CLASS_TEXT|InputType.TYPE_TEXT_FLAG_MULTI_LINE);e.setPadding(dp(5),dp(12),dp(5),dp(12));return e;}
    private List<JSONObject> list(String collection,String mid){List<JSONObject> out=new ArrayList<>();JSONArray a=store.all(collection);for(int i=0;i<a.length();i++){JSONObject v=a.optJSONObject(i);if(v!=null&&(mid==null||mid.equals(v.optString("meetingId"))))out.add(v);}return out;}
    private List<JSONObject> listForTalk(String collection){List<JSONObject> out=new ArrayList<>();for(JSONObject v:list(collection,meetingId))if(Objects.equals(talkId,v.optString("talkId")))out.add(v);return out;}
    private List<JSONObject> slides(){List<JSONObject> out=listForTalk("slides");out.sort(Comparator.comparingLong(v->v.optLong("order")));return out;}
    private JSONObject find(List<JSONObject> values,String id){for(JSONObject v:values)if(Objects.equals(id,v.optString("id")))return v;return null;}
    private long nextOrder(String tid){long max=0;for(JSONObject v:list("slides",null))if(tid.equals(v.optString("talkId")))max=Math.max(max,v.optLong("order"));return max+1;}
    private interface Checked{void run()throws Exception;}
    private void safe(Checked action){try{action.run();}catch(Exception e){toast(e.getMessage()==null?"操作未完成，原有资料保留":e.getMessage());}}
    private void lockFileOrientation(){fileOperationOrientation=getRequestedOrientation();setRequestedOrientation(android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LOCKED);}
    private void restoreFileOrientation(){if(!isFinishing()&&!isDestroyed())setRequestedOrientation(fileOperationOrientation);}
    private void async(String message,Callable<String> task) {
        if (busy) { toast("请等待当前操作完成"); return; }
        releasePlayer();
        final String activityKey = "main:" + UUID.randomUUID();
        try { store.beginActivity(activityKey); } catch (Exception error) { toast(error.getMessage()); return; }
        busy = true; lockFileOrientation();
        ProgressDialog dialog = new ProgressDialog(this);
        dialog.setMessage(message); dialog.setCancelable(false); dialog.show();
        try {
            work.execute(() -> {
                String result;
                try { result = task.call(); } catch (Exception error) { result = "操作未完成：" + error.getMessage(); }
                finally { store.endActivity(activityKey); }
                final String text = result;
                ui.post(() -> {
                    busy = false; restoreFileOrientation();
                    if (!isFinishing() && !isDestroyed()) { dialog.dismiss(); selectValid(); renderBody(); toast(text); }
                });
            });
        } catch (RuntimeException error) {
            store.endActivity(activityKey); busy = false; restoreFileOrientation(); dialog.dismiss(); toast("当前页面已关闭，请重新打开后操作");
        }
    }

    private int dp(int n){return Ui.dp(this,n);}
    private void toast(String text){Toast.makeText(this,text,Toast.LENGTH_LONG).show();}
}
