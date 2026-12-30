package com.skyofyao.huiji;

import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.util.*;

/** Offline protocol fixtures from the official v2 documentation; never calls a paid API. */
public final class XfyunClientTest {
    private static int checks;
    private static void check(boolean ok,String label){checks++;if(!ok)throw new AssertionError(label);}
    private static void rejects(Checked fn,String label)throws Exception{boolean fail=false;try{fn.run();}catch(IOException e){fail=true;}check(fail,label);}
    private interface Checked{void run()throws Exception;}
    private static JSONObject response(int status,int fail,Object result)throws Exception{
        return new JSONObject().put("code","000000").put("descInfo","success").put("content",new JSONObject()
                .put("orderInfo",new JSONObject().put("orderId","DKHJQ202003171520031715109E1FF5E50001D")
                        .put("status",status).put("failType",fail).put("originalDuration",14000))
                .put("orderResult",result).put("taskEstimateTime",25000));
    }
    private static JSONObject vad(String begin,String end,String role,String... words)throws Exception{
        JSONArray ws=new JSONArray();for(String word:words)ws.put(new JSONObject().put("cw",new JSONArray()
                .put(new JSONObject().put("w",word).put("wp",word.equals("｡")?"p":"n"))));
        JSONObject st=new JSONObject().put("bg",begin).put("ed",end).put("rl",role)
                .put("rt",new JSONArray().put(new JSONObject().put("ws",ws)));
        return new JSONObject().put("json_1best",new JSONObject().put("st",st).toString());
    }
    private static JSONArray segment(long start,long end,String text)throws Exception{return new JSONArray().put(new JSONObject()
            .put("startMs",start).put("endMs",end).put("text",text).put("speaker","1"));}
    public static void main(String[] args)throws Exception{
        XfyunClient.Credentials credentials=new XfyunClient.Credentials("app-example","key-example","secret-example");
        check(!credentials.toString().contains("secret-example"),"credentials string redacted");
        rejects(()->new XfyunClient.Credentials("app","bad\nkey","secret"),"credentials reject controls");
        Map<String,String> p=new HashMap<>();p.put("b","2");p.put("a","1");p.put("empty","");p.put("null",null);p.put("signature","ignored");
        check("a=1&b=2".equals(XfyunClient.canonical(p)),"sorted nonempty signature parameters");
        check("0Nrzo2wVaw8JsjmGesHcZl4eDk4=".equals(XfyunClient.signature("secret",p)),"known independent HMAC SHA1 vector");
        p.clear();p.put("dateTime","2025-09-08T22:58:29+0800");p.put("fileName","报告 1.wav");
        check("dateTime=2025-09-08T22%3A58%3A29%2B0800&fileName=%E6%8A%A5%E5%91%8A+1.wav".equals(XfyunClient.canonical(p)),"UTF8 URL encoding and timezone plus");
        Map<String,String> upload=XfyunClient.uploadParameters(credentials,"原录音.wav",32044,1000,"2025-09-08T22:58:29+0800","Abcdef1234567890");
        check("false".equals(upload.get("eng_smoothproc"))&&"false".equals(upload.get("eng_colloqproc")),"rewriting disabled");
        check("1".equals(upload.get("eng_vad_mdn"))&&"autodialect".equals(upload.get("language")),"meeting far field and Chinese English");
        check("0".equals(upload.get("roleType"))&&!upload.containsKey("hotWords"),"no unconfigured paid addon or invented hotword parameter");
        check(!upload.containsKey("apiSecret")&&!upload.containsValue("secret-example"),"secret never in URL parameters");
        String random="Abcdef1234567890";
        XfyunClient.Job job=XfyunClient.parseUpload(new JSONObject("{\"code\":\"000000\",\"descInfo\":\"success\",\"content\":{\"orderId\":\"DKHJQ2020042816200428163809B030D800083\",\"taskEstimateTime\":128000}}"),random);
        check(job.estimatedMs==128000&&job.signatureRandom.equals(random),"upload official result and original nonce");
        check(XfyunClient.Job.fromJson(new JSONObject(job.toJson().toString())).signatureRandom.equals(random),"query nonce survives process restart");
        rejects(()->XfyunClient.Job.fromJson(new JSONObject().put("orderId","DKHJQ")),"missing original nonce not guessed");
        check("pending".equals(XfyunClient.parseQuery(response(3,0,"")).status),"official pending status 3");
        check("pending".equals(XfyunClient.parseQuery(response(0,0,"")).status),"created status zero");
        check("pending".equals(XfyunClient.parseQuery(new JSONObject().put("code","100013")).status),"incomplete code remains queryable");
        check("failed".equals(XfyunClient.parseQuery(response(-1,6,"")).status),"silent file failure");
        rejects(()->XfyunClient.parseQuery(response(9,0,"")),"unknown status not success");
        // The documented result is JSON encoded twice: orderResult then each json_1best.
        JSONObject result=new JSONObject().put("lattice",new JSONArray()
                .put(vad("880","1680","1","为"))
                .put(vad("2390","3640","1","喂","你好","｡")));
        XfyunClient.QueryResult complete=XfyunClient.parseQuery(response(4,0,result.toString()));
        check("complete".equals(complete.status)&&complete.segments.length()==2,"official nested result parsed");
        JSONObject second=complete.segments.getJSONObject(1);
        check(second.getLong("startMs")==2390&&second.getLong("endMs")==3640,"st bg ed already milliseconds, not 10ms word frames");
        check("喂你好｡".equals(second.getString("text"))&&"1".equals(second.getString("speaker")),"exact words punctuation and role");
        result.put("lattice2",new JSONArray().put(vad("880","1680","1","原始说法")));
        check("原始说法".equals(XfyunClient.parseQuery(response(4,0,result.toString())).segments.getJSONObject(0).getString("text")),"original lattice2 preferred");
        rejects(()->XfyunClient.parseQuery(response(4,0,"{}")),"missing lattice not empty success");
        rejects(()->XfyunClient.parseQuery(response(4,0,new JSONObject().put("lattice",new JSONArray().put(vad("5","4","1","错"))).toString())),"negative duration rejected");
        rejects(()->XfyunClient.parseQuery(response(4,0,new JSONObject().put("lattice",new JSONArray().put(vad("13000","17000","1","错"))).toString())),"beyond duration rejected");
        try{XfyunClient.parseQuery(new JSONObject().put("code","100009").put("descInfo","secret-example"));throw new AssertionError();}
        catch(IOException e){check(!e.getMessage().contains("secret-example"),"remote error descriptions do not leak secrets");}
        JSONArray s=segment(880,1680,"为");
        check("1\n00:00:00,880 --> 00:00:01,680\n为\n\n".equals(SubtitleUtils.toSrt(s)),"SRT exact format and trailing blank line");
        check("WEBVTT\n\n1\n00:00:00.880 --> 00:00:01.680\n为\n\n".equals(SubtitleUtils.toVtt(s)),"VTT header and milliseconds");
        check("为\n".equals(SubtitleUtils.toTxt(s)),"TXT does not invent speaker text");
        check(SubtitleUtils.toVtt(segment(3600001,3601002,"<tag> & 5")).contains("01:00:00.001 --> 01:00:01.002\n&lt;tag&gt; &amp; 5"),"VTT escapes literal markup with hours");
        check(SubtitleUtils.toSrt(segment(0,100," a\r\n\r\nb ")).contains("\na\nb\n\n"),"blank lines cannot split a cue");
        rejects(()->SubtitleUtils.validate(segment(-1,100,"x")),"negative timestamp");
        rejects(()->SubtitleUtils.validate(segment(100,100,"x")),"zero cue duration");
        rejects(()->SubtitleUtils.validate(segment(0,100,"x\u0000")),"control characters");
        rejects(()->SubtitleUtils.validate(new JSONArray().put(new JSONObject().put("startMs",1.5).put("endMs",10).put("text","x"))),"fractional timestamps");
        rejects(()->SubtitleUtils.validate(new JSONArray().put(new JSONObject().put("startMs","1").put("endMs",10).put("text","x"))),"untyped timestamp strings");
        JSONArray reversed=segment(20,30,"one");reversed.put(segment(10,15,"two").get(0));
        rejects(()->SubtitleUtils.validate(reversed),"out of order cue rejected");
        check("WEBVTT\n\n".equals(SubtitleUtils.toVtt(new JSONArray())),"silence is representable empty subtitles");
        File wav=File.createTempFile("huiji-xfyun-fixture-",".wav");
        try{
            try(RandomAccessFile file=new RandomAccessFile(wav,"rw")){
                byte[] h=new byte[44];ascii(h,0,"RIFF");put32(h,4,32036);ascii(h,8,"WAVE");ascii(h,12,"fmt ");put32(h,16,16);
                h[20]=1;h[22]=1;put32(h,24,16000);put32(h,28,32000);h[32]=2;h[34]=16;ascii(h,36,"data");put32(h,40,32000);
                file.write(h);file.setLength(32044);
            }
            XfyunClient.validateWav(wav,1000);check(true,"canonical saved WAV accepted");
            rejects(()->XfyunClient.validateWav(wav,2000),"mismatched recording duration");
            rejects(()->XfyunClient.validateWav(wav,XfyunClient.MAX_DURATION_MS+1),"five hour limit before network");
            rejects(()->XfyunClient.submit(wav,1000,credentials,"热词"),"unsupported hotword is explicit and does not upload");
            XfyunClient.Cancellation cancelled=new XfyunClient.Cancellation();cancelled.cancel();
            rejects(()->XfyunClient.submit(wav,1000,credentials,"",cancelled),"cancel before upload makes no HTTP request");
        }finally{if(!wav.delete())wav.deleteOnExit();}
        System.out.println("XfyunClientTest passed: "+checks+" offline checks; no network recognition calls.");
    }
    private static void ascii(byte[] b,int at,String value){for(int i=0;i<value.length();i++)b[at+i]=(byte)value.charAt(i);}
    private static void put32(byte[] b,int at,long value){for(int i=0;i<4;i++)b[at+i]=(byte)(value>>(8*i));}
}
