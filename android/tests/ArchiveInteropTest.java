package com.skyofyao.huiji;

import android.content.Context;
import org.json.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.zip.*;

/** Executes the production importer/exporter and store on the host with JSON/Android fixtures. */
public final class ArchiveInteropTest {
    private static int assertions;
    private static void check(boolean value,String message) { assertions++; if(!value) throw new AssertionError(message); }
    private static String digest(byte[] bytes) throws Exception { byte[] sum=MessageDigest.getInstance("SHA-256").digest(bytes); return Base64.getEncoder().encodeToString(sum); }
    private static byte[] read(InputStream in) throws IOException { try(InputStream stream=in;ByteArrayOutputStream out=new ByteArrayOutputStream()) { byte[] b=new byte[65536]; int n; while((n=stream.read(b))!=-1)out.write(b,0,n);return out.toByteArray(); } }
    private static JSONObject op(String collection,JSONObject value) { return NativeStore.json("type","put","collection",collection,"value",value); }
    private static void write32(byte[] a,int offset,long value) { for(int i=0;i<4;i++)a[offset+i]=(byte)(value>>>(8*i)); }
    private static void write16(byte[] a,int offset,int value) { a[offset]=(byte)value;a[offset+1]=(byte)(value>>>8); }
    private static byte[] wav(int frames,boolean stale) {
        byte[] bytes=new byte[44+frames*2];
        System.arraycopy("RIFF".getBytes(StandardCharsets.US_ASCII),0,bytes,0,4);write32(bytes,4,stale?36:bytes.length-8);
        System.arraycopy("WAVEfmt ".getBytes(StandardCharsets.US_ASCII),0,bytes,8,8);write32(bytes,16,16);write16(bytes,20,1);write16(bytes,22,1);write32(bytes,24,16000);write32(bytes,28,32000);write16(bytes,32,2);write16(bytes,34,16);System.arraycopy("data".getBytes(StandardCharsets.US_ASCII),0,bytes,36,4);write32(bytes,40,stale?0:frames*2);
        for(int i=44;i<bytes.length;i++)bytes[i]=(byte)(i*31);return bytes;
    }
    private static void reset() throws Exception { java.lang.reflect.Field field=NativeStore.class.getDeclaredField("instance");field.setAccessible(true);field.set(null,null); }
    public static void main(String[] args) throws Exception {
        if (args.length > 0 && "--verify-web-roundtrip".equals(args[0])) { verifyWebRoundtrip(new File(args[1]),new File(args[2])); return; }
        File fixture=new File(args[0]),outDir=new File(args[1]);outDir.mkdirs();
        File data=new File(outDir,"store-"+UUID.randomUUID());Context context=new Context(data);
        NativeStore store=NativeStore.get(context);MeetingArchive archive=new MeetingArchive(store);
        JSONObject result;try(InputStream in=new FileInputStream(fixture)){result=archive.importMeeting(in);}
        check(result.getInt("slideCount")==5,"web slide count");check(store.all("talks").length()==2,"web report count");check(store.all("recordings").length()==1,"web audio count");
        try(ZipFile web=new ZipFile(fixture)) {
            JSONObject original=new JSONObject(new String(read(web.getInputStream(web.getEntry("manifest.json"))),StandardCharsets.UTF_8));
            check(!result.getString("meetingId").equals(original.getJSONObject("meeting").getString("id")),"meeting IDs remapped");
            for(String kind:Arrays.asList("slides","recordings")) {
                JSONArray old=original.getJSONArray(kind),values=store.all(kind);
                for(int i=0;i<old.length();i++) {
                    JSONObject source=old.getJSONObject(i),current=values.getJSONObject(i);
                    byte[] expected=read(web.getInputStream(web.getEntry(source.getString("file"))));
                    check(digest(expected).equals(digest(Files.readAllBytes(store.mediaFile(kind,current.getString("id"),current.getString("mime")).toPath()))),"web media hash "+i);
                    check(!source.getString("id").equals(current.getString("id")),"media IDs remapped");
                }
            }
        }
        JSONObject linked=null;JSONArray imported=store.all("slides");
        for(int i=0;i<imported.length();i++)if(!imported.getJSONObject(i).isNull("recordingId"))linked=imported.getJSONObject(i);
        check(linked!=null && linked.getLong("audioOffsetMs")==6400,"web audio offset preserved");
        check(store.get("recordings",linked.getString("recordingId")).getString("talkId").equals(linked.getString("talkId")),"web association remapped");
        File webRoundtrip=new File(outDir,"web-roundtrip.zip");try(OutputStream out=new FileOutputStream(webRoundtrip)){archive.exportMeeting(result.getString("meetingId"),out);}
        try(InputStream in=new FileInputStream(webRoundtrip)){JSONObject second=archive.importMeeting(in);check(!second.getString("meetingId").equals(result.getString("meetingId")),"repeated imports create new meetings");}
        check(store.all("meetings").length()==2,"no overwrite during repeated import");

        String mid=NativeStore.newId(),tid=NativeStore.newId(),rid=NativeStore.newId(),sid=NativeStore.newId(),mark=NativeStore.newId();String now="2026-10-17T02:55:15.123456789Z";
        JSONObject meeting=NativeStore.json("id",mid,"title","安卓持续录音测试","date","2026-10-17","location","上海","createdAt",now,"updatedAt",now);
        JSONObject talk=NativeStore.json("id",tid,"meetingId",mid,"title","锁屏与相机","speaker","测试讲者","tags","音频","notes","<script>内容不能执行</script>","createdAt",now);
        JSONObject recording=NativeStore.json("id",rid,"meetingId",mid,"talkId",tid,"name","原生WAV","mime","audio/wav","startedAt",now,"endedAt",now,"durationMs",1000,"status","complete","state","completed","chunkCount",1,"sampleRate",16000,"channels",1,"bitsPerSample",16);
        long boot=9876543210123456L,epoch=java.time.Instant.parse(now).toEpochMilli();
        recording.put("timingVersion",2).put("timingClock","utc_boottime_frames").put("frames",16000).put("persistedMs",1000).put("elapsedMs",1000)
                .put("segments",new JSONArray().put(NativeStore.json("baseFrame",0,"startBootTimeNs",boot,"endBootTimeNs",boot+1000000000L,"frames",16000,"anchorFrame",0,"anchorBootTimeNs",boot,"timestampSource","audio_hardware_boottime","clockDiscontinuity",false,"wallClockAnchors",new JSONArray().put(NativeStore.json("bootTimeNs",boot,"epochMs",epoch,"frame",0)).put(NativeStore.json("bootTimeNs",boot+1000000000L,"epochMs",epoch+1000,"frame",16000)))))
                .put("events",new JSONArray().put(NativeStore.json("type","stop","reason","用户结束","at",now,"bootTimeNs",boot+1000000000L,"offsetMs",1000)));
        JSONObject slide=NativeStore.json("id",sid,"meetingId",mid,"talkId",tid,"createdAt",now,"capturedAt",now,"filename","投影片.png","mime","image/png","note","每页回听","important",true,"question",false,"order",1,"rotation",0,"source","camera","recordingId",rid,"audioOffsetMs",625,"alignmentSource","sensor_timestamp","captureBootTimeNs","987654321000","audioTimestampSource","audio_record_timestamp");
        JSONObject gallery=NativeStore.copyObject(slide);String galleryId=NativeStore.newId();gallery.put("id",galleryId).put("filename","系统相机.png").put("source","gallery").put("order",2).put("alignmentSource","system_photo_time");gallery.remove("captureBootTimeNs");
        gallery.put("captureTime",NativeStore.json("captureEpochMs",epoch+625,"precisionMs",1,"source","exif_original_with_offset","confidence","high","warning","","reason","ok","dateTimeOriginal","2026:10:17 10:55:15","subSecTimeOriginal","748","offsetTimeOriginal","+08:00","mediaStoreDateTakenMs",epoch+625,"container","png_exif"));
        gallery.put("timeMatch",NativeStore.json("matched",true,"recordingId",rid,"audioOffsetMs",625,"precisionMs",1,"reason","matched","warning",""));
        JSONObject unmatched=NativeStore.copyObject(gallery);String unmatchedId=NativeStore.newId();unmatched.put("id",unmatchedId).put("filename","暂停期间.png").put("order",3).put("recordingId",JSONObject.NULL).put("audioOffsetMs",JSONObject.NULL);
        unmatched.put("timeMatch",NativeStore.json("matched",false,"recordingId",null,"audioOffsetMs",null,"precisionMs",0,"reason","paused_or_interrupted","warning","拍摄时录音已暂停"));
        JSONObject missing=NativeStore.copyObject(unmatched);String missingId=NativeStore.newId();missing.put("id",missingId).put("filename","缺少时间.png").put("order",4).put("captureTime",NativeStore.json("captureEpochMs",null,"precisionMs",0,"source","none","confidence","missing","warning","","reason","missing_capture_metadata","dateTimeOriginal","","subSecTimeOriginal","","offsetTimeOriginal","","mediaStoreDateTakenMs",null,"container",""));
        missing.put("capturedAt",JSONObject.NULL);
        missing.put("timeMatch",NativeStore.json("matched",false,"recordingId",null,"audioOffsetMs",null,"precisionMs",0,"reason","missing_capture_metadata","warning","原图无时间"));
        store.batch(new JSONArray().put(op("meetings",meeting)).put(op("talks",talk)).put(op("recordings",recording)).put(op("slides",slide)).put(op("marks",NativeStore.json("id",mark,"meetingId",mid,"talkId",tid,"type","question","text","讨论","createdAt",now,"recordingId",rid,"audioOffsetMs",700))));
        store.batch(new JSONArray().put(op("slides",gallery)).put(op("slides",unmatched)).put(op("slides",missing)));
        Files.write(store.audioFile(rid).toPath(),wav(16000,false));
        JSONObject existing=store.all("slides").getJSONObject(0);Files.copy(store.photoFile(existing.getString("id")).toPath(),store.photoFile(sid).toPath());
        for(String photoId:Arrays.asList(galleryId,unmatchedId,missingId))Files.copy(store.photoFile(sid).toPath(),store.photoFile(photoId).toPath());
        File nativeZip=new File(outDir,"native-export.zip");try(OutputStream out=new FileOutputStream(nativeZip)){archive.exportMeeting(mid,out);}
        File nativeReport=new File(outDir,"native-report-with-audio.zip");try(OutputStream out=new FileOutputStream(nativeReport)){archive.exportTalk(tid,out);}
        try(ZipFile zip=new ZipFile(nativeReport)){JSONObject manifest=new JSONObject(new String(read(zip.getInputStream(zip.getEntry("manifest.json"))),StandardCharsets.UTF_8));check(manifest.getJSONArray("talks").length()==1&&manifest.getJSONArray("slides").length()==4,"native single report retains its four pages");JSONObject audio=manifest.getJSONArray("recordings").getJSONObject(0);check(digest(read(zip.getInputStream(zip.getEntry(audio.getString("file"))))).equals(digest(wav(16000,false))),"native single report preserves actual PCM bytes");}
        check(nativeZip.length()>32000,"native WAV exported");
        JSONObject nativeImported;try(InputStream in=new FileInputStream(nativeZip)){nativeImported=archive.importMeeting(in);}
        JSONObject restored=null,restoredGallery=null;JSONArray all=store.all("slides");for(int i=0;i<all.length();i++)if(nativeImported.getString("meetingId").equals(all.getJSONObject(i).getString("meetingId"))){if("camera".equals(all.getJSONObject(i).optString("source")))restored=all.getJSONObject(i);if("系统相机.png".equals(all.getJSONObject(i).optString("filename")))restoredGallery=all.getJSONObject(i);}
        check(restored!=null&&restored.getString("alignmentSource").equals("sensor_timestamp"),"alignment provenance roundtrip");
        check(restored.getString("captureBootTimeNs").equals("987654321000"),"nanosecond clock preserved");
        check(restored.getLong("audioOffsetMs")==625,"native offset preserved");
        check(restoredGallery!=null&&restoredGallery.getJSONObject("captureTime").getLong("captureEpochMs")==epoch+625,"photo capture evidence preserved");
        check(restoredGallery.getJSONObject("timeMatch").getString("recordingId").equals(restoredGallery.getString("recordingId")),"nested photo match recording remapped");
        JSONObject restoredMissing=null;for(int i=0;i<all.length();i++)if(nativeImported.getString("meetingId").equals(all.getJSONObject(i).optString("meetingId"))&&"缺少时间.png".equals(all.getJSONObject(i).optString("filename")))restoredMissing=all.getJSONObject(i);
        check(restoredMissing!=null&&restoredMissing.isNull("capturedAt")&&now.equals(restoredMissing.getString("createdAt")),"unknown capture time preserved independently of import time");
        JSONObject restoredRecording=store.get("recordings",restored.getString("recordingId"));
        check(restoredRecording.getInt("timingVersion")==2&&restoredRecording.getInt("sampleRate")==16000,"recording timing parameters preserved");
        check(restoredRecording.getJSONArray("segments").getJSONObject(0).getJSONArray("wallClockAnchors").getJSONObject(0).getString("bootTimeNs").equals(Long.toString(boot)),"large nanosecond clocks preserved as decimal strings");
        check(restoredRecording.getJSONArray("events").getJSONObject(0).getString("bootTimeNs").equals(Long.toString(boot+1000000000L)),"interruption event timing preserved");
        check(digest(Files.readAllBytes(store.audioFile(restored.getString("recordingId")).toPath())).equals(digest(wav(16000,false))),"native PCM hash");
        try(ZipFile zip=new ZipFile(nativeZip)){String html=new String(read(zip.getInputStream(zip.getEntry("index.html"))),StandardCharsets.UTF_8);check(!html.contains("<script>内容不能执行</script>"),"untrusted notes HTML escaped");check(html.contains("拍摄时间未知 · 导入时间 "+now)&&!html.contains("1970-01-01"),"native reader distinguishes unknown capture time from import time");}

        store.updateRecording(rid,NativeStore.json("chunkCount",0,"status","complete","durationMs",0));
        Files.write(store.audioFile(rid).toPath(),wav(0,false));
        File emptyZip=new File(outDir,"native-empty-export.zip");try(OutputStream out=new FileOutputStream(emptyZip)){archive.exportMeeting(mid,out);}
        try(ZipFile zip=new ZipFile(emptyZip)){JSONObject manifest=new JSONObject(new String(read(zip.getInputStream(zip.getEntry("manifest.json"))),StandardCharsets.UTF_8));JSONObject empty=manifest.getJSONArray("recordings").getJSONObject(0);check(empty.getString("status").equals("interrupted")&&empty.getInt("chunkCount")==0,"empty native recording normalized");check(zip.getEntry(empty.getString("file")).getSize()==0,"header-only WAV exported as empty interruption");}
        store.updateRecording(rid,NativeStore.json("chunkCount",1,"status","complete"));

        int before=store.all("meetings").length();byte[] damaged=Files.readAllBytes(nativeZip.toPath());damaged[100]^=1;
        try{archive.importMeeting(new ByteArrayInputStream(damaged));throw new AssertionError("corrupt CRC accepted");}catch(IOException expected){check(expected.getMessage().contains("校验"),"CRC corruption rejected");}
        check(store.all("meetings").length()==before,"invalid import leaves database untouched");
        ByteArrayOutputStream traversalBytes=new ByteArrayOutputStream();
        try(ZipOutputStream badZip=new ZipOutputStream(traversalBytes,StandardCharsets.UTF_8)){ZipEntry entry=new ZipEntry("../escape");entry.setMethod(ZipEntry.STORED);entry.setSize(0);entry.setCompressedSize(0);entry.setCrc(0);entry.setTime(315532800000L);badZip.putNextEntry(entry);badZip.closeEntry();}
        try{archive.importMeeting(new ByteArrayInputStream(traversalBytes.toByteArray()));throw new AssertionError("path traversal accepted");}catch(IOException expected){check(expected.getMessage().contains("路径"),"path traversal rejected");}
        try(ZipFile zip=new ZipFile(nativeZip)){
            JSONObject manifest=new JSONObject(new String(read(zip.getInputStream(zip.getEntry("manifest.json"))),StandardCharsets.UTF_8));
            JSONObject bad=NativeStore.copyObject(manifest);bad.getJSONArray("slides").getJSONObject(1).getJSONObject("timeMatch").put("recordingId","stale-recording-id");try{MeetingArchive.validateManifest(bad);throw new AssertionError("stale nested recording accepted");}catch(IOException expected){check(true,"stale nested recording reference rejected");}
            bad=NativeStore.copyObject(manifest);bad.getJSONArray("recordings").getJSONObject(0).getJSONArray("segments").getJSONObject(0).getJSONArray("wallClockAnchors").getJSONObject(0).put("bootTimeNs","9223372036854775808");try{MeetingArchive.validateManifest(bad);throw new AssertionError("overflow clock accepted");}catch(IOException expected){check(true,"overflow clock rejected");}
            manifest.put("version","1");try{MeetingArchive.validateManifest(manifest);throw new AssertionError("string version accepted");}catch(IOException expected){check(true,"non-numeric version rejected");}
            manifest.put("version",1);manifest.getJSONArray("recordings").getJSONObject(0).put("mime","audio/wav;\nfoo\nbar");try{MeetingArchive.validateManifest(manifest);throw new AssertionError("multiline MIME accepted");}catch(IOException expected){check(true,"multiline MIME rejected");}
        }
        String uncommitted=NativeStore.newId();
        try{store.batch(new JSONArray().put(op("meetings",NativeStore.json("id",uncommitted))).put(op("invalid",NativeStore.json("id",NativeStore.newId()))));throw new AssertionError("bad batch accepted");}catch(IllegalArgumentException expected){check(store.get("meetings",uncommitted)==null,"bad batch is atomic");}
        try{store.put("meetings",NativeStore.json("id","bad\nid\nvalue"));throw new AssertionError("control ID accepted");}catch(IllegalArgumentException expected){check(true,"multiline IDs rejected");}
        JSONObject detached=store.get("meetings",mid);detached.put("title","bad");check(!store.get("meetings",mid).getString("title").equals("bad"),"store detached copies");
        final NativeStore concurrentStore=store;
        Thread a=new Thread(()->{for(int i=0;i<30;i++)concurrentStore.patch("recordings",rid,NativeStore.json("durationMs",i));});
        Thread b=new Thread(()->{for(int i=0;i<30;i++)concurrentStore.patch("recordings",rid,NativeStore.json("name","name"+i));});a.start();b.start();a.join();b.join();check(store.get("recordings",rid).getLong("durationMs")==29&&store.get("recordings",rid).getString("name").equals("name29"),"concurrent patch fields preserved");

        store.updateRecording(rid,NativeStore.json("status","paused","state","paused","durationMs",999999));
        byte[] torn=wav(160,true);torn=Arrays.copyOf(torn,torn.length+1);Files.write(store.audioFile(rid).toPath(),torn);reset();store=NativeStore.get(context);
        JSONObject recovered=store.get("recordings",rid);check(recovered.getString("status").equals("interrupted")&&recovered.getString("state").equals("interrupted"),"process death marks interruption");
        check(recovered.getLong("durationMs")==10,"recovery derives duration from PCM frames");check(store.audioFile(rid).length()==364,"recovery trims partial frames");
        byte[] repaired=Files.readAllBytes(store.audioFile(rid).toPath());check((repaired[40]&255)==64&&(repaired[41]&255)==1,"recovery repairs WAV length");
        Files.write(new File(outDir,"archive-test-results.json").toPath(),NativeStore.json("assertions",assertions,"result","passed","webFixture",fixture.getAbsolutePath(),"nativeExport",nativeZip.getAbsolutePath(),"webRoundtrip",webRoundtrip.getAbsolutePath()).toString(2).getBytes(StandardCharsets.UTF_8));
        System.out.println("PASS "+assertions+" archive/storage assertions; "+nativeZip);
    }

