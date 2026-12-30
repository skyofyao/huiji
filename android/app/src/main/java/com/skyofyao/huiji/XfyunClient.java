package com.skyofyao.huiji;

import org.json.JSONArray;
import org.json.JSONObject;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.*;

/** Synchronous client for the official 录音文件转写大模型 v2 protocol (2026-10-18).
 * Call off the UI thread. This class never retries an upload or follows a redirect.
 */
public final class XfyunClient {
    public static final String DOCUMENTATION_URL = "https://www.xfyun.cn/doc/spark/asr_llm/Ifasr_llm.html";
    public static final String CONSOLE_URL = "https://console.xfyun.cn/services/new_lfasr";
    private static final String ORIGIN = "https://office-api-ist-dx.iflyaisol.com";
    public static final long MAX_DURATION_MS = 5L * 60 * 60 * 1000;
    public static final long MAX_BYTES = 500000000L;
    public static final long MIN_QUERY_INTERVAL_MS = 15000; // App policy, not a documented server guarantee.
    private static final int MAX_RESPONSE_BYTES = 64 * 1024 * 1024;
    private XfyunClient() {}

    public static final class Credentials {
        public final String appId, apiKey, apiSecret;
        public Credentials(String appId, String apiKey, String apiSecret) throws IOException {
            this.appId = field(appId); this.apiKey = field(apiKey); this.apiSecret = field(apiSecret);
        }
        private static String field(String value) throws IOException {
            if (value == null || value.trim().isEmpty()) throw new IOException("请先填写讯飞 AppID、APIKey 和 APISecret");
            String s = value.trim();
            if (s.length() > 4096) throw new IOException("讯飞凭据格式无效");
            for (int i = 0; i < s.length(); i++) if (Character.isWhitespace(s.charAt(i)) || Character.isISOControl(s.charAt(i)))
                throw new IOException("讯飞凭据中不能包含空格或换行");
            return s;
        }
        @Override public String toString() { return "XfyunCredentials[redacted]"; }
    }
    public static final class Job {
        public final String orderId, signatureRandom;
        public final long estimatedMs;
        public Job(String orderId, long estimatedMs, String signatureRandom) throws IOException {
            if (orderId == null || !orderId.matches("[A-Za-z0-9_-]{1,256}")) throw new IOException("讯飞返回的订单号无效");
            if (signatureRandom == null || !signatureRandom.matches("[A-Za-z0-9]{16}")) throw new IOException("缺少该字幕任务的查询随机串");
            this.orderId = orderId; this.estimatedMs = Math.max(0, estimatedMs); this.signatureRandom = signatureRandom;
        }
        public JSONObject toJson() {
            try { return new JSONObject().put("orderId", orderId).put("estimatedMs", estimatedMs).put("signatureRandom", signatureRandom); }
            catch (Exception impossible) { throw new IllegalStateException(impossible); }
        }
        public static Job fromJson(JSONObject json) throws IOException {
            if (json == null) throw new IOException("缺少字幕查询任务");
            return new Job(json.optString("orderId"), json.optLong("estimatedMs"), json.optString("signatureRandom"));
        }
    }
    public static final class QueryResult {
        public final String status, message;
        public final JSONArray segments;
        public final long estimatedMs, originalDurationMs, expireTimeMs;
        private QueryResult(String status, JSONArray segments, String message, long estimatedMs, long duration, long expire) {
            this.status = status; this.segments = segments; this.message = message;
            this.estimatedMs = Math.max(0, estimatedMs); this.originalDurationMs = Math.max(0, duration); this.expireTimeMs = expire;
        }
    }
    public static final class Cancellation {
        private volatile boolean cancelled;
        private volatile HttpURLConnection connection;
        public void cancel() { cancelled = true; HttpURLConnection c = connection; if (c != null) c.disconnect(); }
        public boolean isCancelled() { return cancelled || Thread.currentThread().isInterrupted(); }
        private void check() throws InterruptedIOException { if (isCancelled()) throw new InterruptedIOException("操作已取消"); }
    }
    /** No order ID was received. The server may have accepted the bytes; manual review before resubmission. */
    public static final class UploadUncertainException extends IOException {
        UploadUncertainException() { super("上传中断或未收到有效订单号。讯飞可能已创建任务，请先在讯飞控制台核实，避免重复提交计费。"); }
    }

