package com.skyofyao.huiji;

import android.app.Activity;
import android.media.MediaPlayer;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.Handler;
import android.widget.SeekBar;
import org.json.*;
import java.io.*;
import java.lang.reflect.*;

/** Runs the actual production component against explicit fake Android events.
 * This tests callback/lifecycle logic, not Android decoding, widgets or gestures. */
public final class ReviewPlaybackPanelHostTest {
    private static int checks;
    private static void check(boolean value,String reason){checks++;if(!value)throw new AssertionError(reason);}
    private static Object field(Object object,String name)throws Exception{Field f=object.getClass().getDeclaredField(name);f.setAccessible(true);return f.get(object);}
    private static long number(Object object,String name)throws Exception{return ((Number)field(object,name)).longValue();}
    private static boolean flag(Object object,String name)throws Exception{return (Boolean)field(object,name);}
    private static MediaPlayer player(ReviewPlaybackPanel p)throws Exception{return (MediaPlayer)field(p,"player");}
    private static SeekBar bar(ReviewPlaybackPanel p)throws Exception{return (SeekBar)field(p,"seekBar");}
    private static MediaPlayer prepare(ReviewPlaybackPanel p)throws Exception{MediaPlayer mp=player(p);check(mp!=null,"player created");mp.prepared();check(mp.seeks==1,"prepare seeks before starting");check(mp.starts==0,"does not start before seek-complete");mp.seekDone();return mp;}
    private static JSONObject recording(String id,String talk)throws Exception{return new JSONObject().put("id",id).put("meetingId","m").put("talkId",talk).put("durationMs",60000).put("status","complete");}
    private static JSONObject slide(String id,String rec,long offset)throws Exception{return new JSONObject().put("id",id).put("meetingId","m").put("talkId","t").put("recordingId",rec).put("audioOffsetMs",offset).put("order",offset);}
    private static void write(File f)throws Exception{try(FileOutputStream out=new FileOutputStream(f)){out.write(new byte[]{1,2,3,4});}}
    public static void main(String[] arguments)throws Exception{
        File directory=new File(arguments[0]);directory.mkdirs();
        NativeStore store=new NativeStore(directory);store.recordings.put(recording("a","t")).put(recording("b","t")).put(recording("other","different"));
        for(String id:new String[]{"a","b","other"}){write(store.audioFile(id));write(store.enhancedAudioFile(id));}
        Activity activity=new Activity();ReviewPlaybackPanel panel=new ReviewPlaybackPanel(activity,store);
        try {
            panel.setContext("m","t");panel.onResume();
            panel.play("a",0,false);check(flag(panel,"preparing"),"preparing state");
            MediaPlayer first=prepare(panel);check(first.playing,"starts after initial seek");
            first.position=15000;Handler.runTurn();check(number(panel,"positionMs")==15000,"ticker reads current decoder position");check(bar(panel).getProgress()==2500,"position reflected in progress thumb");
            SeekBar seek=bar(panel);seek.userStart();seek.userChange(6000);int seeksBefore=first.seeks;Handler.runTurn();
            check(number(panel,"positionMs")==36000,"drag displays chosen position");check(seek.getProgress()==6000,"ticker does not pull dragging thumb backwards");check(first.seeks==seeksBefore,"touch drag defers decoder seek until released");
            seek.userStop();check(first.lastSeek==36000&&!first.playing,"seek pauses decoder until complete");first.seekDone();check(first.playing,"playing drag resumes after seek");

            int starts=first.starts;seeksBefore=first.seeks;
            seek.userChange(2000);seek.userChange(4000);seek.userChange(7000);
            check(first.seeks==seeksBefore+1,"only one outstanding seek");check(number(panel,"queuedSeekMs")==42000,"fast changes keep last queued target");
            first.seekDone();check(first.lastSeek==42000,"completion drains latest target");check(first.starts==starts,"does not restart at intermediate target");
            first.seekDone();check(number(panel,"positionMs")==42000&&first.playing,"latest target wins and resumes");
            seek.userChange(3000);panel.toggle();starts=first.starts;first.seekDone();check(!first.playing&&first.starts==starts,"pause while seeking prevents delayed restart");
            seek.userStart();seek.userChange(5000);seek.userStop();first.seekDone();check(!first.playing,"paused drag stays paused");
            panel.toggle();check(first.playing,"toggle resumes paused position");first.complete();check(!flag(panel,"playWhenReady"),"natural completion clears intent to play");check(number(panel,"positionMs")==60000,"natural completion keeps end position");
            panel.toggle();check(first.lastSeek==0,"replay after completion seeks start");first.seekDone();check(first.playing,"replay starts after seek complete");
            seek.userChange(4000);first.complete();check(flag(panel,"seeking"),"old completion ignored during pending seek");first.seekDone();
            MediaPlayer.OnCompletionListener lateComplete=first.completionListener;lateComplete.onCompletion(first);check(number(panel,"positionMs")==24000&&flag(panel,"playWhenReady"),"late completion cannot overwrite recent seek");

            first.position=23456;
            MediaPlayer.OnPreparedListener oldPrepared=first.preparedListener;MediaPlayer.OnSeekCompleteListener oldSeek=first.seekListener;
            MediaPlayer.OnErrorListener oldError=first.errorListener;MediaPlayer.OnCompletionListener oldCompletion=first.completionListener;
            panel.playPreservingPosition("a",true);MediaPlayer enhanced=player(panel);check(first.released&&first.releases==1,"source switch releases old decoder once");check(number(panel,"positionMs")==23456,"source switch preserves recording position");
            oldPrepared.onPrepared(first);oldSeek.onSeekComplete(first);oldError.onError(first,1,0);oldCompletion.onCompletion(first);
            check(player(panel)==enhanced&&!enhanced.released,"stale callbacks cannot release new source");
            prepare(panel);check(enhanced.lastSeek==23456,"enhanced source seeks shared position");
            enhanced.position=31000;panel.onPause();check(enhanced.released&&number(panel,"positionMs")==31000,"onPause saves position and releases decoder");
            check(player(panel)==null&&!flag(panel,"playWhenReady"),"onPause leaves no active playback");check(Handler.queue.isEmpty(),"onPause removes playback ticker");
            panel.onResume();check(player(panel)==null,"onResume does not make sound automatically");panel.toggle();MediaPlayer resumed=prepare(panel);check(resumed.lastSeek==31000&&resumed.playing,"manual resume opens saved position");

            Bundle saved=new Bundle();resumed.position=33000;panel.saveState(saved,"review");
            ReviewPlaybackPanel restored=new ReviewPlaybackPanel(new Activity(),store);
            try{restored.setContext("m","t");restored.restoreState(saved,"review");restored.onResume();check(player(restored)==null&&number(restored,"positionMs")==33000,"rotation restores paused position without decoder");restored.toggle();MediaPlayer rotation=prepare(restored);check(rotation.lastSeek==33000,"rotation manual play seeks saved position");}finally{restored.release();}

            RecordingService.value.active=true;int instances=MediaPlayer.instances.size();panel.play("b",0,false);check(MediaPlayer.instances.size()==instances,"recording denies new playback");
            Handler.runTurn();check(player(panel)==null&&resumed.released,"recording beginning during playback closes decoder");RecordingService.value.active=false;
            panel.play("a",0,false);MediaPlayer focus=player(panel);activity.audioManager.grant=AudioManager.AUDIOFOCUS_REQUEST_FAILED;prepare(panel);check(!focus.playing&&!flag(panel,"playWhenReady"),"audio focus denial leaves paused");
            activity.audioManager.grant=AudioManager.AUDIOFOCUS_REQUEST_GRANTED;panel.toggle();check(focus.playing,"manual retry requests audio focus");activity.audioManager.listener.onAudioFocusChange(AudioManager.AUDIOFOCUS_LOSS_TRANSIENT);check(!focus.playing&&!flag(panel,"playWhenReady"),"focus loss pauses without autoresume");
            panel.setContext("m","different");check(player(panel)==null&&field(panel,"recordingId")==null,"report switch releases and clears playback");
            panel.setContext("m","t");panel.play("other",0,false);check(player(panel)==null,"wrong report recording rejected");

            panel.play("b",4000,false);MediaPlayer preparing=player(panel);MediaPlayer.OnPreparedListener preparedAfterPause=preparing.preparedListener;
            panel.onPause();preparedAfterPause.onPrepared(preparing);check(player(panel)==null&&preparing.released,"late prepared after pause cannot restart released decoder");
            panel.onResume();panel.toggle();MediaPlayer afterPreparePause=prepare(panel);check(afterPreparePause.lastSeek==4000,"pause during preparation preserves requested position");
            afterPreparePause.position=5300;afterPreparePause.error();check(afterPreparePause.released&&player(panel)==null,"asynchronous decoder error releases active player");
            check(!flag(panel,"playWhenReady")&&number(panel,"positionMs")==5300,"decoder error leaves stopped intent and retains last readable position");
            panel.play("b",0,false);MediaPlayer zero=player(panel);zero.duration=0;zero.prepared();check(zero.released&&player(panel)==null,"zero duration fails without starting");
            panel.play("b",0,false);MediaPlayer metadata=player(panel);metadata.failDuration=true;metadata.prepared();check(metadata.released&&player(panel)==null,"native metadata error cannot escape prepared callback");
            panel.play("b",0,false);MediaPlayer completionError=prepare(panel);completionError.failPosition=true;completionError.complete();check(player(panel)==null&&completionError.released,"native position error cannot escape completion callback");

            store.slides.put(slide("p1","a",10000)).put(slide("p2","a",20000)).put(slide("wrongrec","b",0));
            panel.setContext("m","t");panel.play("a",15000,false);MediaPlayer slidesPlayer=prepare(panel);
            check("p1".equals(field(panel,"shownSlideId")),"matching first page after its saved offset");
            bar(panel).userChange(4000);check("p2".equals(field(panel,"shownSlideId")),"drag immediately previews target page");slidesPlayer.seekDone();
            bar(panel).userChange(1000);check(field(panel,"shownSlideId")==null,"before first page clears old image and does not show another recording");slidesPlayer.seekDone();
            ((java.util.concurrent.ExecutorService)field(panel,"images")).submit(()->{}).get();Handler.runTurn();check(field(panel,"shownBitmap")==null,"outdated page decoding cannot restore a cleared timeline image");
            panel.stop();check(slidesPlayer.released&&number(panel,"positionMs")==0,"stop releases and returns to beginning");
            panel.release();int finalInstances=MediaPlayer.instances.size();panel.toggle();panel.play("a",0,false);check(MediaPlayer.instances.size()==finalInstances,"disposed component cannot reopen audio");
            System.out.println("ReviewPlaybackPanel host: "+checks+" checks passed; fake Android events only, no real decoder/device/credentials/cloud.");
        } finally {RecordingService.value.active=false;panel.release();}
    }
}
