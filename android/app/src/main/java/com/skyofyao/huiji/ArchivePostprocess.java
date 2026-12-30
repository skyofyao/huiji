package com.skyofyao.huiji;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/** The portable version-3 whitelist. Account secrets and cloud-job state have no archive representation. */
final class ArchivePostprocess {
    private ArchivePostprocess() {}
    static String cropPath(String id) { return "media/slides/" + NativeStore.hexId(id) + ".ppt.jpg"; }
    static String enhancedPath(String id) { return "media/recordings/" + NativeStore.hexId(id) + ".enhanced.wav"; }
    static String subtitlePath(String id, String format) { return "transcripts/" + NativeStore.hexId(id) + "." + format; }
    static JSONObject crop(JSONObject raw, String id, Set<String> paths) throws IOException, JSONException {
        JSONObject out = new JSONObject(); integer(raw, out, "version", 1, 1);
        JSONArray points = raw.getJSONArray("points"); ok(points.length() == 8, "PPT 裁剪必须包含四个角点");
        JSONArray copied = new JSONArray(); double[] p = new double[8];
        for (int i = 0; i < 8; i++) {
            Object item = points.get(i); ok(item instanceof Number, "PPT 裁剪坐标无效");
            p[i] = ((Number)item).doubleValue(); ok(Double.isFinite(p[i]) && p[i] >= 0 && p[i] <= 1, "PPT 裁剪坐标越界"); copied.put(p[i]);
        }
        double area = 0, sign = 0;
        for (int i = 0; i < 4; i++) {
            int a=i*2, b=(i+1)%4*2, c=(i+2)%4*2;
            double cross=(p[b]-p[a])*(p[c+1]-p[b+1])-(p[b+1]-p[a+1])*(p[c]-p[b]);
            ok(Math.abs(cross) > 0.000001 && (sign == 0 || Math.signum(cross) == sign), "PPT 裁剪四角顺序无效");
            sign=Math.signum(cross); area += p[a]*p[b+1]-p[b]*p[a+1];
        }
        ok(Math.abs(area)/2 > 0.0001, "PPT 裁剪区域太小"); out.put("points", copied);
        integer(raw, out, "baseRotation", 0, 270); ok(out.getInt("baseRotation") % 90 == 0, "PPT 裁剪方向无效");
        ok(raw.get("detected") instanceof Boolean, "PPT 检测标记无效"); out.put("detected",raw.getBoolean("detected"));
        timestamp(raw, out, "updatedAt"); path(raw, out, "file", cropPath(id), paths); return out;
    }
    static JSONObject enhancement(JSONObject raw, String id, Set<String> paths) throws IOException, JSONException {
        JSONObject out=new JSONObject(); integer(raw,out,"version",1,1); text(raw,out,"method",100);
        ok("local-conservative-v1".equals(out.getString("method")),"音频增强方式无效"); timestamp(raw,out,"createdAt");
        integer(raw,out,"frames",0,9007199254740991L); integer(raw,out,"durationMs",0,30L*24*3600000);
        text(raw,out,"warning",2000); path(raw,out,"file",enhancedPath(id),paths); return out;
    }
    static JSONObject transcript(JSONObject raw, String meetingId, Set<String> ids, Set<String> talkIds,
                                 Map<String,JSONObject> recordings, Set<String> paths) throws IOException, JSONException {
        JSONObject out=new JSONObject(); text(raw,out,"id",256); String id=out.getString("id");
        ok(!id.isEmpty() && id.chars().allMatch(c -> c >= 32 && c != 127) && ids.add(id),"字幕记录 ID 无效或重复");
        ok(meetingId.equals(raw.get("meetingId")),"字幕指向其他会议"); out.put("meetingId",meetingId);
        text(raw,out,"talkId",256); ok(talkIds.contains(out.getString("talkId")),"字幕引用不存在的报告");
        text(raw,out,"recordingId",256); JSONObject recording=recordings.get(out.getString("recordingId"));
        ok(recording!=null && out.getString("talkId").equals(recording.getString("talkId")) && recording.getInt("chunkCount")>0,"字幕音频不属于此报告或缺少音频");
        text(raw,out,"provider",100); ok("xfyun-file-llm".equals(out.getString("provider")),"字幕来源无效");
        text(raw,out,"source",100); ok(Arrays.asList("original","enhanced").contains(out.getString("source")),"字幕音频来源无效");
        ok(!"enhanced".equals(out.getString("source")) || !recording.isNull("enhancement"),"字幕引用缺失的增强音频");
        text(raw,out,"status",100); ok("complete".equals(out.getString("status")),"归档仅能包含已完成字幕");
        timestamp(raw,out,"createdAt"); timestamp(raw,out,"updatedAt");
        JSONArray source=raw.getJSONArray("segments"), segments=new JSONArray(); ok(source.length()<=100000,"字幕分段数量过多");
        long last=-1, maximum=(long)Math.ceil(recording.getDouble("durationMs"))+1000;
        for(int i=0;i<source.length();i++) {
            JSONObject item=source.getJSONObject(i), segment=new JSONObject();
            integer(item,segment,"startMs",0,maximum); integer(item,segment,"endMs",0,maximum);
            long start=segment.getLong("startMs"), end=segment.getLong("endMs");
            ok(start>=last && end>=start,"字幕时间顺序无效"); last=start;
            text(item,segment,"text",20000); text(item,segment,"speaker",2000); segments.put(segment);
        }
        out.put("segments",SubtitleUtils.validate(segments)); JSONObject files=new JSONObject(), rawFiles=raw.getJSONObject("files");
        for(String format:Arrays.asList("srt","vtt","txt")) path(rawFiles,files,format,subtitlePath(id,format),paths);
        out.put("files",files); return out;
    }
    static void addExportPaths(JSONObject source) throws JSONException {
        boolean features=false;
        JSONArray slides=source.getJSONArray("slides"), recordings=source.getJSONArray("recordings"), transcripts=source.getJSONArray("transcripts");
        for(int i=0;i<slides.length();i++) { JSONObject v=slides.getJSONObject(i); if(!v.isNull("pptCrop")){v.getJSONObject("pptCrop").put("file",cropPath(v.getString("id")));features=true;} }
        for(int i=0;i<recordings.length();i++) { JSONObject v=recordings.getJSONObject(i); if(!v.isNull("enhancement")){v.getJSONObject("enhancement").put("file",enhancedPath(v.getString("id")));features=true;} }
        for(int i=0;i<transcripts.length();i++) {
            JSONObject v=transcripts.getJSONObject(i), files=new JSONObject();
            for(String f:Arrays.asList("srt","vtt","txt"))files.put(f,subtitlePath(v.getString("id"),f)); v.put("files",files); features=true;
        }
        if(features)source.put("version",3);
    }
    static void validateWavPair(byte[] original,long originalSize,byte[] derived,long derivedSize,JSONObject recording) throws IOException,JSONException {
        JSONObject metadata=recording.getJSONObject("enhancement");
        long[] a=wav(original,originalSize), b=wav(derived,derivedSize); ok(Arrays.equals(a,b),"增强音频的采样格式或帧数与原录音不一致");
        String[] keys={"sampleRate","channels","bitsPerSample","frames"};for(int i=0;i<keys.length;i++)if(!recording.isNull(keys[i]))ok(recording.getLong(keys[i])==a[i],"原录音参数与实际采样内容不一致");
        ok(metadata.getLong("frames")==a[3] && metadata.getLong("durationMs")==a[3]*1000L/a[0],"增强音频时长与实际采样数不一致");
    }
    private static long[] wav(byte[] h,long size) throws IOException {
        ok(h.length>=44 && ascii(h,0,4).equals("RIFF") && ascii(h,8,4).equals("WAVE") && ascii(h,12,4).equals("fmt ") && ascii(h,36,4).equals("data") && u32(h,16)==16 && u16(h,20)==1,"增强音频必须与原录音同为完整标准 PCM WAV");
        int channels=u16(h,22), bits=u16(h,34); long rate=u32(h,24), bytes=u32(h,40); int frame=channels*bits/8;
        ok(channels>=1 && channels<=8 && bits>=8 && bits<=32 && bits%8==0 && rate>=8000 && rate<=384000 && frame>0 && bytes%frame==0 && size==44+bytes && u32(h,4)==size-8 && u16(h,32)==frame && u32(h,28)==rate*frame,"增强音频 WAV 参数或长度无效");
        return new long[]{rate,channels,bits,bytes/frame};
    }
    private static String ascii(byte[] h,int p,int n){return new String(h,p,n,StandardCharsets.US_ASCII);}
    private static int u16(byte[] h,int p){return(h[p]&255)|((h[p+1]&255)<<8);}
    private static long u32(byte[] h,int p){return(h[p]&255L)|((h[p+1]&255L)<<8)|((h[p+2]&255L)<<16)|((h[p+3]&255L)<<24);}
    private static void text(JSONObject raw,JSONObject out,String key,int max)throws IOException,JSONException {Object v=raw.get(key);ok(v instanceof String && ((String)v).length()<=max && ((String)v).indexOf('\0')<0,key+" 格式无效");out.put(key,v);}
    private static void integer(JSONObject raw,JSONObject out,String key,long min,long max)throws IOException,JSONException {Object v=raw.get(key);ok(v instanceof Number,key+" 不是数字");double d=((Number)v).doubleValue();ok(Double.isFinite(d)&&d==Math.rint(d)&&d>=min&&d<=max,key+" 数值无效");out.put(key,((Number)v).longValue());}
    private static void timestamp(JSONObject raw,JSONObject out,String key)throws IOException,JSONException {
        Object v=raw.get(key);if(v instanceof Number){integer(raw,out,key,0,8640000000000000L);return;}text(raw,out,key,64);
        try{java.time.Instant.parse(out.getString(key));}catch(java.time.format.DateTimeParseException e){try{java.time.OffsetDateTime.parse(out.getString(key));}catch(java.time.format.DateTimeParseException second){throw new IOException(key+" 时间无效",second);}}
    }
    private static void path(JSONObject raw,JSONObject out,String key,String expected,Set<String> paths)throws IOException,JSONException {text(raw,out,key,1024);ok(expected.equals(out.getString(key))&&paths.add(expected),"派生文件路径与记录不匹配");}
    private static void ok(boolean value,String text)throws IOException {if(!value)throw new IOException(text);}
}