    public static Job submit(File wav, long durationMs, Credentials credentials, String hotWords) throws IOException {
        return submit(wav, durationMs, credentials, hotWords, new Cancellation());
    }
    public static Job submit(File wav, long durationMs, Credentials credentials, String hotWords, Cancellation cancel) throws IOException {
        if (credentials == null) throw new IOException("请先配置讯飞凭据");
        if (hotWords != null && !hotWords.trim().isEmpty())
            throw new IOException("讯飞大模型当前公开接口未列出热词上传参数，本版暂不提交热词");
        if (cancel == null) cancel = new Cancellation();
        validateWav(wav, durationMs); cancel.check();
        long expectedBytes = wav.length(); String random = nonce();
        Map<String,String> params = uploadParameters(credentials, wav.getName(), expectedBytes, durationMs, now(), random);
        HttpURLConnection connection = null; boolean started = false;
        try {
            connection = connect("/v2/upload", params, credentials, "application/octet-stream", expectedBytes);
            cancel.connection = connection; cancel.check(); started = true;
            try (InputStream in = new BufferedInputStream(new FileInputStream(wav)); OutputStream out = connection.getOutputStream()) {
                byte[] buffer = new byte[65536]; long count = 0; int n;
                while ((n = in.read(buffer)) != -1) { cancel.check(); count += n; if (count > expectedBytes) throw new IOException(); out.write(buffer, 0, n); }
                if (count != expectedBytes || wav.length() != expectedBytes) throw new IOException();
            }
            JSONObject response = response(connection, cancel);
            success(response);
            return parseUpload(response, random);
        } catch (ApiException e) { throw e; }
        catch (IOException e) { if (started) throw new UploadUncertainException(); throw safeNetworkError(cancel); }
        finally { cancel.connection = null; if (connection != null) connection.disconnect(); }
    }
    public static QueryResult query(Job job, Credentials credentials) throws IOException {
        return query(job, credentials, new Cancellation());
    }
    public static QueryResult query(String orderId, String signatureRandom, Credentials credentials) throws IOException {
        return query(new Job(orderId, 0, signatureRandom), credentials);
    }
    public static QueryResult query(Job job, Credentials credentials, Cancellation cancel) throws IOException {
        if (job == null || credentials == null) throw new IOException("缺少字幕订单或讯飞配置");
        if (cancel == null) cancel = new Cancellation();
        Map<String,String> params = common(credentials, now(), job.signatureRandom);
        params.put("orderId", job.orderId); params.put("resultType", "transfer");
        HttpURLConnection connection = null;
        JSONObject body;
        try {
            cancel.check(); connection = connect("/v2/getResult", params, credentials, "application/json", 2);
            cancel.connection = connection; cancel.check();
            try (OutputStream out = connection.getOutputStream()) { out.write(new byte[]{'{','}'}); }
            body = response(connection, cancel);
        } catch (IOException e) { throw safeNetworkError(cancel); }
        finally { cancel.connection = null; if (connection != null) connection.disconnect(); }
        // Protocol failures carry safe, actionable messages. Do not mislabel an accepted order's
        // malformed/incomplete result as a network outage or disclose raw HTTP exception URLs.
        return parseQuery(body);
    }
    private static IOException safeNetworkError(Cancellation cancel) {
        return new IOException(cancel.isCancelled() ? "查询或上传已取消；已有订单可稍后继续查询" : "无法连接讯飞，请检查网络和手机自动校时后重试查询；已有订单无需重新上传");
    }
    static Map<String,String> uploadParameters(Credentials c, String fileName, long bytes, long duration, String date, String random) {
        Map<String,String> p = common(c,date,random);
        p.put("appId",c.appId); p.put("fileName",fileName); p.put("fileSize",Long.toString(bytes));
        p.put("duration",Long.toString(duration)); p.put("durationCheckDisable","false"); p.put("language","autodialect");
        p.put("audioMode","fileStream"); p.put("eng_smoothproc","false"); p.put("eng_colloqproc","false");
        p.put("eng_vad_mdn","1"); p.put("eng_rlang","0");
        // Role separation requires an extra service entitlement; do not enable it without that configuration.
        p.put("roleType","0");
        return p;
    }
    private static Map<String,String> common(Credentials c, String date, String random) {
        Map<String,String> p = new TreeMap<>(); p.put("accessKeyId", c.apiKey); p.put("dateTime",date); p.put("signatureRandom",random); return p;
    }
    static String canonical(Map<String,String> params) throws IOException {
        StringBuilder out = new StringBuilder();
        for (Map.Entry<String,String> entry : new TreeMap<>(params).entrySet()) {
            String value = entry.getValue();
            if ("signature".equals(entry.getKey()) || value == null || value.isEmpty()) continue;
            if (out.length() != 0) out.append('&');
            out.append(encode(entry.getKey())).append('=').append(encode(value));
        }
        return out.toString();
    }
    static String signature(String secret, Map<String,String> params) throws IOException {
        try {
            Mac mac = Mac.getInstance("HmacSHA1"); mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA1"));
            return Base64.getEncoder().encodeToString(mac.doFinal(canonical(params).getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) { throw new IOException("设备无法生成讯飞请求签名"); }
    }
    private static String encode(String value) throws IOException { return URLEncoder.encode(value, "UTF-8"); }
    private static String now() { return new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.ROOT).format(new Date()); }
    private static String nonce() {
        final String chars="ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";
        SecureRandom rng=new SecureRandom(); StringBuilder out=new StringBuilder();
        for(int i=0;i<16;i++) out.append(chars.charAt(rng.nextInt(chars.length()))); return out.toString();
    }
    private static HttpURLConnection connect(String path, Map<String,String> p, Credentials c, String type, long size) throws IOException {
        URL target = new URL(ORIGIN + path + "?" + canonical(p));
        HttpURLConnection connection = (HttpURLConnection) target.openConnection();
        connection.setInstanceFollowRedirects(false); connection.setRequestMethod("POST");
        connection.setConnectTimeout(20000); connection.setReadTimeout(60000); connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", type); connection.setRequestProperty("Accept", "application/json");
        connection.setRequestProperty("signature", signature(c.apiSecret,p));
        connection.setFixedLengthStreamingMode(size); return connection;
    }
    private static JSONObject response(HttpURLConnection connection, Cancellation cancel) throws IOException {
        cancel.check(); int code=connection.getResponseCode();
        if(code<200 || code>=300) throw new IOException("讯飞 HTTP 请求失败");
        try (InputStream input=connection.getInputStream(); ByteArrayOutputStream bytes=new ByteArrayOutputStream()) {
            byte[] b=new byte[16384]; int n;
            while((n=input.read(b))!=-1) {cancel.check(); if(bytes.size()>MAX_RESPONSE_BYTES-n) throw new IOException("讯飞响应过大"); bytes.write(b,0,n);}
            try{return new JSONObject(new String(bytes.toByteArray(),StandardCharsets.UTF_8));}
            catch(Exception e){throw new IOException("讯飞返回的内容格式无效");}
        }
    }
    private static final class ApiException extends IOException { ApiException(String message){super(message);} }
    private static void success(JSONObject response) throws IOException {
        String code=response.optString("code", ""); if("000000".equals(code)) return;
        String detail;
        switch(code) {
            case "000002": case "100007": detail="讯飞凭据或服务权限不正确，请确认已开通录音文件转写大模型";break;
            case "100008":detail="讯飞签名时间过期，请开启手机自动设置日期和时间";break;
            case "100009":detail="讯飞签名验证失败，请检查 APIKey 和 APISecret 是否属于同一应用";break;
            case "100012":detail="讯飞请求频率受限，请稍后查询已有订单";break;
            case "100001":case "100004":case "100037":case "100039":detail="讯飞订单不可用，请到控制台核实订单状态";break;
            default:detail="讯飞未受理此次请求，请检查服务额度、权限和参数";
        }
        // Do not echo server descInfo: a gateway may include request parameters and credentials.
        if(code.matches("[0-9]{1,8}")) detail+="（错误码 "+code+"）";
        throw new ApiException(detail);
    }
    static Job parseUpload(JSONObject response, String random) throws IOException {
        success(response); JSONObject content=response.optJSONObject("content");
        if(content==null) throw new IOException("讯飞未返回有效订单号");
        return new Job(content.optString("orderId"),content.optLong("taskEstimateTime"),random);
    }
    static QueryResult parseQuery(JSONObject response) throws IOException {
        if("100013".equals(response.optString("code"))) return new QueryResult("pending",new JSONArray(),"讯飞仍在转写，请稍后查询",MIN_QUERY_INTERVAL_MS,0,0);
        success(response); JSONObject content=response.optJSONObject("content");
        JSONObject info=content==null?null:content.optJSONObject("orderInfo");
        if(info==null || !info.has("status")) throw new IOException("讯飞返回的任务状态不完整，请稍后重新查询");
        int status=info.optInt("status",Integer.MIN_VALUE), fail=info.optInt("failType",0);
        long duration=info.optLong("originalDuration"), estimate=content.optLong("taskEstimateTime"), expire=info.optLong("expireTime");
        if(status==-1 || (fail!=0 && status==4)) return new QueryResult("failed",new JSONArray(),failureMessage(fail),0,duration,expire);
        if(status==0 || status==3) return new QueryResult("pending",new JSONArray(),"讯飞正在转写，可稍后继续查询",estimate,duration,expire);
        if(status!=4) throw new IOException("讯飞返回未知任务状态，请在控制台核实");
        try {
            Object value=content.opt("orderResult"); JSONObject result;
            if(value instanceof JSONObject) result=(JSONObject)value;
            else if(value instanceof String && !((String)value).isEmpty()) result=new JSONObject((String)value);
            else throw new IOException("讯飞任务已完成，但未返回可用字幕，请重新查询");
            // Preserve the original speech if a response includes both original and smoothed variants.
            JSONArray lattice=result.optJSONArray("lattice2"); if(lattice==null) lattice=result.optJSONArray("lattice");
            if(lattice==null) throw new IOException("讯飞结果中缺少原始转写分句");
            JSONArray segments=new JSONArray();
            if(lattice.length()>100000) throw new IOException("讯飞返回分句过多");
            for(int i=0;i<lattice.length();i++) {
                JSONObject element=lattice.getJSONObject(i); Object bestValue=element.get("json_1best");
                JSONObject best=bestValue instanceof JSONObject?(JSONObject)bestValue:new JSONObject((String)bestValue);
                JSONObject st=best.getJSONObject("st"); long begin=timeNumber(st.get("bg")), end=timeNumber(st.get("ed"));
                StringBuilder text=new StringBuilder(); JSONArray rt=st.getJSONArray("rt");
                for(int r=0;r<rt.length();r++) { JSONArray words=rt.getJSONObject(r).getJSONArray("ws");
                    for(int w=0;w<words.length();w++) { JSONArray candidates=words.getJSONObject(w).optJSONArray("cw");
                        if(candidates==null || candidates.length()==0) throw new IOException("讯飞词语结果不完整");
                        JSONObject first=candidates.getJSONObject(0); String kind=first.optString("wp");
                        // g is a paragraph boundary, not a spoken word.
                        if(!"g".equals(kind)) text.append(first.getString("w"));
                    }
                }
                String speech=text.toString().trim(); if(speech.isEmpty()) continue;
                if(duration>0 && end>duration+1000) throw new IOException("讯飞字幕超出了录音时长");
                String role=st.optString("rl",""); if(!role.matches("[0-9]{1,4}")) role="";
                segments.put(new JSONObject().put("startMs",begin).put("endMs",end).put("text",speech).put("speaker",role));
            }
            segments=SubtitleUtils.validate(segments);
            return new QueryResult("complete",segments,segments.length()==0?"转写完成，未识别到可用语音":"转写完成，请校对专业术语和人名",0,duration,expire);
        } catch(IOException e){throw e;} catch(Exception e){throw new IOException("讯飞字幕结构无效，请重新查询；无需重新上传");}
    }
    private static long timeNumber(Object value) throws IOException {
        String s=String.valueOf(value); if(!s.matches("[0-9]{1,9}")) throw new IOException("讯飞字幕时间无效");
        return Long.parseLong(s);
    }
    private static String failureMessage(int type) {
        switch(type){case 1:return "讯飞接收音频失败，请在控制台核实后决定是否重新提交";case 2:return "讯飞无法解码音频";
            case 3:return "讯飞语音识别失败";case 4:return "录音超过讯飞单次最长 5 小时限制";
            case 5:return "讯飞校验音频时长失败";case 6:return "讯飞判定该音频为静音";default:return "讯飞转写任务失败，请在控制台核实服务状态";}
    }
    static void validateWav(File file,long duration) throws IOException {
        if(file==null || !file.isFile() || file.length()<44) throw new IOException("找不到完整录音，请先结束并保存录音");
        if(file.length()>MAX_BYTES || duration>MAX_DURATION_MS) throw new IOException("讯飞单个录音需在 5 小时、500MB 以内");
        if(duration<=0) throw new IOException("录音时长无效");
        // This APP creates canonical PCM WAV; accepting only that form avoids mislabelling compressed content.
        try(RandomAccessFile in=new RandomAccessFile(file,"r")) {
            byte[] h=new byte[44];in.readFully(h);
            if(!ascii(h,0,"RIFF") || !ascii(h,8,"WAVE") || !ascii(h,12,"fmt ") || !ascii(h,36,"data")
                    || u32(h,16)!=16 || u16(h,20)!=1 || u16(h,22)!=1 || u16(h,34)!=16 || u16(h,32)!=2)
                throw new IOException("字幕目前支持 APP 保存的单声道 16bit PCM WAV 原录音");
            long rate=u32(h,24),data=u32(h,40);
            if((rate!=16000 && rate!=8000) || u32(h,28)!=rate*2 || data%2!=0 || data+44!=in.length() || u32(h,4)+8!=in.length())
                throw new IOException("录音 WAV 文件不完整或采样格式不支持");
            long actual=data/2*1000/rate;
            if(actual<=0 || Math.abs(actual-duration)>10) throw new IOException("录音文件时长与记录不一致，请先保存录音后重试");
        }
    }
    private static boolean ascii(byte[] b,int at,String text) {for(int i=0;i<text.length();i++)if(b[at+i]!=(byte)text.charAt(i))return false;return true;}
    private static int u16(byte[] b,int at){return (b[at]&255)|((b[at+1]&255)<<8);}
    private static long u32(byte[] b,int at){return (b[at]&255L)|((b[at+1]&255L)<<8)|((b[at+2]&255L)<<16)|((b[at+3]&255L)<<24);}
}
