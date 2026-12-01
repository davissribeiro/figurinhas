package br.davi.figurinhas;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Build;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/** Guarda os pacotes em files/packs/<id>/ (pack.json + .webp + tray.png). */
public class PackStore {
    public static final String TRAY = "tray.png";
    public static final int MAX_STICKERS = 30;
    private static final int MAX_STICKER_BYTES = 100 * 1024;
    private static final int MAX_ANIMATED_BYTES = 500 * 1024;
    private static final int MAX_TRAY_BYTES = 50 * 1024;

    public static File root(Context c) {
        File f = new File(c.getFilesDir(), "packs");
        if (!f.exists()) f.mkdirs();
        return f;
    }

    public static File dir(Context c, String id) { return new File(root(c), safe(id)); }

    private static String safe(String id) {
        return id == null ? "" : id.replaceAll("[^A-Za-z0-9_.-]", "");
    }

    public static synchronized JSONObject read(Context c, String id) {
        try {
            File f = new File(dir(c, id), "pack.json");
            if (!f.exists()) return null;
            return new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
        } catch (Exception e) { return null; }
    }

    private static void write(Context c, String id, JSONObject p) throws Exception {
        File d = dir(c, id);
        d.mkdirs();
        File tmp = new File(d, "pack.json.tmp");
        try (FileOutputStream o = new FileOutputStream(tmp)) { o.write(p.toString().getBytes(StandardCharsets.UTF_8)); }
        tmp.renameTo(new File(d, "pack.json"));
    }

    public static synchronized List<JSONObject> all(Context c) {
        List<JSONObject> out = new ArrayList<>();
        File[] ds = root(c).listFiles();
        if (ds == null) return out;
        for (File d : ds) {
            JSONObject p = read(c, d.getName());
            if (p != null) out.add(p);
        }
        out.sort((a, b) -> Long.compare(b.optLong("created"), a.optLong("created")));
        return out;
    }

    public static synchronized String create(Context c, String name, String publisher, boolean animated) throws Exception {
        long now = System.currentTimeMillis();
        String id = "pack_" + now;
        JSONObject p = new JSONObject();
        p.put("id", id);
        p.put("name", clip(name, 128, "Meu pacote"));
        p.put("publisher", clip(publisher, 128, "Eu"));
        p.put("created", now);
        p.put("version", 1);
        p.put("animated", animated);
        p.put("stickers", new JSONArray());
        write(c, id, p);
        return id;
    }

    public static synchronized void rename(Context c, String id, String name, String publisher) throws Exception {
        JSONObject p = read(c, id);
        if (p == null) return;
        p.put("name", clip(name, 128, p.optString("name")));
        p.put("publisher", clip(publisher, 128, p.optString("publisher")));
        bump(p);
        write(c, id, p);
    }

    public static synchronized void delete(Context c, String id) {
        File d = dir(c, id);
        File[] fs = d.listFiles();
        if (fs != null) for (File f : fs) f.delete();
        d.delete();
    }

    private static JSONObject packForAdd(Context c, String id, boolean animated) throws Exception {
        JSONObject p = read(c, id);
        if (p == null) throw new Exception("Pacote não encontrado");
        if (p.optBoolean("animated") != animated)
            throw new Exception(animated ? "Este pacote é de figurinhas paradas" : "Este pacote é de figurinhas animadas");
        if (p.getJSONArray("stickers").length() >= MAX_STICKERS)
            throw new Exception("O pacote já tem 30 figurinhas (limite do WhatsApp)");
        return p;
    }

    /** Figurinha parada: recebe PNG 512x512 em base64 e converte para WebP <= 100 KB. */
    public static synchronized String addSticker(Context c, String id, String pngBase64, String emoji) throws Exception {
        JSONObject p = packForAdd(c, id, false);
        byte[] raw = Base64.decode(stripPrefix(pngBase64), Base64.DEFAULT);
        Bitmap bmp = BitmapFactory.decodeByteArray(raw, 0, raw.length);
        if (bmp == null) throw new Exception("Imagem inválida");
        if (bmp.getWidth() != 512 || bmp.getHeight() != 512) bmp = Bitmap.createScaledBitmap(bmp, 512, 512, true);
        byte[] webp = toWebp(bmp, MAX_STICKER_BYTES);
        return save(c, id, p, webp, bmp, emoji);
    }

