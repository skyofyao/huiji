package com.skyofyao.huiji;

import android.content.Context;
import org.json.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.zip.*;

/** Real MP4 report archive, downgrade protection, recovery, and native/web/native preservation. */
public final class VideoArchiveTest {
    private static int checks;
    private interface Action { void run() throws Exception; }
    private static void check(boolean value,String message){checks++;if(!value)throw new AssertionError(message);}
    private static void reject(Action action,String label)throws Exception{try{action.run();throw new AssertionError("Accepted "+label);}catch(IOException expected){checks++;}}
    private static JSONObject put(String kind,JSONObject value){return NativeStore.json("type","put","collection",kind,"value",value);}
    private static byte[] bytes(ZipFile zip,String name)throws Exception{try(InputStream in=zip.getInputStream(zip.getEntry(name));ByteArrayOutputStream out=new ByteArrayOutputStream()){byte[] b=new byte[8192];int n;while((n=in.read(b))!=-1)out.write(b,0,n);return out.toByteArray();}}
    private static JSONObject manifest(File file)throws Exception{try(ZipFile zip=new ZipFile(file)){return new JSONObject(new String(bytes(zip,"manifest.json"),StandardCharsets.UTF_8));}}
    private static JSONObject video(String id,String mid,String tid,String rid,String status,String mux,boolean audio)throws Exception{
        return NativeStore.json("id",id,"meetingId",mid,"talkId",tid,"filename","演示 <video>.mp4","mime","video/mp4","createdAt",1000,"startedAt",1000,"endedAt",2000,"durationMs",1000,"width",160,"height",90,"rotation",90,"status",status,"hasAudio",audio,"recordingId",rid,"audioOffsetMs",rid==null?null:0,"videoStartBootTimeNs","9876543210123456","videoEndBootTimeNs","9876544210123456","alignmentSource","start_estimate","muxStatus",mux,"error","failed".equals(mux)?"声音合成失败，已保留原视频和录音":"","note","<script>备注</script>","audioHasGaps",true);
    }
    public static void main(String[] args)throws Exception{
        File out=new File(args[0]);out.mkdirs();File mp4=new File(args[1]);byte[] original=Files.readAllBytes(mp4.toPath());
        NativeStore store=NativeStore.get(new Context(new File(out,"video-store-"+UUID.randomUUID())));MeetingArchive archive=new MeetingArchive(store);
        if(args.length>2&&"--verify-web-return".equals(args[2])){
            JSONObject result;try(InputStream in=new FileInputStream(new File(out,"video-via-web.zip"))){result=archive.importMeeting(in);}
            check(result.getInt("videoCount")==2,"web return video count");JSONArray imported=store.all("videos");
            for(int i=0;i<imported.length();i++){JSONObject v=imported.getJSONObject(i);check(Arrays.equals(original,Files.readAllBytes(store.videoFile(v.getString("id")).toPath())),"native-web-native MP4 bytes unchanged");check(store.get("recordings",v.getString("recordingId")).getString("talkId").equals(v.getString("talkId")),"native-web-native WAV reference remapped");check(v.getString("videoStartBootTimeNs").equals("9876543210123456"),"native-web-native exact >53-bit clock");check(v.optBoolean("audioHasGaps"),"native-web-native gaps evidence");}
            System.out.println("PASS "+checks+" native-web-native video assertions");return;
        }
        check(store.all("videos").length()==0,"old/new empty data initialize video collection");
        String mid="video-meeting",tid="video-report",other="other-report",rid="video-wav",at="2026-10-17T00:00:00Z";
        JSONObject meeting=NativeStore.json("id",mid,"title","视频报告","date","2026-10-17","location","上海","createdAt",at,"updatedAt",at);
        JSONObject talk=NativeStore.json("id",tid,"meetingId",mid,"title","当前报告","speaker","讲者","tags","演示","notes","报告总结","createdAt",at);
        JSONObject recording=NativeStore.json("id",rid,"meetingId",mid,"talkId",tid,"name","原报告WAV","mime","audio/wav","startedAt",at,"endedAt",at,"durationMs",0,"status","interrupted","chunkCount",0);
        store.batch(new JSONArray().put(put("meetings",meeting)).put(put("talks",talk)).put(put("talks",NativeStore.copyObject(talk).put("id",other))).put(put("recordings",recording)));
        File legacy=new File(out,"video-empty-v1.zip");try(OutputStream dest=new FileOutputStream(legacy)){archive.exportTalk(tid,dest);}check(manifest(legacy).getInt("version")==1,"video-free export remains version 1");
        JSONObject embedded=video("video-embedded",mid,tid,rid,"complete","embedded",true),failed=video("video-failed",mid,tid,rid,"interrupted","failed",false);
        store.batch(new JSONArray().put(put("videos",embedded)).put(put("videos",failed)).put(put("videos",video("video-other",mid,other,null,"recording","pending",false))).put(put("videos",video("video-cross","other-meeting",tid,null,"complete","silent",false))));
        Files.write(store.videoFile("video-embedded").toPath(),original);Files.write(store.videoFile("video-failed").toPath(),original);
        File exported=new File(out,"native-video-report.zip");try(OutputStream dest=new FileOutputStream(exported)){archive.exportTalk(tid,dest);}JSONObject value=manifest(exported);
        check(value.getInt("version")==2,"videos select version 2");check(value.getJSONArray("videos").length()==2,"only selected report videos");check(value.getJSONArray("talks").length()==1,"one report only");check(!value.toString().contains("video-other")&&!value.toString().contains("video-cross"),"cross report/meeting media excluded");
        try(ZipFile zip=new ZipFile(exported)){for(int i=0;i<2;i++)check(Arrays.equals(original,bytes(zip,value.getJSONArray("videos").getJSONObject(i).getString("file"))),"export MP4 bytes unchanged");String html=new String(bytes(zip,"index.html"),StandardCharsets.UTF_8);check(html.contains("<video controls")&&html.contains("保存视频"),"offline reader has video playback and download");check(!html.contains("<script>备注</script>"),"video text HTML escaped");check(new String(bytes(zip,"summary.md"),StandardCharsets.UTF_8).contains("视频："),"markdown links video");}
        JSONObject result;try(InputStream in=new FileInputStream(exported)){result=archive.importMeeting(in);}check(result.getInt("videoCount")==2,"native import video count");
        JSONArray videos=store.all("videos");for(int i=0;i<videos.length();i++){JSONObject v=videos.getJSONObject(i);if(!result.getString("meetingId").equals(v.optString("meetingId")))continue;check(!v.getString("id").equals("video-embedded")&&!v.getString("id").equals("video-failed"),"video IDs refreshed");check(!v.getString("recordingId").equals(rid),"video WAV ID refreshed");check(store.get("recordings",v.getString("recordingId")).getString("talkId").equals(v.getString("talkId")),"video WAV reference stays in report");check(Arrays.equals(original,Files.readAllBytes(store.videoFile(v.getString("id")).toPath())),"native roundtrip video exact");}
        JSONObject bad=NativeStore.copyObject(value).put("version",1);reject(()->MeetingArchive.validateManifest(bad),"v1 with video");
        JSONObject missing=NativeStore.copyObject(value);missing.remove("videos");reject(()->MeetingArchive.validateManifest(missing),"v2 without videos");
        for(String field:Arrays.asList("mime","recordingId","muxStatus","hasAudio","videoEndBootTimeNs")){JSONObject broken=NativeStore.copyObject(value);JSONObject v=broken.getJSONArray("videos").getJSONObject(0);if(field.equals("hasAudio"))v.put(field,false);else v.put(field,field.equals("mime")?"audio/mp4":field.equals("recordingId")?"unknown":field.equals("muxStatus")?"pending":"1");reject(()->MeetingArchive.validateManifest(broken),"invalid video "+field);}
        store.patch("videos","video-embedded",NativeStore.json("status","saving","muxStatus","pending"));ByteArrayOutputStream partial=new ByteArrayOutputStream();reject(()->archive.exportTalk(tid,partial),"active video export");check(partial.size()==0,"blocked video export writes no partial ZIP");
        store.patch("videos","video-embedded",NativeStore.json("status","complete","muxStatus","embedded"));
        Files.write(store.videoFile("video-embedded").toPath(),Arrays.copyOf(original,original.length-10));reject(()->archive.exportTalk(tid,new ByteArrayOutputStream()),"truncated MP4");Files.write(store.videoFile("video-embedded").toPath(),original);
        Files.delete(store.videoFile("video-embedded").toPath());reject(()->archive.exportTalk(tid,new ByteArrayOutputStream()),"missing MP4");Files.write(store.videoFile("video-embedded").toPath(),original);
        store.patch("videos","video-embedded",NativeStore.json("status","saving","muxStatus","pending"));File pending=new File(store.videoFile("video-embedded")+".pending");Files.write(pending.toPath(),new byte[]{1,2,3});
        java.lang.reflect.Field singleton=NativeStore.class.getDeclaredField("instance");singleton.setAccessible(true);singleton.set(null,null);NativeStore recovered=NativeStore.get(new Context(store.dataRoot().getParentFile()));
        check(recovered.get("videos","video-embedded").getString("status").equals("interrupted"),"process death marks video interrupted");check(recovered.get("videos","video-embedded").getString("muxStatus").equals("pending"),"recovery never fakes completed mux");check(Arrays.equals(original,Files.readAllBytes(recovered.videoFile("video-embedded").toPath()))&&pending.isFile(),"recovery keeps original and pending bytes");
        Files.write(new File(out,"video-archive-results.json").toPath(),NativeStore.json("result","passed","assertions",checks,"fixture",mp4.getAbsolutePath(),"nativeVideoArchive",exported.getAbsolutePath()).toString(2).getBytes(StandardCharsets.UTF_8));
        System.out.println("PASS "+checks+" video archive/storage assertions; "+exported);
    }
}
