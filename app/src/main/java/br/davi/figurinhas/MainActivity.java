package br.davi.figurinhas;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.net.Uri;
import android.os.Bundle;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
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

import java.io.BufferedInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.FloatBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

public class MainActivity extends Activity {
    private static final int REQ_PICK = 10, REQ_WHATSAPP = 20, REQ_TREE = 40, REQ_BACKUP_EXPORT = 50, REQ_BACKUP_RESTORE = 60;
    private static final long MAX_SHARED_VIDEO = 200L * 1024 * 1024;
    private static final int MAX_IMPORT_FILE = 8 * 1024 * 1024;
    /** A página é servida por este endereço fictício (nada sai para a internet). */
    private static final String HOST = "app.local";
    private static final String WA_STICKERS = "primary:Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Stickers";

    private WebView web;
    private ValueCallback<Uri[]> fileCallback;
    private boolean pageReady;

    // Conteúdo recebido por "Compartilhar"
    private String sharedKind = "";      // "image" | "video" | "files" | ""
    private String sharedImage;          // data URL
    private String sharedVideoMime = "video/mp4";
    private File sharedVideoFile;
    private final List<Uri> sharedUris = new ArrayList<>();

    // Recorte automático
    private SubjectSegmenter segmenter;
    private String maskResult;

