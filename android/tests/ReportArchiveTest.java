package com.skyofyao.huiji;

import android.content.Context;
import org.json.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.*;
import java.util.zip.*;

/** Production local shapes: nullable links, legacy empty links, live other report and report isolation. */
public final class ReportArchiveTest {
    private static int checks;
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    private static JSONObject put(String collection, JSONObject value) { return NativeStore.json("type", "put", "collection", collection, "value", value); }
    private static JSONObject manifest(File zip) throws Exception {
        try (ZipFile archive = new ZipFile(zip); InputStream input = archive.getInputStream(archive.getEntry("manifest.json"))) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream(); byte[] b = new byte[4096]; int n;
            while ((n = input.read(b)) != -1) bytes.write(b, 0, n);
            return new JSONObject(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
        }
    }
    private static JSONObject slide(String id, String mid, String tid, String at, Object rid, Object offset) {
        return NativeStore.json("id",id,"meetingId",mid,"talkId",tid,"createdAt",at,"capturedAt",at,"filename",id+".png","mime","image/png","note","本报告PPT备注","important",true,"question",false,"order",1,"rotation",0,"source","camera","recordingId",rid,"audioOffsetMs",offset);
    }
    private static JSONObject recording(String id, String mid, String tid, String at, String status) {
        return NativeStore.json("id",id,"meetingId",mid,"talkId",tid,"name","报告录音","mime","audio/wav","startedAt",at,"endedAt","complete".equals(status)?at:null,"durationMs",0,"status",status,"state",status,"chunkCount",0);
    }
    private static void failure(Callable action, String text) throws Exception {
        try { action.run(); throw new AssertionError("Expected failure: "+text); }
        catch (IOException expected) { check(expected.getMessage().contains(text), "diagnostic: "+expected.getMessage()); }
    }
    private interface Callable { void run() throws Exception; }

