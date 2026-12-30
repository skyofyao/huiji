package com.skyofyao.huiji;

import android.app.*;
import android.content.*;
import android.graphics.Color;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.*;
import android.text.InputType;
import android.widget.*;
import org.json.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/** Post-meeting transcription. Cloud orders survive Activity recreation; keys remain device-local. */
public final class SubtitleActivity extends Activity {
    private NativeStore store;
    private String recordingId, selectedId, pendingExportId, pendingFormat;
    private LinearLayout body;
    private ReviewPlaybackPanel reviewPlayback;
    private final Handler main = new Handler(Looper.getMainLooper());
    private boolean resumed;
    private int pageSize = 30;
    private String lastState = "";
    private static final int EXPORT = 451;
    private final Runnable poll = new Runnable() { public void run() {
        if (!resumed) return;
        try {
            JSONObject current = selected();
            if (current != null && "pending".equals(current.optString("status")) && !TranscriptionJobs.busy(selectedId)) {
                long interval = Math.max(15000, Math.min(60000, current.optLong("estimatedMs", 30000)));
                if (System.currentTimeMillis() - current.optLong("lastQueryAt") >= interval)
                    TranscriptionJobs.query(SubtitleActivity.this, store, selectedId, false);
            }
            String state = stateKey();
            if (!state.equals(lastState)) { lastState = state; render(); }
        } catch (Exception error) { /* Manual query shows actionable errors; polling never uploads. */ }
        main.postDelayed(this, 1500);
    }};

    @Override public void onCreate(Bundle saved) {
        super.onCreate(saved);store=NativeStore.get(this);recordingId=getIntent().getStringExtra("recordingId");
        if(recordingId==null||store.get("recordings",recordingId)==null){finish();return;}
        if(saved!=null){selectedId=saved.getString("selectedId");pendingExportId=saved.getString("pendingExportId");pendingFormat=saved.getString("pendingFormat");pageSize=saved.getInt("pageSize",30);}
        LinearLayout root=Ui.column(this);root.setBackgroundColor(Ui.BG);Ui.insets(this,root);setContentView(root);
        LinearLayout header=Ui.row(this);header.setPadding(dp(16),dp(8),dp(16),dp(8));
        header.addView(Ui.text(this,"字幕与转写",22,Ui.INK),new LinearLayout.LayoutParams(0,-2,1));header.addView(Ui.button(this,"返回",false,this::finish));root.addView(header);
        // Fixed transport and current PPT preview stay outside the subtitle ScrollView.
        reviewPlayback=new ReviewPlaybackPanel(this,store);
        JSONObject reviewRecording=store.get("recordings",recordingId);
        reviewPlayback.setContext(reviewRecording.optString("meetingId"),reviewRecording.optString("talkId"));
        if(saved!=null)reviewPlayback.restoreState(saved,"subtitleReview");
        LinearLayout.LayoutParams playbackParams=new LinearLayout.LayoutParams(-1,-2);
        playbackParams.setMargins(dp(8),0,dp(8),dp(5));root.addView(reviewPlayback.getView(),playbackParams);
        ScrollView scroll=new ScrollView(this);body=Ui.column(this);body.setPadding(dp(16),dp(5),dp(16),dp(30));scroll.addView(body);root.addView(scroll,new LinearLayout.LayoutParams(-1,0,1));
        for(JSONObject value:versions())TranscriptionJobs.recover(store,value.optString("id"));
        chooseValid();render();
    }
    @Override protected void onSaveInstanceState(Bundle saved){if(reviewPlayback!=null)reviewPlayback.saveState(saved,"subtitleReview");super.onSaveInstanceState(saved);saved.putString("selectedId",selectedId);saved.putString("pendingExportId",pendingExportId);saved.putString("pendingFormat",pendingFormat);saved.putInt("pageSize",pageSize);}
    @Override protected void onResume(){super.onResume();resumed=true;if(reviewPlayback!=null)reviewPlayback.onResume();if(body!=null){main.removeCallbacks(poll);main.post(poll);}}
    @Override protected void onPause(){resumed=false;main.removeCallbacks(poll);if(reviewPlayback!=null)reviewPlayback.onPause();super.onPause();}
    @Override protected void onDestroy(){main.removeCallbacksAndMessages(null);if(reviewPlayback!=null)reviewPlayback.release();super.onDestroy();}

