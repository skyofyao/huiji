package com.skyofyao.huiji;

import android.content.Context;
import android.util.AtomicFile;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.file.Files;
import java.util.UUID;

/** Only synthetic, isolated host files; never opens an Android device or user archive. */
public final class MeetingDataCleanupTest {
    private static int checks;
    private static File output;
    interface Action { void run() throws Exception; }
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
    private static void rejects(Action action, String message) throws Exception {
        try { action.run(); throw new AssertionError("Expected rejection: " + message); }
        catch (IOException | IllegalStateException expected) { checks++; }
    }
    private static NativeStore fresh() throws Exception {
        Field singleton=NativeStore.class.getDeclaredField("instance");singleton.setAccessible(true);singleton.set(null,null);
        return NativeStore.get(new Context(new File(output,"cleanup-"+UUID.randomUUID())));
    }
    private static void write(File path, int size) throws Exception {
        path.getParentFile().mkdirs(); byte[] bytes=new byte[size];for(int i=0;i<size;i++)bytes[i]=(byte)i;Files.write(path.toPath(),bytes);
    }
    private static NativeStore populated() throws Exception {
        NativeStore store=fresh();
        store.put("meetings",NativeStore.json("id","meeting","title","合成会议"));
        for(String tid:new String[]{"a","b"}) {
            store.put("talks",NativeStore.json("id",tid,"meetingId","meeting","title","报告"+tid));
            store.put("slides",NativeStore.json("id","slide-"+tid,"talkId",tid,"meetingId","meeting","mime","image/jpeg"));
            store.put("recordings",NativeStore.json("id","rec-"+tid,"talkId",tid,"meetingId","meeting","mime","audio/wav","status","complete"));
            store.put("videos",NativeStore.json("id","vid-"+tid,"talkId",tid,"meetingId","meeting","status","complete"));
            store.put("marks",NativeStore.json("id","mark-"+tid,"talkId",tid,"text","合成备注"));
            store.put("transcripts",NativeStore.json("id","tr-"+tid,"talkId",tid,"recordingId","rec-"+tid,"status","pending","orderId","SYNTHETIC-ORDER","signatureRandom","SYNTHETIC-NONCE"));
            write(store.photoFile("slide-"+tid),11);write(store.processedPhotoFile("slide-"+tid),12);
            write(store.audioFile("rec-"+tid),13);write(store.enhancedAudioFile("rec-"+tid),14);write(store.videoFile("vid-"+tid),15);
        }
        return store;
    }
    private static void singleTalk() throws Exception {
        NativeStore s=populated();
        File external=new File(output,"external-"+UUID.randomUUID()+".zip");write(external,101);
        s.patch("slides","slide-a",NativeStore.json("file",external.getAbsolutePath(),"pptCrop",NativeStore.json("file",external.getAbsolutePath())));
        File pending=new File(s.videoFile("vid-a")+".audio-"+NativeStore.newId()+".pending");write(pending,16);
        File share=new File(s.cleanupFilesRoot(),"shared-exports/export.zip");write(share,100);
        MeetingDataCleanup.Plan plan=MeetingDataCleanup.planTalk(s,"a");
        check(plan.talkCount==1&&plan.mediaCount==3&&plan.fileCount==6,"talk preview counts originals, derivatives and video pending");
        check(plan.bytes==81,"preview exact file bytes");
        MeetingDataCleanup.Result result=MeetingDataCleanup.execute(plan);
        check(result.failures.isEmpty()&&result.releasedBytes==81&&result.deletedFiles==6,"talk unlink result");
        for(String collection:new String[]{"talks","slides","recordings","videos","marks","transcripts"}) check(s.all(collection).length()==1,"selected records only: "+collection);
        check(s.get("talks","b")!=null&&s.get("meetings","meeting")!=null,"other talk and shared meeting survive");
        check(s.photoFile("slide-b").isFile()&&s.audioFile("rec-b").isFile()&&s.enhancedAudioFile("rec-b").isFile(),"other media survive");
        check(share.isFile()&&external.isFile(),"single talk never deletes unrelated share or external paths from metadata");
        check(s.cleanupSnapshot().optJSONArray("_cleanupPending").length()==0,"successful cleanup queue drained");
        rejects(()->MeetingDataCleanup.execute(plan),"plan cannot execute twice");
        MeetingDataCleanup.execute(MeetingDataCleanup.planTalk(s,"b"));
        check(s.all("meetings").length()==0,"last talk also removes now-empty meeting metadata");
    }
    private static void allData() throws Exception {
        NativeStore s=populated();
        File orphan=new File(s.dataRoot(),"media/slides/orphan.pending");write(orphan,17);
        File staging=new File(s.dataRoot(),".import-"+NativeStore.newId()+"/part");write(staging,18);
        File share=new File(s.cleanupFilesRoot(),"shared-exports/shared.zip");write(share,19);
        File cache=new File(s.cleanupCacheRoot(),"nested/upload.tmp");write(cache,20);
        File settings=new File(s.cleanupFilesRoot(),"xfyun-config-sentinel");write(settings,21);
        File external=new File(output,"outside-"+UUID.randomUUID()+".zip");write(external,22);
        MeetingDataCleanup.Plan plan=MeetingDataCleanup.planAll(s);
        check(plan.talkCount==2&&plan.mediaCount==6&&plan.fileCount==14,"all preview includes orphan, staging, share, cache");
        MeetingDataCleanup.Result result=MeetingDataCleanup.execute(plan);
        check(result.releasedBytes==204&&result.failures.isEmpty(),"all bytes released from controlled files");
        for(String collection:new String[]{"meetings","talks","slides","recordings","videos","marks","transcripts"}) check(s.all(collection).length()==0,"all metadata clear: "+collection);
        check(!orphan.exists()&&!staging.exists()&&!share.exists()&&!cache.exists(),"owned caches removed");
        check(settings.isFile()&&external.isFile()&&new File(s.dataRoot(),"metadata.json").isFile(),"settings, external archive, metadata skeleton remain");
        rejects(()->MeetingDataCleanup.planAll(s,output,s.cleanupCacheRoot()),"arbitrary parent root rejected");
    }
    private static void racesAndBusy() throws Exception {
        NativeStore s=populated();MeetingDataCleanup.Plan plan=MeetingDataCleanup.planTalk(s,"a");
        s.patch("talks","a",NativeStore.json("notes","changed"));rejects(()->MeetingDataCleanup.execute(plan),"metadata changed after preview");
        MeetingDataCleanup.Plan other=MeetingDataCleanup.planTalk(s,"a");write(new File(s.dataRoot(),"media/slides/new-orphan.tmp"),5);
        rejects(()->MeetingDataCleanup.execute(other),"filesystem changed after preview");
        s.beginActivity("synthetic-query");rejects(()->MeetingDataCleanup.planAll(s),"query busy blocks planning");s.endActivity("synthetic-query");
        MeetingDataCleanup.Plan old=MeetingDataCleanup.planAll(s);s.beginActivity("synthetic-export");s.endActivity("synthetic-export");
        rejects(()->MeetingDataCleanup.execute(old),"activity cycle invalidates preview");
        s.patch("recordings","rec-b",NativeStore.json("status","paused"));rejects(()->MeetingDataCleanup.planTalk(s,"a"),"recording another talk blocks cleanup too");
        check(s.get("talks","a")!=null&&s.photoFile("slide-a").exists(),"rejections retain all user data");
    }
    private static void crossTalk() throws Exception {
        NativeStore s=populated();s.patch("slides","slide-b",NativeStore.json("recordingId","rec-a"));
        rejects(()->MeetingDataCleanup.planTalk(s,"a"),"cross-talk recording reference cannot be broken");
        check(s.audioFile("rec-a").exists(),"cross-talk referenced original survives");
    }
    private static void saveFailureAndRetry() throws Exception {
        NativeStore s=populated();MeetingDataCleanup.Plan plan=MeetingDataCleanup.planTalk(s,"a");
        AtomicFile.failNextStartWrite=true;rejects(()->MeetingDataCleanup.execute(plan),"atomic save failure");
        check(s.get("talks","a")!=null&&s.photoFile("slide-a").exists()&&s.audioFile("rec-a").exists(),"failed commit leaves all live metadata/media intact");
        MeetingDataCleanup.Result partial=MeetingDataCleanup.execute(plan,target->{if(target.equals(s.audioFile("rec-a")))throw new IOException("Synthetic unlink failure");Files.delete(target.toPath());});
        check(s.get("talks","a")==null&&s.get("talks","b")!=null,"committed deletion never damages other report");
        check(partial.failures.size()==1&&s.audioFile("rec-a").exists()&&s.cleanupSnapshot().optJSONArray("_cleanupPending").length()==1,"failed unlink remains durably queued");
        check(partial.releasedBytes==52&&partial.deletedFiles==4,"failed unlink bytes are excluded from released-space count");
        MeetingDataCleanup.Result otherTalk=MeetingDataCleanup.execute(MeetingDataCleanup.planTalk(s,"b"));
        check(otherTalk.releasedBytes==65&&s.audioFile("rec-a").exists()&&s.cleanupSnapshot().optJSONArray("_cleanupPending").length()==1,"single-talk confirmation never retries unrelated old pending files");
        MeetingDataCleanup.Result retried=MeetingDataCleanup.execute(MeetingDataCleanup.planAll(s));
        check(retried.failures.isEmpty()&&!s.audioFile("rec-a").exists(),"newly confirmed all cleanup safely retries orphan queue");
        NativeStore finalSave=populated();AtomicFile.successfulStartsBeforeFailure=1;
        MeetingDataCleanup.Result finalFailure=MeetingDataCleanup.execute(MeetingDataCleanup.planTalk(finalSave,"a"));
        check(finalFailure.failures.size()==1&&finalSave.get("talks","a")==null&&!finalSave.photoFile("slide-a").exists(),"final queue-save failure leaves removed records with durable idempotent queue");
        check(finalSave.cleanupSnapshot().optJSONArray("_cleanupPending").length()==5,"old durable queue retains already-unlinked paths on final save failure");
        check(MeetingDataCleanup.execute(MeetingDataCleanup.planAll(finalSave)).failures.isEmpty(),"missing queued paths are safe on retry");
        NativeStore crashed=populated();File directory=crashed.cleanupFilesRoot();
        try {
            MeetingDataCleanup.execute(MeetingDataCleanup.planTalk(crashed,"a"), target->{throw new AssertionError("Synthetic process exit before first unlink");});
            throw new AssertionError("Expected synthetic process exit");
        } catch(AssertionError expected) { check(expected.getMessage().contains("Synthetic process"),"crash occurs after atomic deletion intent"); }
        Field singleton=NativeStore.class.getDeclaredField("instance");singleton.setAccessible(true);singleton.set(null,null);
        NativeStore reopened=NativeStore.get(new Context(directory));
        check(reopened.get("talks","a")==null&&reopened.audioFile("rec-a").exists()&&reopened.cleanupSnapshot().optJSONArray("_cleanupPending").length()==5,"confirmed cleanup journal survives process restart");
        check(MeetingDataCleanup.execute(MeetingDataCleanup.planAll(reopened)).failures.isEmpty()&&!reopened.audioFile("rec-a").exists(),"restart orphan cleanup retries safely");
    }
    private static void links() throws Exception {
        NativeStore s=populated();File outside=new File(output,"link-target-"+UUID.randomUUID());outside.mkdirs();File sentinel=new File(outside,"sentinel");write(sentinel,77);
        File link=new File(s.dataRoot(),"media/slides/link");
        try { Files.createSymbolicLink(link.toPath(),outside.toPath()); }
        catch(IOException|UnsupportedOperationException|SecurityException unavailable) { System.out.println("Symlink creation unavailable on this host; ordinary path/TOCTOU tests still run.");return; }
        rejects(()->MeetingDataCleanup.planAll(s),"symlink escape rejected before any deletion");
        check(sentinel.exists()&&s.photoFile("slide-a").exists(),"link target and live media survive");
        Files.delete(link.toPath());
        MeetingDataCleanup.Plan plan=MeetingDataCleanup.planAll(s);Files.createSymbolicLink(link.toPath(),outside.toPath());
        rejects(()->MeetingDataCleanup.execute(plan),"late symlink fails revalidation");check(sentinel.exists(),"late link external target survives");
    }
    private static void junctions() throws Exception {
        if (!System.getProperty("os.name","").toLowerCase().contains("windows")) return;
        NativeStore s=populated();File outside=new File(output,"junction-target-"+UUID.randomUUID());outside.mkdirs();
        File sentinel=new File(outside,"sentinel");write(sentinel,88);File link=new File(s.dataRoot(),"media/slides/junction");
        String safeRoot=output.getCanonicalPath()+File.separator;
        check(link.getAbsolutePath().startsWith(safeRoot)&&outside.getAbsolutePath().startsWith(safeRoot),"synthetic junction paths constrained to test output");
        Process create=new ProcessBuilder("cmd.exe","/c","mklink","/J",link.getAbsolutePath(),outside.getAbsolutePath()).redirectErrorStream(true).start();
        try(java.io.InputStream input=create.getInputStream()){byte[] buffer=new byte[4096];while(input.read(buffer)!=-1){} }
        if(create.waitFor()!=0)throw new AssertionError("Unable to create synthetic host junction");
        rejects(()->MeetingDataCleanup.planAll(s),"junction escape rejected before deletion");
        check(sentinel.exists()&&s.photoFile("slide-a").exists(),"junction target and live media survive");
        check(link.delete(),"remove only the synthetic junction link");
        MeetingDataCleanup.Plan plan=MeetingDataCleanup.planAll(s);
        Process late=new ProcessBuilder("cmd.exe","/c","mklink","/J",link.getAbsolutePath(),outside.getAbsolutePath()).redirectErrorStream(true).start();
        try(java.io.InputStream input=late.getInputStream()){byte[] buffer=new byte[4096];while(input.read(buffer)!=-1){} }
        check(late.waitFor()==0,"create late synthetic junction");
        rejects(()->MeetingDataCleanup.execute(plan),"late junction rejected on execution");check(sentinel.exists(),"late junction target survives");
        check(link.delete(),"remove only late synthetic junction link");
    }
    public static void main(String[] args) throws Exception {
        output=new File(args[0]);output.mkdirs();singleTalk();allData();racesAndBusy();crossTalk();saveFailureAndRetry();links();junctions();
        System.out.println("MeetingDataCleanupTest: "+checks+" checks passed; synthetic host files only.");
    }
}
