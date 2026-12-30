package com.skyofyao.huiji;

import android.content.Context;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.UUID;

/** Can run unchanged against v0.2.0 classes to reproduce the actual failed-photo export. */
public final class FailedPhotoExportReproTest {
    public static void main(String[] args) throws Exception {
        boolean old="--expect-v020-failure".equals(args[0]);
        Context context=new Context(new File(args[1],"repro-"+UUID.randomUUID()));
        NativeStore store=NativeStore.get(context);String at="2026-10-17T00:00:00Z";
        store.put("meetings",NativeStore.json("id","meeting","title","会议","date","2026-10-17","location","","createdAt",at,"updatedAt",at));
        store.put("talks",NativeStore.json("id","talk","meetingId","meeting","title","单场报告","speaker","","tags","","notes","","createdAt",at));
        PhotoTimeReader.Result photo=PhotoTimeReader.parse("","","","",-1,false);
        RecordingTimeMatcher.Result match=RecordingTimeMatcher.match(photo,new JSONArray(),"talk");
        // These are the exact metadata assignments in MainActivity.importPhoto.
        JSONObject metadata=NativeStore.json("id","photo","meetingId","meeting","talkId","talk","createdAt",at,"capturedAt",null,
                "filename","无EXIF的系统原图.png","mime","image/png","note","","important",false,"question",false,"order",1,"rotation",0,"source","gallery",
                "recordingId",match.matched?match.recordingId:null,"audioOffsetMs",match.matched?match.audioOffsetMs:null,
                "captureTime",photo.toJson(),"timeMatch",match.toJson());
        store.put("slides",metadata);Files.write(store.photoFile("photo").toPath(),new byte[]{(byte)137,80,78,71,13,10,26,10});
        ByteArrayOutputStream out=new ByteArrayOutputStream();
        try {
            new MeetingArchive(store).exportMeeting("meeting",out);
            if(old)throw new AssertionError("v0.2.0 did not reproduce");
            if(!metadata.getJSONObject("timeMatch").isNull("recordingId")||out.size()<22)throw new AssertionError("new failed-photo export invalid");
            System.out.println("PASS fixed real importPhoto -> failed match -> ZIP export ("+out.size()+" bytes)");
        }catch(IOException failure){
            if(!old||!failure.getMessage().contains("记录 ID 无效"))throw failure;
            if(!"".equals(metadata.getJSONObject("timeMatch").getString("recordingId")))throw new AssertionError("incorrect reproducer");
            System.out.println("PASS reproduced v0.2.0 real production failure: "+failure.getMessage());
        }
    }
}