    /** Figurinha animada: recebe o WebP animado pronto (montado no editor) + PNG do 1º quadro para o ícone. */
    public static synchronized String addAnimated(Context c, String id, String webpBase64, String trayPngBase64, String emoji) throws Exception {
        JSONObject p = packForAdd(c, id, true);
        byte[] webp = Base64.decode(stripPrefix(webpBase64), Base64.DEFAULT);
        if (webp.length < 16 || webp[0] != 'R' || webp[1] != 'I' || webp[2] != 'F' || webp[3] != 'F'
                || webp[8] != 'W' || webp[9] != 'E' || webp[10] != 'B' || webp[11] != 'P')
            throw new Exception("Arquivo animado inválido");
        if (webp.length > MAX_ANIMATED_BYTES) throw new Exception("Figurinha animada passou de 500 KB");
        byte[] raw = Base64.decode(stripPrefix(trayPngBase64), Base64.DEFAULT);
        Bitmap first = BitmapFactory.decodeByteArray(raw, 0, raw.length);
        return save(c, id, p, webp, first, emoji);
    }

    private static String save(Context c, String id, JSONObject p, byte[] webp, Bitmap first, String emoji) throws Exception {
        JSONArray st = p.getJSONArray("stickers");
        String file = "s" + System.currentTimeMillis() + ".webp";
        try (FileOutputStream o = new FileOutputStream(new File(dir(c, id), file))) { o.write(webp); }
        JSONObject s = new JSONObject();
        s.put("file", file);
        s.put("emoji", clip(emoji, 32, "😀"));
        st.put(s);
        if (st.length() == 1 && first != null) makeTray(c, id, first);
        bump(p);
        write(c, id, p);
        return file;
    }

    public static synchronized void deleteSticker(Context c, String id, String file) throws Exception {
        JSONObject p = read(c, id);
        if (p == null) return;
        JSONArray st = p.getJSONArray("stickers");
        JSONArray nw = new JSONArray();
        for (int i = 0; i < st.length(); i++) {
            JSONObject s = st.getJSONObject(i);
            if (s.optString("file").equals(file)) new File(dir(c, id), safe(file)).delete();
            else nw.put(s);
        }
        p.put("stickers", nw);
        if (nw.length() > 0) setTrayFrom(c, id, nw.getJSONObject(0).optString("file"));
        bump(p);
        write(c, id, p);
    }

    public static synchronized void setTray(Context c, String id, String file) throws Exception {
        JSONObject p = read(c, id);
        if (p == null) return;
        setTrayFrom(c, id, file);
        bump(p);
        write(c, id, p);
    }

    private static void setTrayFrom(Context c, String id, String file) throws Exception {
        // Em WebP animado, o BitmapFactory devolve o 1º quadro
        Bitmap b = BitmapFactory.decodeFile(new File(dir(c, id), safe(file)).getAbsolutePath());
        if (b != null) makeTray(c, id, b);
    }

    private static void makeTray(Context c, String id, Bitmap src) throws Exception {
        Bitmap t = Bitmap.createScaledBitmap(src, 96, 96, true);
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        t.compress(Bitmap.CompressFormat.PNG, 100, bo);
        byte[] data = bo.toByteArray();
        if (data.length > MAX_TRAY_BYTES) {
            bo.reset();
            Bitmap.createScaledBitmap(src, 72, 72, true).compress(Bitmap.CompressFormat.PNG, 100, bo);
            data = bo.toByteArray();
        }
        try (FileOutputStream o = new FileOutputStream(new File(dir(c, id), TRAY))) { o.write(data); }
    }

    @SuppressWarnings("deprecation")
    private static byte[] toWebp(Bitmap bmp, int max) {
        Bitmap.CompressFormat fmt = Build.VERSION.SDK_INT >= 30 ? Bitmap.CompressFormat.WEBP_LOSSY : Bitmap.CompressFormat.WEBP;
        ByteArrayOutputStream bo = new ByteArrayOutputStream();
        byte[] data = null;
        for (int q = 92; q >= 5; q -= (q > 40 ? 8 : 5)) {
            bo.reset();
            bmp.compress(fmt, q, bo);
            data = bo.toByteArray();
            if (data.length <= max) return data;
        }
        return data;
    }

    public static String fileBase64(Context c, String id, String file) {
        try {
            byte[] b = Files.readAllBytes(new File(dir(c, id), safe(file)).toPath());
            String mime = file.endsWith(".png") ? "image/png" : "image/webp";
            return "data:" + mime + ";base64," + Base64.encodeToString(b, Base64.NO_WRAP);
        } catch (Exception e) { return ""; }
    }

    private static void bump(JSONObject p) throws Exception { p.put("version", p.optInt("version", 1) + 1); }

    private static String stripPrefix(String s) {
        int i = s.indexOf(",");
        return (s.startsWith("data:") && i > 0) ? s.substring(i + 1) : s;
    }

    private static String clip(String s, int n, String def) {
        if (s == null || s.trim().isEmpty()) return def;
        s = s.trim();
        return s.length() > n ? s.substring(0, n) : s;
    }
}