    public static void main(String[] args) throws Exception {
        File output = new File(args[0]); output.mkdirs();
        Context context = new Context(new File(output,"report-store-"+UUID.randomUUID()));
        NativeStore store = NativeStore.get(context); MeetingArchive archive = new MeetingArchive(store);
        String mid="meeting-a", tid="report-a", other="report-b", at="2026-10-17T00:00:00Z";
        JSONObject meeting=NativeStore.json("id",mid,"title","会议背景","date","2026-10-17","location","上海","createdAt",at,"updatedAt",at,"notes","MEETING_PRIVATE_NOTE");
        JSONObject talk=NativeStore.json("id",tid,"meetingId",mid,"title","要导出的单场报告","speaker","讲者甲","tags","报告标签","notes","本报告总结","createdAt",at);
        JSONObject talkB=NativeStore.copyObject(talk).put("id",other).put("title","OTHER_REPORT_TITLE").put("notes","OTHER_REPORT_NOTE");
        JSONObject nullable=slide("slide-null",mid,tid,at,null,null);
        JSONObject legacy=slide("slide-empty",mid,tid,at,"",0);
        PhotoTimeReader.Result missingTime=PhotoTimeReader.parse("","","","",-1,false);
        RecordingTimeMatcher.Result failedMatch=RecordingTimeMatcher.match(missingTime,new JSONArray(),tid);
        JSONObject failureJson=failedMatch.toJson();
        check(!failedMatch.matched&&failureJson.isNull("recordingId")&&failureJson.isNull("audioOffsetMs"),"real failed system-photo match serializes absent reference as JSON null");
        // v0.2.0 Result.toJson wrote its internal empty recordingId sentinel verbatim.
        JSONObject persistedV020=NativeStore.copyObject(failureJson).put("recordingId","");
        legacy.put("source","gallery").put("captureTime",missingTime.toJson()).put("capturedAt",JSONObject.NULL)
                .put("timeMatch",persistedV020);
        nullable.put("source","gallery").put("captureTime",missingTime.toJson()).put("capturedAt",JSONObject.NULL)
                .put("timeMatch",failureJson);
        JSONObject otherSlide=slide("slide-other",mid,other,at,null,null).put("note","OTHER_PHOTO_NOTE");
        JSONObject crossMeeting=slide("slide-cross","meeting-b",tid,at,null,null).put("note","CROSS_MEETING_PHOTO");
        JSONObject note=NativeStore.json("id","mark-a","meetingId",mid,"talkId",tid,"type","note","text","本报告现场想法","createdAt",at,"recordingId",null,"audioOffsetMs",null);
        JSONObject noteB=NativeStore.copyObject(note).put("id","mark-b").put("talkId",other).put("text","OTHER_MARK_TEXT");
        JSONObject ended=recording("rec-a",mid,tid,at,"complete"), liveB=recording("rec-b",mid,other,at,"paused");
        store.batch(new JSONArray().put(put("meetings",meeting)).put(put("talks",talk)).put(put("talks",talkB)).put(put("slides",nullable)).put(put("slides",legacy)).put(put("slides",otherSlide)).put(put("slides",crossMeeting)).put(put("marks",note)).put(put("marks",noteB)).put(put("recordings",ended)).put(put("recordings",liveB)));
        byte[] png={(byte)137,80,78,71,13,10,26,10};
        for (String id:Arrays.asList("slide-null","slide-empty","slide-other","slide-cross")) Files.write(store.photoFile(id).toPath(),png);

        File single=new File(output,"native-single-report.zip");
        try (OutputStream out=new FileOutputStream(single)) { archive.exportTalk(tid,out); }
        JSONObject result=manifest(single);
        check(result.getJSONArray("talks").length()==1,"one report only");
        check(tid.equals(result.getJSONArray("talks").getJSONObject(0).getString("id")),"selected report");
        check(result.getJSONArray("slides").length()==2,"only selected report photos in selected meeting");
        check(result.getJSONArray("recordings").length()==1,"only selected report recording");
        check(result.getJSONArray("marks").length()==1,"only selected report notes");
        check("本报告总结".equals(result.getJSONArray("talks").getJSONObject(0).getString("notes")),"report summary retained");
        String raw=result.toString();
        for (String secret:Arrays.asList("MEETING_PRIVATE_NOTE","OTHER_REPORT_TITLE","OTHER_REPORT_NOTE","OTHER_PHOTO_NOTE","OTHER_MARK_TEXT","CROSS_MEETING_PHOTO","rec-b")) check(!raw.contains(secret),"scope excludes "+secret);
        check("会议背景".equals(result.getJSONObject("meeting").getString("title")),"meeting basics retained");
        check(result.getJSONArray("slides").getJSONObject(0).isNull("recordingId"),"native nullable recording reference exports");
        JSONObject repaired=result.getJSONArray("slides").getJSONObject(1);
        check(repaired.isNull("recordingId")&&repaired.isNull("audioOffsetMs"),"legacy empty optional link normalized only in export");
        check(repaired.getJSONObject("timeMatch").isNull("recordingId"),"unmatched empty evidence normalized");
        check("missing_capture_metadata".equals(repaired.getJSONObject("timeMatch").getString("reason")),"legacy failure provenance preserved");
        check(store.get("slides","slide-empty").getString("recordingId").isEmpty(),"export normalization does not rewrite source data");
        try (ZipFile zip=new ZipFile(single)) {
            check(zip.size()==6,"only manifest, reader, summary, two images and one zero-byte interruption");
            Enumeration<? extends ZipEntry> entries=zip.entries();
            while(entries.hasMoreElements()) { ZipEntry entry=entries.nextElement();check(!entry.getName().contains(NativeStore.hexId("slide-other")),"other report file not included"); }
        }
        try (InputStream in=new FileInputStream(single)) {
            JSONObject imported=archive.importMeeting(in); String fresh=imported.getString("meetingId");
            check(!fresh.equals(mid),"single report archive imports as a fresh meeting");
            int count=0; JSONArray all=store.all("talks"); for(int i=0;i<all.length();i++) if(fresh.equals(all.getJSONObject(i).getString("meetingId")))count++;
            check(count==1,"roundtrip remains one report");
        }
        JSONObject malformed=NativeStore.copyObject(result);
        malformed.getJSONArray("slides").getJSONObject(0).put("recordingId","");
        failure(()->MeetingArchive.validateManifest(malformed),"记录 ID 无效");
        JSONObject legacyNested=NativeStore.copyObject(result);
        legacyNested.getJSONArray("slides").getJSONObject(1).put("timeMatch",persistedV020);
        failure(()->MeetingArchive.validateManifest(legacyNested),"recordingId：记录 ID 无效");
        check(result.getJSONArray("recordings").getJSONObject(0).getString("status").equals("interrupted"),"empty stopped recording normalized");
        failure(()->archive.exportMeeting(mid,new ByteArrayOutputStream()),"先结束此报告的录音");
        failure(()->archive.exportTalk("missing",new ByteArrayOutputStream()),"找不到此报告");
        failure(()->archive.exportTalk(null,new ByteArrayOutputStream()),"先选择一场报告");
        store.patch("recordings","rec-a",NativeStore.json("status","recording","state","recording","endedAt",null));
        ByteArrayOutputStream blocked=new ByteArrayOutputStream();
        failure(()->archive.exportTalk(tid,blocked),"先结束此报告的录音");
        check(blocked.size()==0,"active recording failure writes no partial ZIP");
        store.patch("recordings","rec-a",NativeStore.json("status","complete","state","complete","endedAt",at));
        store.patch("slides","slide-empty",NativeStore.json("audioOffsetMs",250));
        failure(()->archive.exportTalk(tid,new ByteArrayOutputStream()),"缺少录音 ID");
        store.patch("slides","slide-empty",NativeStore.json("audioOffsetMs",0));
        store.patch("recordings","rec-b",NativeStore.json("status","complete","state","complete","endedAt",at));
        File full=new File(output,"native-full-two-reports.zip");try(OutputStream out=new FileOutputStream(full)){archive.exportMeeting(mid,out);}
        check(manifest(full).getJSONArray("talks").length()==2,"legacy full-meeting exporter remains compatible");
        File handoff=MeetingShare.prepareTalk(context,store,tid);
        check(handoff.isFile()&&handoff.getName().endsWith(".zip"),"report share creates completed ZIP");
        check(manifest(handoff).getJSONArray("talks").length()==1,"report share uses single report export");
        check(handoff.getParentFile().listFiles((dir,name)->name.endsWith(".pending")).length==0,"no pending share files remain");
        Files.write(new File(output,"report-archive-results.json").toPath(),NativeStore.json("result","passed","assertions",checks,"singleReport",single.getAbsolutePath()).toString(2).getBytes(StandardCharsets.UTF_8));
        System.out.println("PASS "+checks+" report archive assertions; "+single);
    }
}
