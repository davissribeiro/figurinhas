package br.davi.figurinhas;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.util.Base64;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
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

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.FloatBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class MainActivity extends Activity {
    private static final int REQ_PICK = 10, REQ_WHATSAPP = 20, REQ_IMPORT = 30;
    private static final long MAX_SHARED_VIDEO = 200L * 1024 * 1024;
    private static final int MAX_IMPORT_FILE = 8 * 1024 * 1024;
    /** A página é servida por este endereço fictício (nada sai para a internet). */
    private static final String HOST = "app.local";

    private WebView web;
    private ValueCallback<Uri[]> fileCallback;
    private boolean pageReady;

    // Conteúdo recebido por "Compartilhar"
    private String sharedKind = "";      // "image" | "video" | "files" | "link" | ""
    private String sharedImage;          // data URL
    private String sharedVideoMime = "video/mp4";
    private File sharedVideoFile;
    private final List<Uri> sharedUris = new ArrayList<>();
    private String sharedText = "";

    // Importação
    private String importDest = PackStore.LOOSE;

    // Recorte automático
    private SubjectSegmenter segmenter;
    private String maskResult;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(Color.parseColor("#075E54"));
        PackStore.ensureLoose(this);
        web = new WebView(this);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);

        web.addJavascriptInterface(new Bridge(), "Android");
        web.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView v, String url) { pageReady = true; notifyShared(); }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView v, WebResourceRequest r) {
                return servir(r.getUrl());
            }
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
        web.loadUrl("https://" + HOST + "/index.html");
    }

    /** Serve a página (assets) e os arquivos das figurinhas: https://app.local/f/<pacote>/<arquivo> */
    private WebResourceResponse servir(Uri u) {
        if (u == null || !HOST.equals(u.getHost())) return null;
        try {
            String path = u.getPath() == null ? "/" : u.getPath();
            if (path.equals("/") || path.equals("/index.html")) {
                WebResourceResponse r = new WebResourceResponse("text/html", "utf-8", getAssets().open("index.html"));
                Map<String, String> h = new HashMap<>();
                h.put("Cache-Control", "no-store");
                r.setResponseHeaders(h);
                return r;
            }
            List<String> seg = u.getPathSegments();
            if (seg.size() == 3 && seg.get(0).equals("f")) {
                File f = PackStore.file(this, seg.get(1), seg.get(2));
                if (f.exists()) {
                    WebResourceResponse r = new WebResourceResponse(
                            f.getName().endsWith(".png") ? "image/png" : "image/webp", null, new FileInputStream(f));
                    Map<String, String> h = new HashMap<>();
                    h.put("Cache-Control", "max-age=31536000");
                    r.setResponseHeaders(h);
                    return r;
                }
            }
        } catch (Exception ignored) { }
        return new WebResourceResponse("text/plain", "utf-8", 404, "Not found", new HashMap<>(), new ByteArrayInputStream(new byte[0]));
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleShare(intent);
        notifyShared();
    }

    /* ===================== Compartilhar ===================== */

    @SuppressWarnings("deprecation")
    private void handleShare(Intent i) {
        if (i == null) return;
        String act = i.getAction();
        if (Intent.ACTION_SEND_MULTIPLE.equals(act)) {
            ArrayList<Uri> us = i.getParcelableArrayListExtra(Intent.EXTRA_STREAM);
            if (us == null || us.isEmpty()) return;
            sharedUris.clear();
            sharedUris.addAll(us);
            sharedKind = "files";
            return;
        }
        if (!Intent.ACTION_SEND.equals(act)) return;
        String type = i.getType();
        Uri uri = i.getParcelableExtra(Intent.EXTRA_STREAM);
        if (uri == null) {
            String txt = i.getStringExtra(Intent.EXTRA_TEXT);
            if (txt != null && txt.toLowerCase().contains("sticker.ly")) { sharedText = txt; sharedKind = "link"; }
            else if (txt != null) Toast.makeText(this, "Só links do Sticker.ly podem ser importados", Toast.LENGTH_LONG).show();
            return;
        }
        if (type == null) type = getContentResolver().getType(uri);
        if (type != null && type.startsWith("video/")) handleSharedVideo(uri, type);
        else if ("image/webp".equals(type)) { // figurinha pronta: vai direto para as soltas
            sharedUris.clear();
            sharedUris.add(uri);
            sharedKind = "files";
        } else handleSharedImage(uri);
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

    /* ===================== Resultados de outras telas ===================== */

    @Override
    protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_PICK) {
            if (fileCallback != null) {
                Uri u = (res == RESULT_OK && data != null) ? data.getData() : null;
                fileCallback.onReceiveValue(u == null ? null : new Uri[]{u});
                fileCallback = null;
            }
        } else if (req == REQ_IMPORT) {
            List<Uri> us = new ArrayList<>();
            if (res == RESULT_OK && data != null) {
                ClipData cd = data.getClipData();
                if (cd != null) for (int k = 0; k < cd.getItemCount(); k++) us.add(cd.getItemAt(k).getUri());
                else if (data.getData() != null) us.add(data.getData());
            }
            if (us.isEmpty()) { reply("import", true, cancelado()); return; }
            importarUris(us, importDest);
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
        if (p == null || PackStore.isLoose(p)) return;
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

    /* ===================== Respostas assíncronas para o JS ===================== */

    private void reply(String op, boolean ok, Object dataOrError) {
        try {
            JSONObject r = new JSONObject().put("op", op).put("ok", ok);
            if (ok) r.put("data", dataOrError == null ? JSONObject.NULL : dataOrError);
            else r.put("error", String.valueOf(dataOrError));
            String js = "window.onNative && window.onNative(" + JSONObject.quote(r.toString()) + ")";
            runOnUiThread(() -> web.evaluateJavascript(js, null));
        } catch (Exception ignored) { }
    }

    private void progress(String txt) {
        String js = "window.onProgress && window.onProgress(" + JSONObject.quote(txt) + ")";
        runOnUiThread(() -> web.evaluateJavascript(js, null));
    }

    private JSONObject cancelado() {
        try { return new JSONObject().put("cancel", true); } catch (Exception e) { return new JSONObject(); }
    }

    /* ===================== Importar arquivos (.webp etc.) ===================== */

    private void escolherArquivosImport(String dest) {
        importDest = dest == null || dest.isEmpty() ? PackStore.LOOSE : dest;
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("image/*");
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        try { // tenta abrir direto na pasta de figurinhas do WhatsApp
            i.putExtra(DocumentsContract.EXTRA_INITIAL_URI, DocumentsContract.buildDocumentUri(
                    "com.android.externalstorage.documents",
                    "primary:Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Stickers"));
        } catch (Exception ignored) { }
        try { startActivityForResult(i, REQ_IMPORT); }
        catch (ActivityNotFoundException e) { reply("import", false, "Não encontrei o seletor de arquivos"); }
    }

    private byte[] lerUri(Uri u) throws Exception {
        try (InputStream in = getContentResolver().openInputStream(u)) {
            if (in == null) throw new Exception("sem acesso");
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[64 * 1024];
            int n, total = 0;
            while ((n = in.read(buf)) > 0) {
                total += n;
                if (total > MAX_IMPORT_FILE) throw new Exception("arquivo grande demais");
                bo.write(buf, 0, n);
            }
            return bo.toByteArray();
        }
    }

    private static class Resumo {
        int total, ok, animadas, invalidas, repetidas, falhas;
        String ultimoErro = "";
        void conta(String r) {
            switch (r) {
                case "animada": animadas++; ok++; break;
                case "invalida": invalidas++; ok++; break;
                case "repetida": repetidas++; break;
                default: ok++;
            }
        }
        JSONObject json(String dest) throws Exception {
            return new JSONObject().put("dest", dest).put("total", total).put("importadas", ok).put("animadas", animadas)
                    .put("invalidas", invalidas).put("repetidas", repetidas).put("falhas", falhas).put("erro", ultimoErro);
        }
    }

    private void importarUris(List<Uri> us, String dest) {
        new Thread(() -> {
            Resumo r = new Resumo();
            r.total = us.size();
            for (int k = 0; k < us.size(); k++) {
                progress((k + 1) + " de " + us.size());
                try { r.conta(PackStore.importBytes(this, dest, lerUri(us.get(k)))); }
                catch (Exception e) { r.falhas++; r.ultimoErro = String.valueOf(e.getMessage()); }
            }
            try { reply("import", true, r.json(dest)); } catch (Exception e) { reply("import", false, e.getMessage()); }
        }).start();
    }

    /* ===================== Importar do Sticker.ly ===================== */

    private static final String UA = "androidapp.stickerly/3.17.0 (SM-A536E; U; Android 34; pt-BR; br;)";

    private static String idDoLink(String link) {
        if (link == null) return null;
        String s = link.trim();
        Matcher m = Pattern.compile("sticker\\.ly/s/([A-Za-z0-9]+)", Pattern.CASE_INSENSITIVE).matcher(s);
        if (m.find()) return m.group(1).toUpperCase();
        if (s.matches("[A-Za-z0-9]{4,12}")) return s.toUpperCase();
        return null;
    }

    private static byte[] httpGet(String url, int max) throws Exception {
        String atual = url;
        for (int salto = 0; salto < 5; salto++) {
            HttpURLConnection c = (HttpURLConnection) new URL(atual).openConnection();
            c.setInstanceFollowRedirects(false);
            c.setConnectTimeout(15000);
            c.setReadTimeout(20000);
            c.setRequestProperty("User-Agent", UA);
            int code = c.getResponseCode();
            if (code >= 300 && code < 400 && c.getHeaderField("Location") != null) {
                atual = new URL(new URL(atual), c.getHeaderField("Location")).toString();
                c.disconnect();
                continue;
            }
            if (code != 200) { c.disconnect(); throw new Exception("HTTP " + code); }
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                byte[] buf = new byte[64 * 1024];
                int n, total = 0;
                while ((n = in.read(buf)) > 0) {
                    total += n;
                    if (total > max) throw new Exception("resposta grande demais");
                    bo.write(buf, 0, n);
                }
                return bo.toByteArray();
            } finally { c.disconnect(); }
        }
        throw new Exception("redirecionamentos demais");
    }

    private static JSONObject buscarPacoteStickerly(String id) throws Exception {
        String[] urls = {
                "https://api.sticker.ly/v3.1/stickerPack/" + id,
                "https://api.sticker.ly/v4/stickerPack/" + id + "?needRelation=true",
                "http://api.sticker.ly/v3.1/stickerPack/" + id,
        };
        String erro = "";
        for (String u : urls) {
            try {
                JSONObject j = new JSONObject(new String(httpGet(u, 2 * 1024 * 1024), StandardCharsets.UTF_8));
                JSONObject r = j.optJSONObject("result");
                if (r != null && r.optJSONArray("stickers") != null && r.optJSONArray("stickers").length() > 0) return r;
                erro = "pacote não encontrado";
            } catch (Exception e) { erro = e.getMessage(); }
        }
        throw new Exception("Não consegui ler o pacote no Sticker.ly (" + erro + ")");
    }

    private void importarStickerly(String link, String modo) {
        new Thread(() -> {
            try {
                String id = idDoLink(link);
                if (id == null) throw new Exception("Link inválido. Use o link de compartilhar do pacote (sticker.ly/s/…)");
                progress("Procurando o pacote…");
                JSONObject res = buscarPacoteStickerly(id);
                String nome = res.optString("name", "Sticker.ly");
                String autor = res.optString("authorName", "Sticker.ly");
                String prefixo = res.optString("resourceUrlPrefix", "");
                JSONArray st = res.getJSONArray("stickers");

                // baixa tudo
                List<byte[]> arquivos = new ArrayList<>();
                int falhas = 0;
                for (int k = 0; k < st.length(); k++) {
                    progress("Baixando " + (k + 1) + " de " + st.length());
                    Object o = st.get(k);
                    String fn = o instanceof JSONObject ? ((JSONObject) o).optString("fileName") : String.valueOf(o);
                    try {
                        String url = fn.startsWith("http") ? fn : prefixo + fn;
                        arquivos.add(httpGet(url, MAX_IMPORT_FILE));
                    } catch (Exception e) { falhas++; }
                }
                if (arquivos.isEmpty()) throw new Exception("Não consegui baixar as figurinhas");

                Resumo r = new Resumo();
                r.total = st.length();
                r.falhas = falhas;
                String destino = PackStore.LOOSE;
                int paraSoltas = 0;

                if ("pacote".equals(modo)) {
                    // o pacote fica com o tipo da maioria; o que não couber vai para as soltas
                    int anim = 0;
                    for (byte[] b : arquivos) { PackStore.WebpInfo i = PackStore.inspect(b); if (i != null && i.animated) anim++; }
                    boolean animado = anim * 2 > arquivos.size();
                    destino = PackStore.create(this, nome, autor, animado);
                    for (int k = 0; k < arquivos.size(); k++) {
                        progress("Salvando " + (k + 1) + " de " + arquivos.size());
                        try { r.conta(PackStore.importBytes(this, destino, arquivos.get(k))); }
                        catch (Exception e) {
                            try { r.conta(PackStore.importBytes(this, PackStore.LOOSE, arquivos.get(k))); paraSoltas++; }
                            catch (Exception e2) { r.falhas++; r.ultimoErro = String.valueOf(e2.getMessage()); }
                        }
                    }
                } else {
                    for (int k = 0; k < arquivos.size(); k++) {
                        progress("Salvando " + (k + 1) + " de " + arquivos.size());
                        try { r.conta(PackStore.importBytes(this, PackStore.LOOSE, arquivos.get(k))); }
                        catch (Exception e) { r.falhas++; r.ultimoErro = String.valueOf(e.getMessage()); }
                    }
                }
                reply("stickerly", true, r.json(destino).put("nome", nome).put("paraSoltas", paraSoltas));
            } catch (Exception e) { reply("stickerly", false, e.getMessage()); }
        }).start();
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
    private String url(String id, String file, int v) {
        return "/f/" + id + "/" + file + (v > 0 ? "?v=" + v : "");
    }

    /** Respostas síncronas: JSON {ok, data|error}. Operações longas respondem por window.onNative. */
    class Bridge {
        @JavascriptInterface public String listPacks() {
            try {
                JSONArray a = new JSONArray();
                for (JSONObject p : PackStore.all(MainActivity.this, true)) {
                    String id = p.optString("id");
                    JSONObject o = new JSONObject();
                    o.put("id", id);
                    o.put("name", p.optString("name"));
                    o.put("publisher", p.optString("publisher"));
                    o.put("animated", p.optBoolean("animated"));
                    o.put("loose", PackStore.isLoose(p));
                    o.put("count", p.optJSONArray("stickers").length());
                    boolean temIcone = PackStore.file(MainActivity.this, id, PackStore.TRAY).exists();
                    o.put("tray", temIcone ? url(id, PackStore.TRAY, p.optInt("version", 1)) : "");
                    a.put(o);
                }
                return ok(a);
            } catch (Exception e) { return fail(e); }
        }
        @JavascriptInterface public String getPack(String id) {
            try {
                JSONObject p = PackStore.read(MainActivity.this, id);
                if (p == null) throw new Exception("Pacote não encontrado");
                p.put("loose", PackStore.isLoose(p));
                JSONArray st = p.getJSONArray("stickers");
                for (int i = 0; i < st.length(); i++) {
                    JSONObject s = st.getJSONObject(i);
                    s.put("animated", PackStore.stickerAnimated(p, s));
                    s.put("src", url(id, s.optString("file"), 0));
                    s.remove("hash");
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
            try { PackStore.delete(MainActivity.this, id); return ok(null); } catch (Exception e) { return fail(e); }
        }
        @JavascriptInterface public String addSticker(String id, String png, String emoji) {
            try { return ok(PackStore.addSticker(MainActivity.this, id, png, emoji)); } catch (Exception e) { return fail(e); }
        }
        @JavascriptInterface public String addAnimated(String id, String webp, String emoji) {
            try { return ok(PackStore.addAnimated(MainActivity.this, id, webp, emoji)); } catch (Exception e) { return fail(e); }
        }
        @JavascriptInterface public String deleteStickers(String id, String filesJson) {
            try { return ok(PackStore.deleteStickers(MainActivity.this, id, new JSONArray(filesJson))); } catch (Exception e) { return fail(e); }
        }
        @JavascriptInterface public String moveStickers(String from, String to, String filesJson, String copy) {
            try { return ok(PackStore.move(MainActivity.this, from, to, new JSONArray(filesJson), "1".equals(copy))); }
            catch (Exception e) { return fail(e); }
        }
        @JavascriptInterface public String setTray(String id, String file) {
            try { PackStore.setTray(MainActivity.this, id, file); return ok(null); } catch (Exception e) { return fail(e); }
        }

        // ----- importação (assíncrona: responde em window.onNative) -----
        @JavascriptInterface public void importFiles(String dest) {
            runOnUiThread(() -> escolherArquivosImport(dest));
        }
        @JavascriptInterface public void importShared() {
            List<Uri> us = new ArrayList<>(sharedUris);
            sharedUris.clear();
            sharedKind = "";
            if (us.isEmpty()) { reply("import", true, cancelado()); return; }
            importarUris(us, PackStore.LOOSE);
        }
        @JavascriptInterface public void importStickerly(String link, String modo) { importarStickerly(link, modo); }

        // ----- compartilhado -----
        @JavascriptInterface public String sharedKind() { return sharedKind; }
        @JavascriptInterface public int sharedCount() { return sharedUris.size(); }
        @JavascriptInterface public String takeSharedText() { String t = sharedText; sharedText = ""; sharedKind = ""; return t; }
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
            sharedText = "";
            sharedUris.clear();
            if (sharedVideoFile != null) { sharedVideoFile.delete(); sharedVideoFile = null; }
        }

        // ----- recorte automático -----
        @JavascriptInterface public void removeBackground(String dataUrl) { MainActivity.this.removeBackground(dataUrl); }
        @JavascriptInterface public String takeMask() { String m = maskResult; maskResult = null; return m == null ? "" : m; }

        @JavascriptInterface public void addToWhatsApp(String id) {
            runOnUiThread(() -> MainActivity.this.addToWhatsApp(id));
        }
        @JavascriptInterface public void toast(String msg) {
            runOnUiThread(() -> Toast.makeText(MainActivity.this, msg, Toast.LENGTH_LONG).show());
        }
    }
}
