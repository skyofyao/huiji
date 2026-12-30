package com.skyofyao.huiji;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import android.text.InputType;
import android.view.View;
import android.view.WindowManager;
import android.widget.*;
import org.json.JSONObject;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** User-owned credentials: encrypted by a non-exportable AndroidKeyStore key, never put in NativeStore. */
public final class XfyunSettings {
    private static final String PREFS = "xfyun_private_v1", VALUE = "credentials", ALIAS = "huiji.xfyun.aes.v1";
    private static final byte[] AAD = "huiji/xfyun/credentials/v1".getBytes(StandardCharsets.UTF_8);
    private XfyunSettings() {}

    public static XfyunClient.Credentials read(Context context) throws IOException {
        String stored = prefs(context).getString(VALUE, "");
        if (stored.isEmpty()) throw new IOException("请先在字幕设置中填写讯飞 AppID、APIKey 和 APISecret");
        try {
            JSONObject envelope = new JSONObject(stored);
            byte[] iv = Base64.getDecoder().decode(envelope.getString("iv"));
            byte[] data = Base64.getDecoder().decode(envelope.getString("data"));
            if (iv.length != 12 || data.length < 16 || data.length > 65536) throw new IOException();
            KeyStore store = keyStore();
            if (!store.containsAlias(ALIAS)) throw new IOException();
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, (SecretKey) store.getKey(ALIAS, null), new GCMParameterSpec(128, iv));
            cipher.updateAAD(AAD);
            byte[] plaintext = cipher.doFinal(data);
            try {
                JSONObject json = new JSONObject(new String(plaintext, StandardCharsets.UTF_8));
                return new XfyunClient.Credentials(json.getString("appId"), json.getString("apiKey"), json.getString("apiSecret"));
            } finally { java.util.Arrays.fill(plaintext, (byte) 0); }
        } catch (Exception e) { throw new IOException("本机讯飞配置无法解密，请在字幕设置中重新填写三项凭据"); }
    }
    public static boolean isConfigured(Context context) {
        try { read(context); return true; } catch (IOException e) { return false; }
    }
    static void save(Context context, XfyunClient.Credentials credentials) throws IOException {
        byte[] plaintext = null;
        try {
            JSONObject json = new JSONObject().put("appId", credentials.appId).put("apiKey", credentials.apiKey).put("apiSecret", credentials.apiSecret);
            plaintext = json.toString().getBytes(StandardCharsets.UTF_8);
            KeyStore store = keyStore(); SecretKey key;
            if (store.containsAlias(ALIAS)) key = (SecretKey) store.getKey(ALIAS, null);
            else {
                KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore");
                generator.init(new KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                        .setRandomizedEncryptionRequired(true).setKeySize(256).build());
                key = generator.generateKey();
            }
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding"); cipher.init(Cipher.ENCRYPT_MODE, key); cipher.updateAAD(AAD);
            byte[] encrypted = cipher.doFinal(plaintext);
            JSONObject envelope = new JSONObject().put("iv", Base64.getEncoder().encodeToString(cipher.getIV()))
                    .put("data", Base64.getEncoder().encodeToString(encrypted));
            if (!prefs(context).edit().putString(VALUE, envelope.toString()).commit()) throw new IOException();
        } catch (Exception e) { throw new IOException("讯飞配置保存失败，原配置未主动删除，请检查手机存储后重试"); }
        finally { if (plaintext != null) java.util.Arrays.fill(plaintext, (byte) 0); }
    }
    private static SharedPreferences prefs(Context c) { return c.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE); }
    private static KeyStore keyStore() throws Exception { KeyStore store=KeyStore.getInstance("AndroidKeyStore"); store.load(null); return store; }

    public static void show(Activity activity, Runnable onSaved) {
        XfyunClient.Credentials old = null; String error = "";
        try { old = read(activity); } catch (IOException e) {
            if (!prefs(activity).getString(VALUE, "").isEmpty()) error=e.getMessage();
        }
        final XfyunClient.Credentials previous = old;
        LinearLayout form=Ui.column(activity); int pad=Ui.dp(activity,20); form.setPadding(pad,pad,pad,pad);
        form.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        form.addView(Ui.text(activity,"开通“录音文件转写大模型”，将同一应用的三项凭据填入。保存后仍需主动点击生成字幕才上传录音；讯飞按账号额度和套餐计费。",14,Ui.INK));
        Ui.gap(form,10);
        form.addView(Ui.button(activity,"打开讯飞开通页面",false,()->open(activity,XfyunClient.CONSOLE_URL)));
        form.addView(Ui.button(activity,"查看官方配置文档",false,()->open(activity,XfyunClient.DOCUMENTATION_URL)));
        if(!error.isEmpty()) {Ui.gap(form,8);form.addView(Ui.text(activity,error,13,Ui.MUTED));}
        EditText appId=input(activity,form,"AppID",false,previous==null?"":previous.appId);
        EditText apiKey=input(activity,form,"APIKey",true,"");
        EditText apiSecret=input(activity,form,"APISecret",true,"");
        if(previous!=null){apiKey.setHint("已保存；留空保留原 APIKey");apiSecret.setHint("已保存；留空保留原 APISecret");}
        Ui.gap(form,9);
        form.addView(Ui.text(activity,previous==null?"凭据仅加密保存在此手机，不写入安装包和报告 ZIP。卸载后需重新配置。":"APIKey、APISecret 留空会分别保留原值；更换 AppID 时请同时填写两项新密钥。凭据不随报告 ZIP 导出。",12,Ui.MUTED));
        ScrollView scroller=new ScrollView(activity);scroller.addView(form);
        AlertDialog dialog=new AlertDialog.Builder(activity).setTitle("讯飞自动字幕设置").setView(scroller)
                .setPositiveButton("保存",null).setNegativeButton("取消",null).setNeutralButton("清除配置",null).create();
        dialog.setOnShowListener(ignored->{
            if(dialog.getWindow()!=null) dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v->{
                try {
                    String id=appId.getText().toString().trim(),key=apiKey.getText().toString().trim(),secret=apiSecret.getText().toString().trim();
                    if(previous!=null && !id.equals(previous.appId) && (key.isEmpty()||secret.isEmpty())) throw new IOException("更换 AppID 时，请填写对应的新 APIKey 和 APISecret");
                    if(previous!=null){if(key.isEmpty())key=previous.apiKey;if(secret.isEmpty())secret=previous.apiSecret;}
                    save(activity,new XfyunClient.Credentials(id,key,secret));apiKey.setText("");apiSecret.setText("");dialog.dismiss();
                    Toast.makeText(activity,"讯飞配置已保存在本机",Toast.LENGTH_SHORT).show();if(onSaved!=null)onSaved.run();
                } catch(IOException e){Toast.makeText(activity,e.getMessage(),Toast.LENGTH_LONG).show();}
            });
            dialog.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v->new AlertDialog.Builder(activity).setTitle("清除本机讯飞配置？")
                    .setMessage("录音和已生成字幕会保留；查询已有任务时需重新填写原应用凭据。")
                    .setNegativeButton("取消",null).setPositiveButton("清除",(d,w)->{
                        if(prefs(activity).edit().remove(VALUE).commit()){
                            try{keyStore().deleteEntry(ALIAS);}catch(Exception ignoredDelete){}
                            apiKey.setText("");apiSecret.setText("");dialog.dismiss();if(onSaved!=null)onSaved.run();
                        }else Toast.makeText(activity,"配置未能清除，请重试",Toast.LENGTH_LONG).show();
                    }).show());
        });
        dialog.setOnDismissListener(d->{apiKey.setText("");apiSecret.setText("");});
        dialog.show();
    }
    private static EditText input(Activity a,LinearLayout parent,String label,boolean password,String initial){
        Ui.gap(parent,8);parent.addView(Ui.text(a,label,13,Ui.INK));EditText edit=new EditText(a);edit.setSingleLine(true);
        edit.setInputType(InputType.TYPE_CLASS_TEXT|(password?InputType.TYPE_TEXT_VARIATION_PASSWORD:InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD));
        edit.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);edit.setText(initial);parent.addView(edit,new LinearLayout.LayoutParams(-1,-2));return edit;
    }
    private static void open(Activity a,String url){try{a.startActivity(new Intent(Intent.ACTION_VIEW,Uri.parse(url)));}catch(Exception e){Toast.makeText(a,"未找到浏览器，请访问讯飞开放平台控制台",Toast.LENGTH_LONG).show();}}
}