    // Backup
    private String pendingBackupAuthor = "";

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
        iniciarCorrecao();
    }

    /** Corrige, em segundo plano, figurinhas guardadas por versões anteriores (ver PackStore.migrate). */
    private void iniciarCorrecao() {
        new Thread(() -> {
            String aviso = "";
            try { aviso = PackStore.migrate(this); } catch (Exception ignored) { }
            if (!aviso.isEmpty()) prefs().edit().putString("avisoCorrecao", aviso).apply();
            runOnUiThread(() -> web.evaluateJavascript("window.onMigrated && window.onMigrated()", null));
        }).start();
    }

    /**
     * Serve a página (assets), os arquivos das figurinhas (https://app.local/f/<pacote>/<arquivo>)
     * e as miniaturas da pasta do WhatsApp (https://app.local/wa/<id do documento>).
     */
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
                if (f.exists()) return comCache(new WebResourceResponse(
                        f.getName().endsWith(".png") ? "image/png" : "image/webp", null, new FileInputStream(f)));
            }
            if (seg.size() == 2 && seg.get(0).equals("wa")) {
                Uri tree = waTree();
                if (tree != null) {
                    Uri doc = DocumentsContract.buildDocumentUriUsingTree(tree, seg.get(1));
                    InputStream in = getContentResolver().openInputStream(doc);
                    if (in != null) return comCache(new WebResourceResponse("image/webp", null, in));
                }
            }
        } catch (Exception ignored) { }
        return new WebResourceResponse("text/plain", "utf-8", 404, "Not found", new HashMap<>(), new ByteArrayInputStream(new byte[0]));
    }

    private static WebResourceResponse comCache(WebResourceResponse r) {
        Map<String, String> h = new HashMap<>();
        h.put("Cache-Control", "max-age=31536000");
        r.setResponseHeaders(h);
        return r;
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
        if (uri == null) return;
        if (type == null) type = getContentResolver().getType(uri);
        if (type != null && type.startsWith("video/")) handleSharedVideo(uri, type);
        else if ("image/webp".equals(type) || (type != null && type.contains("zip"))) {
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
        } else if (req == REQ_TREE) {
            Uri u = (res == RESULT_OK && data != null) ? data.getData() : null;
            if (u == null) { reply("tree", true, cancelado()); return; }
            try {
                getContentResolver().takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION);
                prefs().edit().putString("waTree", u.toString()).apply();
                reply("tree", true, null);
            } catch (Exception e) { reply("tree", false, "Não consegui guardar a permissão da pasta: " + e.getMessage()); }
        } else if (req == REQ_BACKUP_EXPORT) {
            Uri u = (res == RESULT_OK && data != null) ? data.getData() : null;
            if (u == null) { reply("backup_export", true, cancelado()); return; }
            exportarBackup(u);
        } else if (req == REQ_BACKUP_RESTORE) {
            Uri u = (res == RESULT_OK && data != null) ? data.getData() : null;
            if (u == null) { reply("backup_restore", true, cancelado()); return; }
            restaurarBackup(u);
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

    private SharedPreferences prefs() { return getSharedPreferences("cfg", MODE_PRIVATE); }

    /* ===================== Importar arquivos (usado pelo Compartilhar) ===================== */

    private byte[] lerUri(Uri u) throws Exception {
        try (InputStream in = getContentResolver().openInputStream(u)) {
            if (in == null) throw new Exception("sem acesso");
            return lerStream(in);
        }
    }

    private byte[] lerStream(InputStream in) throws Exception {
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

    private static class Resumo {
        int total, ok, animadas, invalidas, repetidas, falhas, convertidas;
        String ultimoErro = "";
        void conta(String r) {
            switch (r) {
                case "animada": animadas++; ok++; break;
                case "convertida": convertidas++; ok++; break;
                case "invalida": invalidas++; ok++; break;
                case "repetida": repetidas++; break;
                default: ok++;
            }
        }
        JSONObject json(String dest) throws Exception {
            return new JSONObject().put("dest", dest).put("total", total).put("importadas", ok).put("animadas", animadas)
                    .put("convertidas", convertidas).put("invalidas", invalidas).put("repetidas", repetidas).put("falhas", falhas).put("erro", ultimoErro);
        }
    }

    private void importarUris(List<Uri> us, String dest) {
        new Thread(() -> {
            Resumo r = new Resumo();
            r.total = us.size();
            for (int k = 0; k < us.size(); k++) {
                progress((k + 1) + " de " + us.size());
                try { importarUm(us.get(k), dest, r); }
                catch (Exception e) { r.falhas++; r.ultimoErro = String.valueOf(e.getMessage()); }
            }
            try { reply("import", true, r.json(dest)); } catch (Exception e) { reply("import", false, e.getMessage()); }
        }).start();
    }

    /** Importa um arquivo; se for .zip (exportação de conversa do WhatsApp), importa as figurinhas de dentro. */
    private void importarUm(Uri u, String dest, Resumo r) throws Exception {
        try (InputStream raw = getContentResolver().openInputStream(u)) {
            if (raw == null) throw new Exception("sem acesso");
            BufferedInputStream in = new BufferedInputStream(raw, 64 * 1024);
            in.mark(8);
            int a = in.read(), b = in.read();
            in.reset();
            if (a == 'P' && b == 'K') importarZip(in, dest, r);
            else r.conta(PackStore.importBytes(this, dest, lerStream(in)));
        }
    }

    private void importarZip(InputStream in, String dest, Resumo r) throws Exception {
        int vistas = 0;
        boolean ehBackup = false;
        try (ZipInputStream z = new ZipInputStream(in)) {
            ZipEntry e;
            while ((e = z.getNextEntry()) != null) {
                if (e.isDirectory()) continue;
                if ("backup.json".equals(e.getName())) { ehBackup = true; break; }
                if (!e.getName().toLowerCase().endsWith(".webp")) continue;
                vistas++;
                r.total++;
                progress("figurinha " + vistas + " do .zip");
                try { r.conta(PackStore.importBytes(this, dest, lerStream(z))); }
                catch (Exception ex) { r.falhas++; r.ultimoErro = String.valueOf(ex.getMessage()); }
            }
        }
        if (ehBackup) {
            r.falhas++;
            r.ultimoErro = "este arquivo é um backup do Figurinhas; use Backup > Restaurar backup na tela inicial";
        } else if (vistas == 0) {
            r.falhas++;
            r.ultimoErro = "não há figurinhas (.webp) dentro do .zip";
        }
    }

    /* ===================== Backup completo (SAF) ===================== */

    private String displayName(Uri u) {
        try (Cursor c = getContentResolver().query(u, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getString(0);
        } catch (Exception ignored) { }
        return "backup.zip";
    }

    private void escolherDestinoBackup(String defaultAuthor) {
        pendingBackupAuthor = defaultAuthor == null ? "" : defaultAuthor;
        String carimbo = new SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(new Date());
        Intent i = new Intent(Intent.ACTION_CREATE_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("application/zip");
        i.putExtra(Intent.EXTRA_TITLE, "figurinhas-backup-" + carimbo + ".zip");
        try { startActivityForResult(i, REQ_BACKUP_EXPORT); }
        catch (ActivityNotFoundException e) { reply("backup_export", false, "Não encontrei o seletor de arquivos"); }
    }

    private void escolherArquivoBackup() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{"application/zip", "application/x-zip-compressed", "application/octet-stream"});
        try { startActivityForResult(i, REQ_BACKUP_RESTORE); }
        catch (ActivityNotFoundException e) { reply("backup_restore", false, "Não encontrei o seletor de arquivos"); }
    }

    private void exportarBackup(Uri u) {
        String author = pendingBackupAuthor;
        pendingBackupAuthor = "";
        new Thread(() -> {
            try {
                OutputStream out = getContentResolver().openOutputStream(u);
                if (out == null) throw new Exception("Não consegui gravar no destino escolhido");
                JSONObject res;
                try {
                    res = PackStore.exportBackup(this, out, author, this::progress);
                } finally {
                    try { out.close(); } catch (Exception ignored) { }
                }
                long bytes = -1;
                try (Cursor c = getContentResolver().query(u, new String[]{OpenableColumns.SIZE}, null, null, null)) {
                    if (c != null && c.moveToFirst() && !c.isNull(0)) bytes = c.getLong(0);
                } catch (Exception ignored) { }
                res.put("bytes", bytes);
                res.put("fileName", displayName(u));
                reply("backup_export", true, res);
            } catch (Exception e) {
                reply("backup_export", false, "Falha ao exportar backup: " + e.getMessage());
            }
        }).start();
    }

    private void restaurarBackup(Uri u) {
        new Thread(() -> {
            try (InputStream in = getContentResolver().openInputStream(u)) {
                if (in == null) throw new Exception("Não consegui abrir o arquivo selecionado");
                JSONObject res = PackStore.restoreBackup(this, in, this::progress);
                res.put("fileName", displayName(u));
                reply("backup_restore", true, res);
            } catch (Exception e) {
                reply("backup_restore", false, "Falha ao restaurar backup: " + e.getMessage());
            }
        }).start();
    }

    /* ===================== Pasta de figurinhas do WhatsApp ===================== */

    /** Pasta autorizada (null se nunca foi autorizada ou se a permissão sumiu). */
    private Uri waTree() {
        String s = prefs().getString("waTree", null);
        if (s == null) return null;
        Uri u = Uri.parse(s);
        for (UriPermission p : getContentResolver().getPersistedUriPermissions())
            if (p.getUri().equals(u) && p.isReadPermission()) return u;
        return null;
    }

    private void escolherPasta() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            i.putExtra(DocumentsContract.EXTRA_INITIAL_URI,
                    DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", WA_STICKERS));
        } catch (Exception ignored) { }
        try { startActivityForResult(i, REQ_TREE); }
        catch (ActivityNotFoundException e) { reply("tree", false, "Não encontrei o seletor de pastas"); }
    }

    /** Registro das figurinhas da pasta que já foram importadas (nome|tamanho). */
    private File arqImportados() { return PackStore.importLogFile(this); }

    private synchronized Set<String> importados() {
        Set<String> s = new HashSet<>();
        try {
            File f = arqImportados();
            if (f.exists()) for (String l : new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).split("\n"))
                if (!l.isEmpty()) s.add(l);
        } catch (Exception ignored) { }
        return s;
    }

    private synchronized void marcarImportados(List<String> chaves) {
        if (chaves.isEmpty()) return;
        try (FileOutputStream o = new FileOutputStream(arqImportados(), true)) {
            for (String c : chaves) o.write((c + "\n").getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) { }
    }

    private void listarPasta() {
        new Thread(() -> {
            try {
                Uri tree = waTree();
                if (tree == null) throw new SecurityException();
                Set<String> imp = importados();
                List<JSONObject> l = new ArrayList<>();
                Map<String, Integer> exts = new HashMap<>();
                List<String> pastas = new ArrayList<>();
                int arquivos = 0;
                String[] cols = {
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        DocumentsContract.Document.COLUMN_LAST_MODIFIED,
                        DocumentsContract.Document.COLUMN_SIZE,
                        DocumentsContract.Document.COLUMN_MIME_TYPE};
                // varre a pasta e até 2 níveis de subpastas
                List<String[]> fila = new ArrayList<>();
                fila.add(new String[]{DocumentsContract.getTreeDocumentId(tree), "0", ""});
                for (int q = 0; q < fila.size() && q < 40; q++) {
                    String[] it = fila.get(q);
                    int nivel = Integer.parseInt(it[1]);
                    Uri filhos = DocumentsContract.buildChildDocumentsUriUsingTree(tree, it[0]);
                    try (Cursor c = getContentResolver().query(filhos, cols, null, null, null)) {
                        while (c != null && c.moveToNext()) {
                            String nome = c.getString(1);
                            if (nome == null) continue;
                            String mime = c.isNull(4) ? "" : c.getString(4);
                            if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                                String caminho = it[2].isEmpty() ? nome : it[2] + "/" + nome;
                                pastas.add(caminho);
                                if (nivel < 2) fila.add(new String[]{c.getString(0), String.valueOf(nivel + 1), caminho});
                                continue;
                            }
                            arquivos++;
                            int dot = nome.lastIndexOf('.');
                            String ext = dot > 0 ? nome.substring(dot + 1).toLowerCase() : (dot == 0 ? "(oculto)" : "(sem extensão)");
                            Integer antes = exts.get(ext);
                            exts.put(ext, antes == null ? 1 : antes + 1);
                            long sz = c.isNull(3) ? -1 : c.getLong(3);
                            // além de .webp, aceita .was, arquivos sem extensão e qualquer imagem; o conteúdo é conferido ao importar
                            boolean parece = ext.equals("webp") || ext.equals("was") || ext.equals("(sem extensão)") || mime.startsWith("image/");
                            if (!parece || sz == 0) continue;
                            JSONObject o = new JSONObject();
                            o.put("id", c.getString(0));
                            o.put("n", nome);
                            o.put("s", sz);
                            o.put("t", c.isNull(2) ? 0 : c.getLong(2));
                            o.put("imp", imp.contains(nome + "|" + sz));
                            l.add(o);
                        }
                    }
                }
                l.sort((a, b) -> Long.compare(b.optLong("t"), a.optLong("t")));
                JSONArray itens = new JSONArray();
                for (JSONObject o : l) itens.put(o);
                JSONObject extJson = new JSONObject();
                for (Map.Entry<String, Integer> e : exts.entrySet()) extJson.put(e.getKey(), e.getValue());
                JSONObject diag = new JSONObject().put("arquivos", arquivos).put("listadas", l.size())
                        .put("pastas", new JSONArray(pastas)).put("ext", extJson);
                reply("walist", true, new JSONObject().put("itens", itens).put("diag", diag));
            } catch (SecurityException e) {
                prefs().edit().remove("waTree").apply();
                reply("walist", false, "SEM_ACESSO");
            } catch (Exception e) { reply("walist", false, "Não consegui ler a pasta: " + e.getMessage()); }
        }).start();
    }

    private void importarDaPasta(JSONArray itens) {
        new Thread(() -> {
            Resumo r = new Resumo();
            r.total = itens.length();
            JSONArray marcados = new JSONArray();
            List<String> chaves = new ArrayList<>();
            try {
                Uri tree = waTree();
                if (tree == null) throw new Exception("O acesso à pasta expirou. Abra a pasta de novo para permitir.");
                for (int k = 0; k < itens.length(); k++) {
                    JSONObject it = itens.getJSONObject(k);
                    progress((k + 1) + " de " + itens.length());
                    try {
                        Uri doc = DocumentsContract.buildDocumentUriUsingTree(tree, it.getString("id"));
                        r.conta(PackStore.importBytes(this, PackStore.LOOSE, lerUri(doc)));
                        chaves.add(it.optString("n") + "|" + it.optLong("s"));
                        marcados.put(it.getString("id"));
                    } catch (Exception e) { r.falhas++; r.ultimoErro = String.valueOf(e.getMessage()); }
                }
                marcarImportados(chaves);
                reply("import", true, r.json(PackStore.LOOSE).put("marcados", marcados));
            } catch (Exception e) {
                marcarImportados(chaves);
                reply("import", false, e.getMessage());
            }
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
                    .addOnFailureListener(e -> segment(bmp));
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
        @JavascriptInterface public String checkPack(String id) {
            try { return ok(PackStore.validatePack(MainActivity.this, id)); } catch (Exception e) { return fail(e); }
        }
        @JavascriptInterface public String replaceAnimated(String id, String file, String webpB64) {
            try {
                String b64 = webpB64;
                int i = b64.indexOf(',');
                if (b64.startsWith("data:") && i > 0) b64 = b64.substring(i + 1);
                return ok(PackStore.replaceAnimated(MainActivity.this, id, file, Base64.decode(b64, Base64.DEFAULT)));
            } catch (Exception e) { return fail(e); }
        }
        @JavascriptInterface public String takeMigrationReport() {
            String t = prefs().getString("avisoCorrecao", "");
            if (!t.isEmpty()) prefs().edit().remove("avisoCorrecao").apply();
            return t;
        }
        @JavascriptInterface public String setTray(String id, String file) {
            try { PackStore.setTray(MainActivity.this, id, file); return ok(null); } catch (Exception e) { return fail(e); }
        }

        // ----- importação do Compartilhar (assíncrona: responde em window.onNative) -----
        @JavascriptInterface public void importShared() {
            List<Uri> us = new ArrayList<>(sharedUris);
            sharedUris.clear();
            sharedKind = "";
            if (us.isEmpty()) { reply("import", true, cancelado()); return; }
            importarUris(us, PackStore.LOOSE);
        }

        // ----- backup completo -----
        @JavascriptInterface public void exportBackup(String defaultAuthor) {
            runOnUiThread(() -> MainActivity.this.escolherDestinoBackup(defaultAuthor));
        }
        @JavascriptInterface public void restoreBackup() {
            runOnUiThread(MainActivity.this::escolherArquivoBackup);
        }

        // ----- pasta do WhatsApp -----
        @JavascriptInterface public String waFolderState() { return waTree() != null ? "ok" : "none"; }
        @JavascriptInterface public void pickWaFolder() { runOnUiThread(MainActivity.this::escolherPasta); }
        @JavascriptInterface public void listWaFolder() { listarPasta(); }
        @JavascriptInterface public void importWa(String itensJson) {
            try { importarDaPasta(new JSONArray(itensJson)); }
            catch (Exception e) { reply("import", false, e.getMessage()); }
        }

        // ----- compartilhado -----
        @JavascriptInterface public String sharedKind() { return sharedKind; }
        @JavascriptInterface public int sharedCount() { return sharedUris.size(); }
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