    private static void verifyWebRoundtrip(File fixture,File outDir)throws Exception {
        outDir.mkdirs();reset();NativeStore store=NativeStore.get(new Context(new File(outDir,"store-web-return-"+UUID.randomUUID())));
        JSONObject result;try(InputStream in=new FileInputStream(fixture)){result=new MeetingArchive(store).importMeeting(in);}
        check(result.getInt("slideCount")==4,"actual web re-export imports all native pages");
        JSONObject gallery=null;JSONArray slides=store.all("slides");for(int i=0;i<slides.length();i++)if("系统相机.png".equals(slides.getJSONObject(i).optString("filename")))gallery=slides.getJSONObject(i);
        check(gallery!=null&&"system_photo_time".equals(gallery.getString("alignmentSource")),"web re-export preserves alignment source");
        check("+08:00".equals(gallery.getJSONObject("captureTime").getString("offsetTimeOriginal")),"web re-export preserves original timezone");
        check(gallery.getJSONObject("timeMatch").getString("recordingId").equals(gallery.getString("recordingId")),"web-return nested recording remapped");
        JSONObject missing=null;for(int i=0;i<slides.length();i++)if("缺少时间.png".equals(slides.getJSONObject(i).optString("filename")))missing=slides.getJSONObject(i);
        check(missing!=null&&missing.isNull("capturedAt")&&!missing.isNull("createdAt"),"native-web-native preserves null capture time and known import time");
        JSONObject recording=store.get("recordings",gallery.getString("recordingId"));
        check("9876543210123456".equals(recording.getJSONArray("segments").getJSONObject(0).getJSONArray("wallClockAnchors").getJSONObject(0).getString("bootTimeNs")),"web return retains >53-bit timing evidence");
        check(digest(Files.readAllBytes(store.audioFile(recording.getString("id")).toPath())).equals(digest(wav(16000,false))),"native-web-native PCM unchanged");
        Files.write(new File(outDir,"native-web-native-results.json").toPath(),NativeStore.json("assertions",assertions,"result","passed","fixture",fixture.getAbsolutePath()).toString(2).getBytes(StandardCharsets.UTF_8));
        System.out.println("PASS "+assertions+" actual native-web-native assertions");
    }
}