    private List<JSONObject> versions(){List<JSONObject> out=new ArrayList<>();JSONArray all=store.all("transcripts");for(int i=0;i<all.length();i++){JSONObject value=all.optJSONObject(i);if(value!=null&&recordingId.equals(value.optString("recordingId")))out.add(value);}out.sort((a,b)->b.optString("createdAt").compareTo(a.optString("createdAt")));return out;}
    private JSONObject selected(){return selectedId==null?null:store.get("transcripts",selectedId);}
    private void chooseValid(){List<JSONObject> values=versions();if(selected()==null)selectedId=values.isEmpty()?null:values.get(0).optString("id");}
    private String stateKey(){StringBuilder key=new StringBuilder(String.valueOf(selectedId));for(JSONObject value:versions())key.append('|').append(value.optString("id")).append(':').append(value.optString("updatedAt")).append(':').append(value.optString("status")).append(':').append(TranscriptionJobs.busy(value.optString("id")));return key.toString();}
    private String label(JSONObject value){String state=value.optString("status");return "complete".equals(state)?"已生成":"pending".equals(state)?"云端处理中":"uploading".equals(state)?"正在上传":"interrupted".equals(state)?"上传结果待核实":"转写未完成";}
    private void render(){
        chooseValid();body.removeAllViews();JSONObject recording=store.get("recordings",recordingId);
        if(recording==null){finish();return;}
        if(reviewPlayback!=null)reviewPlayback.setContext(recording.optString("meetingId"),recording.optString("talkId"));
        LinearLayout intro=Ui.card(this);intro.addView(Ui.text(this,recording.optString("name","报告录音"),17,Ui.INK));
        intro.addView(Ui.text(this,"讯飞录音文件转写大模型 · "+Ui.clock(recording.optLong("durationMs")),12,Ui.MUTED));Ui.gap(intro,10);
        intro.addView(Ui.text(this,"原始录音和页时间点保留。字幕可逐句回听、修改，并导出 SRT / VTT / TXT。长录音识别需要等待，提交成功后可退出，回来继续查询。",13,Ui.MUTED));
        LinearLayout actions=Ui.row(this);Ui.equal(actions,Ui.button(this,"生成新字幕",true,this::confirmUpload));Ui.equal(actions,Ui.button(this,"讯飞配置",false,()->XfyunSettings.show(this,()->{lastState="";render();})));intro.addView(actions);
        LinearLayout audio=Ui.row(this);
        Ui.equal(audio,Ui.button(this,"回听原录音",false,()->reviewPlayback.playPreservingPosition(recordingId,false)));
        if(recording.optJSONObject("enhancement")!=null&&store.enhancedAudioFile(recordingId).isFile())Ui.equal(audio,Ui.button(this,"回听增强版",false,()->reviewPlayback.playPreservingPosition(recordingId,true)));
        intro.addView(audio);body.addView(intro);
        List<JSONObject> values=versions();if(values.isEmpty()){body.addView(Ui.text(this,"还没有字幕。先开通讯飞服务并填写配置，再选择生成。",14,Ui.MUTED));body.addView(Ui.button(this,"查看讯飞开通说明",false,()->openUrl(XfyunClient.DOCUMENTATION_URL)));return;}
        Spinner selector=new Spinner(this);List<String> names=new ArrayList<>();int index=0;for(int i=0;i<values.size();i++){JSONObject value=values.get(i);names.add(label(value)+" · "+("enhanced".equals(value.optString("source"))?"增强音频":"原始录音")+" · "+(values.size()-i));if(value.optString("id").equals(selectedId))index=i;}
        selector.setAdapter(new ArrayAdapter<>(this,android.R.layout.simple_spinner_dropdown_item,names));selector.setSelection(index);selector.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener(){public void onNothingSelected(AdapterView<?> p){}public void onItemSelected(AdapterView<?> p,android.view.View v,int i,long id){String next=values.get(i).optString("id");if(!next.equals(selectedId)){selectedId=next;pageSize=30;lastState="";render();}}});body.addView(selector);
        JSONObject value=selected();if(value==null)return;String id=value.optString("id"),state=value.optString("status");
        LinearLayout info=Ui.card(this);info.addView(Ui.text(this,label(value),18,Ui.INK));
        if(!value.optString("error").isEmpty())info.addView(Ui.text(this,value.optString("error"),13,Ui.MUTED));
        if("pending".equals(state)){
            info.addView(Ui.text(this,"订单已提交。此页会自动查询，也可以稍后回来继续；不会自动重新上传。",12,Ui.MUTED));
            if(value.optInt("queryCount")>=100)info.addView(Ui.text(this,"自动查询已暂停。可手动继续获取，或到讯飞控制台检查订单；无需重新上传。",12,Ui.MUTED));
            TextView order=Ui.text(this,"讯飞订单："+value.optString("orderId"),11,Ui.MUTED);order.setTextIsSelectable(true);info.addView(order);
            Button query=Ui.button(this,"查询进度 / 继续获取",true,()->safe(()->{TranscriptionJobs.query(this,store,id,true);lastState="";render();}));query.setEnabled(!TranscriptionJobs.busy(id));info.addView(query);
            info.addView(Ui.button(this,"打开讯飞控制台",false,()->openUrl(XfyunClient.CONSOLE_URL)));
        }else if("uploading".equals(state)){
            info.addView(Ui.text(this,"请保持应用在前台直到收到订单号。后台上传可能被系统中断。取消后请先核实讯飞订单再重新提交。",12,Ui.MUTED));
            info.addView(Ui.button(this,"取消本次上传",false,()->new AlertDialog.Builder(this).setMessage("取消本地上传后，讯飞可能已经收到文件。是否取消？").setNegativeButton("继续上传",null).setPositiveButton("取消上传",(d,w)->TranscriptionJobs.cancel(id)).show()));
        }else if("interrupted".equals(state)){
            info.addView(Ui.button(this,"去讯飞核实订单",false,()->openUrl(XfyunClient.CONSOLE_URL)));
        }
        body.addView(info);
        if(!"complete".equals(state))return;
        JSONArray segments=value.optJSONArray("segments");if(segments==null)segments=new JSONArray();
        LinearLayout export=Ui.card(this);export.addView(Ui.text(this,"字幕 · "+segments.length()+" 句",17,Ui.INK));
        LinearLayout files=Ui.row(this);for(String format:new String[]{"srt","vtt","txt"})Ui.equal(files,Ui.button(this,format.toUpperCase(Locale.ROOT),false,()->export(id,format)));export.addView(files);body.addView(export);
        for(int i=0;i<Math.min(pageSize,segments.length());i++){
            JSONObject segment=segments.optJSONObject(i);if(segment==null)continue;final int position=i;LinearLayout card=Ui.card(this);
            card.addView(Ui.text(this,Ui.clock(segment.optLong("startMs"))+" → "+Ui.clock(segment.optLong("endMs"))+(segment.optString("speaker").isEmpty()?"":" · 说话人 "+segment.optString("speaker")),12,Ui.MUTED));
            card.addView(Ui.text(this,segment.optString("text"),15,Ui.INK));LinearLayout row=Ui.row(this);
            Ui.equal(row,Ui.button(this,"回听这一句",false,()->play(value,segment.optLong("startMs"))));Ui.equal(row,Ui.button(this,"校对文字 / 时间",false,()->editSegment(id,position)));card.addView(row);body.addView(card);
        }
        if(segments.length()>pageSize)body.addView(Ui.button(this,"再显示 30 句",false,()->{pageSize+=30;render();}));
    }
    private void confirmUpload(){
        JSONObject recording=store.get("recordings",recordingId);if(recording==null)return;
        if(!XfyunSettings.isConfigured(this)){XfyunSettings.show(this,this::render);return;}
        boolean enhanced=recording.optJSONObject("enhancement")!=null&&store.enhancedAudioFile(recordingId).isFile();
        final int[] chosen={0};String[] choices=enhanced?new String[]{"原始录音（默认）","增强音频"}:new String[]{"原始录音"};
        LinearLayout content=Ui.column(this);content.setPadding(dp(20),dp(8),dp(20),dp(8));
        content.addView(Ui.text(this,"将上传所选音频到讯飞，按你的讯飞账号额度和套餐计费。请先确认录音可上传；若之前上传结果未确认，请先在控制台核实订单。",13,Ui.INK));
        Spinner source=new Spinner(this);source.setAdapter(new ArrayAdapter<>(this,android.R.layout.simple_spinner_dropdown_item,choices));source.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener(){public void onNothingSelected(AdapterView<?> p){}public void onItemSelected(AdapterView<?> p,android.view.View v,int i,long id){chosen[0]=i;}});content.addView(source);
        new AlertDialog.Builder(this).setTitle("上传并生成新一版字幕？").setView(content).setNegativeButton("取消",null).setPositiveButton("确认上传",(d,w)->safe(()->{selectedId=TranscriptionJobs.submit(this,store,recordingId,chosen[0]==1);pageSize=30;lastState="";render();})).show();
    }
    private void editSegment(String id,int position){safe(()->{
        JSONObject current=store.get("transcripts",id);if(current==null||!"complete".equals(current.optString("status")))return;
        JSONObject segment=current.getJSONArray("segments").getJSONObject(position);
        LinearLayout form=Ui.column(this);form.setPadding(dp(18),dp(6),dp(18),dp(6));EditText text=new EditText(this);text.setText(segment.optString("text"));text.setMinLines(3);form.addView(text);
        EditText start=timeField("开始（秒）",segment.optLong("startMs")),end=timeField("结束（秒）",segment.optLong("endMs"));form.addView(start);form.addView(end);
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle("校对第 "+(position+1)+" 句").setView(form).setNegativeButton("取消",null).setPositiveButton("保存",null).create();
        dialog.setOnShowListener(v->dialog.getButton(-1).setOnClickListener(b->safe(()->{
            JSONObject latest=store.get("transcripts",id);JSONArray rows=new JSONArray(latest.getJSONArray("segments").toString());JSONObject row=rows.getJSONObject(position);
            row.put("text",text.getText().toString()).put("startMs",millis(start)).put("endMs",millis(end));
            JSONArray validated=SubtitleUtils.validate(rows);long limit=store.get("recordings",recordingId).optLong("durationMs")+1000;for(int i=0;i<validated.length();i++)if(validated.optJSONObject(i).optLong("endMs")>limit)throw new IOException("字幕时间不能超过这段录音的长度");store.patch("transcripts",id,NativeStore.json("segments",validated,"updatedAt",Ui.iso()));dialog.dismiss();lastState="";render();
        })));dialog.show();
    });}
    private EditText timeField(String hint,long ms){EditText field=new EditText(this);field.setHint(hint);field.setInputType(InputType.TYPE_CLASS_NUMBER|InputType.TYPE_NUMBER_FLAG_DECIMAL);field.setText(String.format(Locale.ROOT,"%.3f",ms/1000.0));return field;}
    private long millis(EditText field)throws IOException{try{double value=Double.parseDouble(field.getText().toString());if(!Double.isFinite(value)||value<0||value>2592000)throw new NumberFormatException();return Math.round(value*1000);}catch(NumberFormatException e){throw new IOException("请输入有效的秒数");}}
    private void play(JSONObject transcript,long offset){
        if(reviewPlayback==null)return;
        boolean enhanced="enhanced".equals(transcript.optString("source"))&&store.enhancedAudioFile(recordingId).isFile();
        reviewPlayback.play(recordingId,Math.max(0,offset-300),enhanced);
    }
    private void export(String id,String format){pendingExportId=id;pendingFormat=format;startActivityForResult(new Intent(Intent.ACTION_CREATE_DOCUMENT).setType("vtt".equals(format)?"text/vtt":"text/plain").addCategory(Intent.CATEGORY_OPENABLE).putExtra(Intent.EXTRA_TITLE,"会记字幕_"+recordingId+"."+format),EXPORT);}
    @Override protected void onActivityResult(int request,int result,Intent data){super.onActivityResult(request,result,data);if(request!=EXPORT||result!=RESULT_OK||data==null||data.getData()==null)return;String id=pendingExportId,format=pendingFormat;pendingExportId=null;pendingFormat=null;safe(()->{JSONObject value=id==null?null:store.get("transcripts",id);if(value==null)throw new IOException("请重新选择字幕再导出");JSONArray rows=value.getJSONArray("segments");String output="srt".equals(format)?SubtitleUtils.toSrt(rows):"vtt".equals(format)?SubtitleUtils.toVtt(rows):SubtitleUtils.toTxt(rows);try(OutputStream stream=getContentResolver().openOutputStream(data.getData(),"w")){if(stream==null)throw new IOException("无法写入所选位置");stream.write(output.getBytes(StandardCharsets.UTF_8));}toast("字幕已导出");});}
    private void openUrl(String url){safe(()->startActivity(new Intent(Intent.ACTION_VIEW,Uri.parse(url))));}
    private interface Action{void run()throws Exception;}
    private void safe(Action action){try{action.run();}catch(Exception error){toast(error.getMessage()==null?"操作未完成，现有内容保留":error.getMessage());}}
    private void toast(String text){Toast.makeText(this,text,Toast.LENGTH_LONG).show();}
    private int dp(int value){return Ui.dp(this,value);}
}
