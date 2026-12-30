package com.skyofyao.huiji;

import android.content.Context;
import org.json.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.*;
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;

/** Actual native store/export/import, including hostile v3 paths, cloud-state exclusion and byte preservation. */
public final class PostprocessArchiveTest {
    private static int checks;
    private static void check(boolean value,String message){checks++;if(!value)throw new AssertionError(message);}
    private static JSONObject op(String table,JSONObject value){return NativeStore.json("type","put","collection",table,"value",value);}
    private static byte[] read(InputStream in)throws IOException{try(InputStream input=in;ByteArrayOutputStream out=new ByteArrayOutputStream()){byte[]b=new byte[4096];int n;while((n=input.read(b))!=-1)out.write(b,0,n);return out.toByteArray();}}
    private static String digest(byte[] b)throws Exception{return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(b));}
    private static void u32(byte[] b,int p,long v){for(int i=0;i<4;i++)b[p+i]=(byte)(v>>>(8*i));}
    private static void u16(byte[] b,int p,int v){b[p]=(byte)v;b[p+1]=(byte)(v>>>8);}
    private static byte[] wav(int frames,int sample){byte[] b=new byte[44+frames*2];for(int i=0;i<frames;i++)u16(b,44+2*i,sample);System.arraycopy("RIFF".getBytes(StandardCharsets.US_ASCII),0,b,0,4);u32(b,4,b.length-8);System.arraycopy("WAVEfmt ".getBytes(StandardCharsets.US_ASCII),0,b,8,8);u32(b,16,16);u16(b,20,1);u16(b,22,1);u32(b,24,16000);u32(b,28,32000);u16(b,32,2);u16(b,34,16);System.arraycopy("data".getBytes(StandardCharsets.US_ASCII),0,b,36,4);u32(b,40,b.length-44);return b;}
    private static JSONObject manifest(File file)throws Exception{try(ZipFile z=new ZipFile(file)){return new JSONObject(new String(read(z.getInputStream(z.getEntry("manifest.json"))),StandardCharsets.UTF_8));}}
    private interface Action{void run()throws Exception;}
    private static void failure(Action action,String text)throws Exception{try{action.run();throw new AssertionError("accepted "+text);}catch(IOException e){check(e.getMessage().contains(text),"expected "+text+", got "+e.getMessage());}}
    private static File altered(File input,File target,JSONObject changed,String overridePath,byte[] override)throws Exception{
        try(ZipFile z=new ZipFile(input);ZipOutputStream out=new ZipOutputStream(new FileOutputStream(target),StandardCharsets.UTF_8)){
            Enumeration<? extends ZipEntry> entries=z.entries();while(entries.hasMoreElements()){ZipEntry source=entries.nextElement();byte[] bytes=source.getName().equals("manifest.json")?changed.toString(2).getBytes(StandardCharsets.UTF_8):source.getName().equals(overridePath)?override:read(z.getInputStream(source));ZipEntry e=new ZipEntry(source.getName());e.setMethod(ZipEntry.STORED);e.setSize(bytes.length);e.setCompressedSize(bytes.length);CRC32 crc=new CRC32();crc.update(bytes);e.setCrc(crc.getValue());e.setTime(315532800000L);out.putNextEntry(e);out.write(bytes);out.closeEntry();}
        }return target;
    }
    public static void main(String[] args)throws Exception{
        File out=new File(args[0]);out.mkdirs();NativeStore store=NativeStore.get(new Context(new File(out,"post-store-"+UUID.randomUUID())));MeetingArchive archive=new MeetingArchive(store);
        check(store.get("recordings",null)==null,"null optional lookup");check(store.all("transcripts").length()==0,"new transcript collection");
        if(args.length>1){verifyWeb(archive,store,new File(args[1]));System.out.println("PASS "+checks+" native web-return checks");return;}
        String at="2026-10-18T02:00:00Z",mid="post-meeting",tid="post-talk",rid="post-audio",sid="post-photo",other="other-talk";
        JSONObject meeting=NativeStore.json("id",mid,"title","后处理往返","date","2026-10-18","location","会场","createdAt",at,"updatedAt",at);
        JSONObject talk=NativeStore.json("id",tid,"meetingId",mid,"title","报告甲","speaker","讲者","tags","测试","notes","原笔记必须保留","createdAt",at);
        JSONObject recording=NativeStore.json("id",rid,"meetingId",mid,"talkId",tid,"name","原音频","mime","audio/wav","startedAt",at,"endedAt",at,"durationMs",2000,"status","complete","chunkCount",1,"sampleRate",16000,"channels",1,"bitsPerSample",16,"frames",32000);
        JSONObject enhancement=NativeStore.json("version",1,"method","local-conservative-v1","createdAt",at,"frames",32000,"durationMs",2000,"warning","仅轻度增强");recording.put("enhancement",enhancement);
        JSONObject crop=NativeStore.json("version",1,"points",new JSONArray(new double[]{0.1,0.1,0.9,0.2,0.8,0.9,0.2,0.8}),"baseRotation",90,"detected",true,"updatedAt",at);
        JSONObject photo=NativeStore.json("id",sid,"meetingId",mid,"talkId",tid,"createdAt",at,"capturedAt",at,"filename","PPT.png","mime","image/png","note","原备注","important",false,"question",false,"order",1,"rotation",180,"source","camera","recordingId",rid,"audioOffsetMs",500,"pptCrop",crop);
        JSONArray segments=new JSONArray().put(NativeStore.json("startMs",100,"endMs",900,"text","第一句 <模型> & 内容","speaker","1")).put(NativeStore.json("startMs",1000,"endMs",1900,"text","第二句\n换行","speaker","2"));
        JSONObject transcript=NativeStore.json("id","subtitle-a","meetingId",mid,"talkId",tid,"recordingId",rid,"provider","xfyun-file-llm","source","enhanced","status","complete","createdAt",at,"updatedAt",at,"segments",segments,"orderId","CLOUD_PRIVATE_ORDER","signatureRandom","PRIVATE_NONCE","queryCount",7,"apiSecret","PRIVATE_SECRET","error","PRIVATE_ERROR");
        JSONObject pending=NativeStore.copyObject(transcript).put("id","subtitle-pending").put("status","pending").put("orderId","PENDING_PRIVATE_ORDER");
        JSONObject otherTranscript=NativeStore.copyObject(transcript).put("id","subtitle-other").put("talkId",other).put("recordingId","other-audio").put("segments",new JSONArray().put(NativeStore.json("startMs",1,"endMs",10,"text","OTHER_REPORT_PRIVATE","speaker","")));
        store.batch(new JSONArray().put(op("meetings",meeting)).put(op("talks",talk)).put(op("talks",NativeStore.copyObject(talk).put("id",other))).put(op("recordings",recording)).put(op("slides",photo)).put(op("transcripts",transcript)).put(op("transcripts",pending)).put(op("transcripts",otherTranscript)));
        BufferedImage image=new BufferedImage(16,12,BufferedImage.TYPE_INT_RGB);image.setRGB(5,5,0xFFFFFF);ImageIO.write(image,"png",store.photoFile(sid));ImageIO.write(image,"jpg",store.processedPhotoFile(sid));
        byte[] original=wav(32000,120),enhanced=wav(32000,240);Files.write(store.audioFile(rid).toPath(),original);Files.write(store.enhancedAudioFile(rid).toPath(),enhanced);
        File file=new File(out,"native-postprocess.zip");try(OutputStream output=new FileOutputStream(file)){archive.exportTalk(tid,output);}JSONObject m=manifest(file);
        check(m.getInt("version")==3,"feature archive v3");check(m.getJSONArray("talks").length()==1,"one report");check(m.getJSONArray("transcripts").length()==1,"only completed selected report subtitles");String json=m.toString();
        for(String forbidden:Arrays.asList("CLOUD_PRIVATE_ORDER","PRIVATE_NONCE","PRIVATE_SECRET","PRIVATE_ERROR","PENDING_PRIVATE_ORDER","OTHER_REPORT_PRIVATE","orderId","queryCount","signatureRandom","apiSecret"))check(!json.contains(forbidden),"excludes "+forbidden);
        JSONObject exported=m.getJSONArray("transcripts").getJSONObject(0);check(exported.getString("source").equals("enhanced"),"subtitle audio source preserved");
        try(ZipFile zip=new ZipFile(file)){
            check(zip.size()==10,"manifest, reader, summary, original+derived image/audio and three subtitle files");
            for(String format:Arrays.asList("srt","vtt","txt"))check(new String(read(zip.getInputStream(zip.getEntry(exported.getJSONObject("files").getString(format)))),StandardCharsets.UTF_8).equals(MeetingArchive.subtitle(exported,format)),"canonical "+format);
            String html=new String(read(zip.getInputStream(zip.getEntry("index.html"))),StandardCharsets.UTF_8);check(html.contains("data-source")&&html.contains("增强试听")&&html.contains("data-time='0.1'")&&html.contains("transform:rotate(90deg)"),"reader has source switching, subtitle seek and crop rotation");check(html.contains("&lt;模型&gt; &amp; 内容")&&!html.contains("第一句 <模型>"),"reader escapes spoken markup");check(html.contains("待完成任务不随 ZIP 导出"),"reader describes pending exclusion");
        }
        JSONObject restored;try(InputStream input=new FileInputStream(file)){restored=archive.importMeeting(input);}String restoredMid=restored.getString("meetingId");JSONObject restoredSlide=null,restoredAudio=null,restoredSubtitle=null;
        for(int i=0;i<store.all("slides").length();i++){JSONObject v=store.all("slides").getJSONObject(i);if(restoredMid.equals(v.optString("meetingId")))restoredSlide=v;}
        for(int i=0;i<store.all("recordings").length();i++){JSONObject v=store.all("recordings").getJSONObject(i);if(restoredMid.equals(v.optString("meetingId")))restoredAudio=v;}
        for(int i=0;i<store.all("transcripts").length();i++){JSONObject v=store.all("transcripts").getJSONObject(i);if(restoredMid.equals(v.optString("meetingId")))restoredSubtitle=v;}
        check(restoredSlide!=null&&restoredAudio!=null&&restoredSubtitle!=null,"all v3 records imported");check(restoredSubtitle.getString("recordingId").equals(restoredAudio.getString("id")),"subtitle recording remapped");check(restoredSlide.getJSONObject("pptCrop").getInt("baseRotation")==90&&!restoredSlide.getJSONObject("pptCrop").has("file"),"local crop metadata excludes archive path");check(!restoredAudio.getJSONObject("enhancement").has("file")&&!restoredSubtitle.has("files"),"local derived paths use remapped IDs");
        check(digest(Files.readAllBytes(store.photoFile(sid).toPath())).equals(digest(Files.readAllBytes(store.photoFile(restoredSlide.getString("id")).toPath()))),"original image byte hash");check(digest(Files.readAllBytes(store.processedPhotoFile(sid).toPath())).equals(digest(Files.readAllBytes(store.processedPhotoFile(restoredSlide.getString("id")).toPath()))),"crop byte hash");check(digest(original).equals(digest(Files.readAllBytes(store.audioFile(restoredAudio.getString("id")).toPath()))),"original audio hash");check(digest(enhanced).equals(digest(Files.readAllBytes(store.enhancedAudioFile(restoredAudio.getString("id")).toPath()))),"enhanced audio hash");
        final JSONObject version=NativeStore.copyObject(m).put("version",2);failure(()->MeetingArchive.validateManifest(version),"旧版本");
        final JSONObject badPath=NativeStore.copyObject(m);badPath.getJSONArray("slides").getJSONObject(0).getJSONObject("pptCrop").put("file","../escape.jpg");failure(()->MeetingArchive.validateManifest(badPath),"路径");
        final JSONObject badLink=NativeStore.copyObject(m);badLink.getJSONArray("transcripts").getJSONObject(0).put("recordingId","other-audio");failure(()->MeetingArchive.validateManifest(badLink),"音频");
        final JSONObject badCorner=NativeStore.copyObject(m);badCorner.getJSONArray("slides").getJSONObject(0).getJSONObject("pptCrop").put("points",new JSONArray(new double[]{0,0,1,1,0,1,1,0}));failure(()->MeetingArchive.validateManifest(badCorner),"四角");
        int before=store.all("meetings").length();JSONObject wrongFrames=NativeStore.copyObject(m);wrongFrames.getJSONArray("recordings").getJSONObject(0).getJSONObject("enhancement").put("frames",1);File bad=altered(file,new File(out,"bad-frames.zip"),wrongFrames,null,null);failure(()->archive.importMeeting(new FileInputStream(bad)),"采样数");check(store.all("meetings").length()==before,"bad derived import leaves database unchanged");
        File wrongText=altered(file,new File(out,"bad-subtitle.zip"),m,exported.getJSONObject("files").getString("srt"),"forged text".getBytes(StandardCharsets.UTF_8));failure(()->archive.importMeeting(new FileInputStream(wrongText)),"字幕文件与清单");
        byte[] badWav=wav(31999,240);File wrongWav=altered(file,new File(out,"bad-wave.zip"),m,m.getJSONArray("recordings").getJSONObject(0).getJSONObject("enhancement").getString("file"),badWav);failure(()->archive.importMeeting(new FileInputStream(wrongWav)),"帧数");
        store.patch("slides",sid,NativeStore.json("pptCrop",null));store.patch("recordings",rid,NativeStore.json("enhancement",null));store.remove("transcripts","subtitle-a");
        File legacy=new File(out,"native-legacy-postprocess.zip");try(OutputStream output=new FileOutputStream(legacy)){archive.exportTalk(tid,output);}check(manifest(legacy).getInt("version")==1&&manifest(legacy).getJSONArray("transcripts").length()==0,"legacy without features remains v1 despite pending jobs");
        try(InputStream input=new FileInputStream(legacy)){check(archive.importMeeting(input).has("meetingId"),"legacy import works with transcripts collection");}
        verifyMigration(out,at);
        Files.write(new File(out,"postprocess-native-results.json").toPath(),NativeStore.json("result","passed","assertions",checks,"fixture",file.getAbsolutePath()).toString(2).getBytes(StandardCharsets.UTF_8));System.out.println("PASS "+checks+" native postprocess archive assertions; "+file);
    }
    private static void verifyMigration(File out,String at)throws Exception {
        File contextRoot=new File(out,"legacy-metadata-"+UUID.randomUUID()),data=new File(contextRoot,"meeting-data");data.mkdirs();
        JSONObject old=NativeStore.json("meetings",new JSONArray().put(NativeStore.json("id","legacy-note","title","原笔记","notes","MUST_KEEP_OLD_NOTES")),"talks",new JSONArray(),"slides",new JSONArray(),"recordings",new JSONArray(),"marks",new JSONArray());
        Files.write(new File(data,"metadata.json").toPath(),old.toString().getBytes(StandardCharsets.UTF_8));
        java.lang.reflect.Field singleton=NativeStore.class.getDeclaredField("instance");singleton.setAccessible(true);singleton.set(null,null);
        NativeStore migrated=NativeStore.get(new Context(contextRoot));check(migrated.all("transcripts").length()==0&&migrated.all("videos").length()==0,"old metadata initializes new collections");check(migrated.get("meetings","legacy-note").getString("notes").equals("MUST_KEEP_OLD_NOTES"),"migration protects old meeting notes");
        migrated.put("transcripts",NativeStore.json("id","unfinished-job","status","uploading","orderId","existing-order","signatureRandom","existing-nonce","updatedAt",at));
        singleton.set(null,null);NativeStore recovered=NativeStore.get(new Context(contextRoot));JSONObject job=recovered.get("transcripts","unfinished-job");
        check(job.getString("status").equals("interrupted"),"upload interruption marked for review");check(job.getString("orderId").equals("existing-order")&&job.getString("signatureRandom").equals("existing-nonce"),"recovery retains resumable order without resubmission");
    }
    private static void verifyWeb(MeetingArchive archive,NativeStore store,File file)throws Exception {
        JSONObject source=manifest(file);try(InputStream input=new FileInputStream(file)){
            String mid=archive.importMeeting(input).getString("meetingId");JSONObject transcript=null,recording=null,slide=null;
            for(int i=0;i<store.all("transcripts").length();i++){JSONObject v=store.all("transcripts").getJSONObject(i);if(mid.equals(v.getString("meetingId")))transcript=v;}
            for(int i=0;i<store.all("recordings").length();i++){JSONObject v=store.all("recordings").getJSONObject(i);if(mid.equals(v.getString("meetingId")))recording=v;}
            for(int i=0;i<store.all("slides").length();i++){JSONObject v=store.all("slides").getJSONObject(i);if(mid.equals(v.getString("meetingId")))slide=v;}
            check(source.getInt("version")==3&&transcript!=null&&recording!=null&&slide!=null,"web return v3 imports");check(transcript.getString("recordingId").equals(recording.getString("id")),"web return subtitle remapped");check(transcript.getJSONArray("segments").toString().equals(source.getJSONArray("transcripts").getJSONObject(0).getJSONArray("segments").toString()),"web return exact segments");
            try(ZipFile zip=new ZipFile(file)){check(digest(Files.readAllBytes(store.enhancedAudioFile(recording.getString("id")).toPath())).equals(digest(read(zip.getInputStream(zip.getEntry(source.getJSONArray("recordings").getJSONObject(0).getJSONObject("enhancement").getString("file")))))),"web return enhanced bytes");check(digest(Files.readAllBytes(store.processedPhotoFile(slide.getString("id")).toPath())).equals(digest(read(zip.getInputStream(zip.getEntry(source.getJSONArray("slides").getJSONObject(0).getJSONObject("pptCrop").getString("file")))))),"web return crop bytes");}
        }
    }
}
