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

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.util.List;

public class MainActivity extends Activity {
    private static final int REQ_PICK = 10, REQ_WHATSAPP = 20;
    private WebView web;
    private ValueCallback<Uri[]> fileCallback;
    private String sharedImage;   // data URL de imagem recebida por "Compartilhar"
    private boolean pageReady;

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
        s.setMediaPlaybackRequiresUserGesture(true);

        web.addJavascriptInterface(new Bridge(), "Android");
        web.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView v, String url) { pageReady = true; notifyShared(); }
        });
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView v, ValueCallback<Uri[]> cb, FileChooserParams p) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = cb;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("image/*");
                try { startActivityForResult(Intent.createChooser(i, "Escolher foto"), REQ_PICK); }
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
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            Bitmap bmp = BitmapFactory.decodeStream(in);
            if (bmp == null) return;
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
        } catch (Exception e) {
            Toast.makeText(this, "Não consegui abrir a imagem", Toast.LENGTH_SHORT).show();
        }
    }

    private void notifyShared() {
        if (pageReady && sharedImage != null) web.evaluateJavascript("window.onSharedImage && window.onSharedImage()", null);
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

    private static String ok(Object v) {
        try { return new JSONObject().put("ok", true).put("data", v == null ? JSONObject.NULL : v).toString(); }
        catch (Exception e) { return "{\"ok\":true}"; }
    }
    private static String fail(Exception e) {
        try { return new JSONObject().put("ok", false).put("error", String.valueOf(e.getMessage())).toString(); }
        catch (Exception x) { return "{\"ok\":false}"; }
    }

    /** Ponte JS -> Android. Tudo responde JSON {ok, data|error}. */
    class Bridge {
        @JavascriptInterface public String listPacks() {
            try {
                JSONArray a = new JSONArray();
                List<JSONObject> all = PackStore.all(MainActivity.this);
                for (JSONObject p : all) {
                    JSONObject o = new JSONObject();
                    o.put("id", p.optString("id"));
                    o.put("name", p.optString("name"));
                    o.put("publisher", p.optString("publisher"));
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
        @JavascriptInterface public String createPack(String name, String pub) {
            try { return ok(PackStore.create(MainActivity.this, name, pub)); } catch (Exception e) { return fail(e); }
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
        @JavascriptInterface public String deleteSticker(String id, String file) {
            try { PackStore.deleteSticker(MainActivity.this, id, file); return ok(null); } catch (Exception e) { return fail(e); }
        }
        @JavascriptInterface public String setTray(String id, String file) {
            try { PackStore.setTray(MainActivity.this, id, file); return ok(null); } catch (Exception e) { return fail(e); }
        }
        @JavascriptInterface public String takeSharedImage() {
            String s = sharedImage; sharedImage = null; return s == null ? "" : s;
        }
        @JavascriptInterface public void addToWhatsApp(String id) {
            runOnUiThread(() -> MainActivity.this.addToWhatsApp(id));
        }
        @JavascriptInterface public void toast(String msg) {
            runOnUiThread(() -> Toast.makeText(MainActivity.this, msg, Toast.LENGTH_SHORT).show());
        }
    }
}
