package br.davi.figurinhas;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import com.google.android.gms.common.moduleinstall.ModuleInstall;
import com.google.android.gms.common.moduleinstall.ModuleInstallClient;
import com.google.android.gms.common.moduleinstall.ModuleInstallRequest;
import com.google.mlkit.vision.common.InputImage;
import com.google.mlkit.vision.segmentation.subject.SubjectSegmentation;
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenter;
import com.google.mlkit.vision.segmentation.subject.SubjectSegmenterOptions;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity {
    private static final int REQ_PICK = 10, REQ_WHATSAPP = 20;
    private static final long MAX_SHARED_VIDEO = 200L * 1024 * 1024;

    private WebView web;
    private ValueCallback<Uri[]> fileCallback;
    private boolean pageReady;

    // Conteúdo recebido por "Compartilhar"
    private String sharedKind = "";      // "image" | "video" | ""
    private String sharedImage;          // data URL
    private String sharedVideoMime = "video/mp4";
    private File sharedVideoFile;

    // Recorte automático
    private SubjectSegmenter segmenter;
    private String maskResult;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(Color.parseColor("#075E54"));
        web = new WebView(this);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        s.setMediaPlaybackRequiresUserGesture(false);

        web.addJavascriptInterface(new Bridge(), "Android");
        web.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView v, String url) { pageReady = true; notifyShared(); }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = cb;
                // Respeita o "accept" do <input>: image/* para pacotes normais, video/* para animados
                List<String> tipos = new ArrayList<>();
                if (p.getAcceptTypes() != null)
                    for (String t : p.getAcceptTypes()) for (String x : t.split(",")) if (!x.trim().isEmpty()) tipos.add(x.trim());
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                if (tipos.size() == 1) i.setType(tipos.get(0));
                else if (tipos.isEmpty()) i.setType("image/*");
                else { i.setType("*/*"); i.putExtra(Intent.EXTRA_MIME_TYPES, tipos.toArray(new String[0])); }
                boolean video = tipos.size() == 1 && tipos.get(0).startsWith("video");
                try { startActivityForResult(Intent.createChooser(i, video ? "Escolher vídeo" : "Escolher foto"), REQ_PICK); }
                catch (ActivityNotFoundException e) { fileCallback = null; return false; }
                return true;
            }
        });
        handleShare(getIntent());
        web.loadUrl("file:///android_asset/index.html");
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleShare(intent);
        notifyShared();
    }

    private void handleShare(Intent i) {
        if (i == null || !Intent.ACTION_SEND.equals(i.getAction())) return;
        Uri uri = i.getParcelableExtra(Intent.EXTRA_STREAM);
        if (uri == null) return;
        String type = i.getType();
        if (type == null) type = getContentResolver().getType(uri);
        if (type != null && type.startsWith("video/")) handleSharedVideo(uri, type);
        else handleSharedImage(uri);
    }

    private void handleSharedImage(Uri uri) {
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            Bitmap bmp = BitmapFactory.decodeStream(in);
            if (bmp == null) throw new Exception();
            int max = 2048, w = bmp.getWidth(), h = bmp.getHeight();
            if (Math.max(w, h) > max) {
                float k = (float) max / Math.max(w, h);
                bmp = Bitmap.createScaledBitmap(bmp, Math.round(w * k), Math.round(h * k), true);
            }
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            boolean alpha = bmp.hasAlpha();
            bmp.compress(alpha ? Bitmap.CompressFormat.PNG : Bitmap.CompressFormat.JPEG, 92, bo);
            sharedImage = "data:image/" + (alpha ? "png" : "jpeg") + ";base64,"
                    + Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP);
            sharedKind = "image";
        } catch (Exception e) {
            Toast.makeText(this, "Não consegui abrir a imagem", Toast.LENGTH_SHORT).show();
        }
    }

    private void handleSharedVideo(Uri uri, String type) {
        File f = new File(getCacheDir(), "compartilhado.vid");
        try (InputStream in = getContentResolver().openInputStream(uri);
             FileOutputStream out = new FileOutputStream(f)) {
            byte[] buf = new byte[256 * 1024];
            long total = 0;
            int n;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > MAX_SHARED_VIDEO) throw new Exception("grande");
                out.write(buf, 0, n);
            }
            sharedVideoFile = f;
            sharedVideoMime = type;
            sharedKind = "video";
        } catch (Exception e) {
            f.delete();
            Toast.makeText(this, "grande".equals(e.getMessage()) ? "Vídeo grande demais (máx. 200 MB)" : "Não consegui abrir o vídeo",
                    Toast.LENGTH_LONG).show();
        }
    }

    private void notifyShared() {
        if (pageReady && !sharedKind.isEmpty()) web.evaluateJavascript("window.onShared && window.onShared()", null);
    }

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_PICK) {
            if (fileCallback != null) {
                Uri u = (res == RESULT_OK && data != null) ? data.getData() : null;
                fileCallback.onReceiveValue(u == null ? null : new Uri[]{u});
                fileCallback = null;
            }
        } else if (req == REQ_WHATSAPP) {
            String msg;
            if (res == RESULT_OK) msg = "Pacote adicionado ao WhatsApp!";
            else {
                String err = data == null ? null : data.getStringExtra("validation_error");
                msg = err != null ? "WhatsApp recusou: " + err : "Adição cancelada (ou o pacote já estava no WhatsApp)";
            }
            Toast.makeText(this, msg, Toast.LENGTH_LONG).show();
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        web.evaluateJavascript("window.goBack ? window.goBack() : false", v -> {
            if (!"true".equals(v)) MainActivity.super.onBackPressed();
        });
    }

    private boolean installed(String pkg) {
        try { getPackageManager().getPackageInfo(pkg, 0); return true; }
        catch (PackageManager.NameNotFoundException e) { return false; }
    }

    private void addToWhatsApp(String id) {
        JSONObject p = PackStore.read(this, id);
        if (p == null) return;
        boolean wa = installed("com.whatsapp"), wb = installed("com.whatsapp.w4b");
        if (!wa && !wb) { Toast.makeText(this, "WhatsApp não encontrado", Toast.LENGTH_LONG).show(); return; }
        Intent i = new Intent("com.whatsapp.intent.action.ENABLE_STICKER_PACK");
        i.putExtra("sticker_pack_id", id);
        i.putExtra("sticker_pack_authority", getPackageName() + ".stickercontentprovider");
        i.putExtra("sticker_pack_name", p.optString("name"));
        if (wa && !wb) i.setPackage("com.whatsapp");
        else if (wb && !wa) i.setPackage("com.whatsapp.w4b");
        try { startActivityForResult(wa && wb ? Intent.createChooser(i, "Adicionar em") : i, REQ_WHATSAPP); }
        catch (ActivityNotFoundException e) {
            Toast.makeText(this, "Atualize o WhatsApp para adicionar figurinhas", Toast.LENGTH_LONG).show();
        }
    }

    /* ===================== Recorte automático (ML Kit) ===================== */

    private SubjectSegmenter seg() {
        if (segmenter == null) {
            segmenter = SubjectSegmentation.getClient(
                    new SubjectSegmenterOptions.Builder().enableForegroundConfidenceMask().build());
        }
        return segmenter;
    }

    private void maskReply(boolean ok, String msg) {
        runOnUiThread(() -> web.evaluateJavascript(
                "window.onMaskReady && window.onMaskReady(" + ok + "," + JSONObject.quote(msg == null ? "" : msg) + ")", null));
    }

    private void removeBackground(String dataUrl) {
        final Bitmap bmp;
        try {
            int i = dataUrl.indexOf(',');
            byte[] raw = Base64.decode(i > 0 ? dataUrl.substring(i + 1) : dataUrl, Base64.DEFAULT);
            bmp = BitmapFactory.decodeByteArray(raw, 0, raw.length);
            if (bmp == null) throw new Exception();
        } catch (Exception e) { maskReply(false, "Imagem inválida"); return; }

        runOnUiThread(() -> {
            ModuleInstallClient mic = ModuleInstall.getClient(this);
            mic.installModules(ModuleInstallRequest.newBuilder().addApi(seg()).build())
                    .addOnSuccessListener(r -> {
                        if (r.areModulesAlreadyInstalled()) segment(bmp);
                        else maskReply(false, "Baixando o recorte automático (só na primeira vez). Tente de novo em alguns segundos.");
                    })
                    .addOnFailureListener(e -> segment(bmp)); // tenta mesmo assim
        });
    }

    private void segment(Bitmap bmp) {
        seg().process(InputImage.fromBitmap(bmp, 0))
                .addOnSuccessListener(res -> {
                    try {
                        FloatBuffer fb = res.getForegroundConfidenceMask();
                        if (fb == null) throw new Exception("sem máscara");
                        int w = bmp.getWidth(), h = bmp.getHeight();
                        int[] px = new int[w * h];
                        fb.rewind();
                        boolean achou = false;
                        for (int k = 0; k < px.length && fb.hasRemaining(); k++) {
                            float c = fb.get();
                            // suaviza: abaixo de 0.25 some, acima de 0.75 fica inteiro
                            float a = (c - 0.25f) / 0.5f;
                            a = a < 0 ? 0 : (a > 1 ? 1 : a);
                            int ai = Math.round(a * 255);
                            if (ai > 128) achou = true;
                            px[k] = ai << 24;
                        }
                        if (!achou) { maskReply(false, "Não encontrei nenhum objeto ou pessoa em destaque nessa foto"); return; }
                        Bitmap m = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888);
                        ByteArrayOutputStream bo = new ByteArrayOutputStream();
                        m.compress(Bitmap.CompressFormat.PNG, 100, bo);
                        maskResult = "data:image/png;base64," + Base64.encodeToString(bo.toByteArray(), Base64.NO_WRAP);
                        maskReply(true, "");
                    } catch (Exception e) { maskReply(false, "Falha no recorte: " + e.getMessage()); }
                })
                .addOnFailureListener(e -> {
                    String m = String.valueOf(e.getMessage());
                    if (m.toLowerCase().contains("download") || m.toLowerCase().contains("waiting"))
                        maskReply(false, "O recorte automático ainda está sendo baixado. Tente de novo em alguns segundos.");
                    else maskReply(false, "Falha no recorte: " + m);
                });
    }

    /* ===================== Ponte JS ===================== */

    private static String ok(Object v) {
        try { return new JSONObject().put("ok", true).put("data", v == null ? JSONObject.NULL : v).toString(); }
        catch (Exception e) { return "{\"ok\":true}"; }
    }
    private static String fail(Exception e) {
        try { return new JSONObject().put("ok", false).put("error", String.valueOf(e.getMessage())).toString(); }
        catch (Exception x) { return "{\"ok\":false}"; }
    }

    /** Tudo responde JSON {ok, data|error}. */
    class Bridge {
        @JavascriptInterface public String listPacks() {
            try {
                JSONArray a = new JSONArray();
                for (JSONObject p : PackStore.all(MainActivity.this)) {
                    JSONObject o = new JSONObject();
                    o.put("id", p.optString("id"));
                    o.put("name", p.optString("name"));
                    o.put("publisher", p.optString("publisher"));
                    o.put("animated", p.optBoolean("animated"));
                    o.put("count", p.optJSONArray("stickers").length());
                    o.put("tray", PackStore.fileBase64(MainActivity.this, p.optString("id"), PackStore.TRAY));
                    a.put(o);
                }
                return ok(a);
            } catch (Exception e) { return fail(e); }
        }
        @JavascriptInterface public String getPack(String id) {
            try {
                JSONObject p = PackStore.read(MainActivity.this, id);
                if (p == null) throw new Exception("Pacote não encontrado");
                JSONArray st = p.getJSONArray("stickers");
                for (int i = 0; i < st.length(); i++) {
                    JSONObject s = st.getJSONObject(i);
                    s.put("src", PackStore.fileBase64(MainActivity.this, id, s.optString("file")));
                }
                return ok(p);
            } catch (Exception e) { return fail(e); }
        }
        @JavascriptInterface public String createPack(String name, String pub, String animated) {
            try { return ok(PackStore.create(MainActivity.this, name, pub, "1".equals(animated))); } catch (Exception e) { return fail(e); }
        }
        @JavascriptInterface public String renamePack(String id, String name, String pub) {
            try { PackStore.rename(MainActivity.this, id, name, pub); return ok(null); } catch (Exception e) { return fail(e); }
        }
        @JavascriptInterface public String deletePack(String id) {
            PackStore.delete(MainActivity.this, id); return ok(null);
        }
        @JavascriptInterface public String addSticker(String id, String png, String emoji) {
            try { return ok(PackStore.addSticker(MainActivity.this, id, png, emoji)); } catch (Exception e) { return fail(e); }
        }
        @JavascriptInterface public String addAnimated(String id, String webp, String trayPng, String emoji) {
            try { return ok(PackStore.addAnimated(MainActivity.this, id, webp, trayPng, emoji)); } catch (Exception e) { return fail(e); }
        }
        @JavascriptInterface public String deleteSticker(String id, String file) {
            try { PackStore.deleteSticker(MainActivity.this, id, file); return ok(null); } catch (Exception e) { return fail(e); }
        }
        @JavascriptInterface public String setTray(String id, String file) {
            try { PackStore.setTray(MainActivity.this, id, file); return ok(null); } catch (Exception e) { return fail(e); }
        }

        // ----- compartilhado -----
        @JavascriptInterface public String sharedKind() { return sharedKind; }
        @JavascriptInterface public String takeSharedImage() {
            String s = sharedImage; sharedImage = null; sharedKind = ""; return s == null ? "" : s;
        }
        @JavascriptInterface public String sharedVideoMime() { return sharedVideoMime; }
        @JavascriptInterface public int sharedVideoSize() {
            return sharedVideoFile != null && sharedVideoFile.exists() ? (int) sharedVideoFile.length() : 0;
        }
        @JavascriptInterface public String readSharedVideo(int offset, int len) {
            try (RandomAccessFile r = new RandomAccessFile(sharedVideoFile, "r")) {
                long rest = r.length() - offset;
                if (rest <= 0) return "";
                byte[] buf = new byte[(int) Math.min(len, rest)];
                r.seek(offset);
                r.readFully(buf);
                return Base64.encodeToString(buf, Base64.NO_WRAP);
            } catch (Exception e) { return ""; }
        }
        @JavascriptInterface public void clearShared() {
            sharedKind = "";
            sharedImage = null;
            if (sharedVideoFile != null) { sharedVideoFile.delete(); sharedVideoFile = null; }
        }

        // ----- recorte automático -----
        @JavascriptInterface public void removeBackground(String dataUrl) { MainActivity.this.removeBackground(dataUrl); }
        @JavascriptInterface public String takeMask() { String m = maskResult; maskResult = null; return m == null ? "" : m; }

        @JavascriptInterface public void addToWhatsApp(String id) {
            runOnUiThread(() -> MainActivity.this.addToWhatsApp(id));
        }
        @JavascriptInterface public void toast(String msg) {
            runOnUiThread(() -> Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show());
        }
    }
}
