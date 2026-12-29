package br.davi.figurinhas;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Build;
import android.util.Base64;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

/**
 * Guarda os pacotes em files/packs/<id>/ (pack.json + .webp + tray.png).
 * O pacote especial "soltas" é uma pasta de gerenciamento: sem limite, aceita
 * paradas e animadas misturadas e nunca é enviado ao WhatsApp.
 */
public class PackStore {
    public static final String TRAY = "tray.png";
    public static final String LOOSE = "soltas";
    public static final int MAX_STICKERS = 30;
    private static final int MAX_TRAY = 50 * 1024;
    /** Versão da correção das figurinhas já guardadas (ver migrate). */
    private static final int MIG = 6;
    private static int seq = 0;

    /* ===================== básico ===================== */

    public static File root(Context c) {
        File f = new File(c.getFilesDir(), "packs");
        if (!f.exists()) f.mkdirs();
        return f;
    }

    public static File dir(Context c, String id) { return new File(root(c), safe(id)); }

    public static File file(Context c, String id, String name) { return new File(dir(c, id), safe(name)); }

    private static String safe(String id) {
        return id == null ? "" : id.replaceAll("[^A-Za-z0-9_.-]", "").replace("..", "");
    }

    public static boolean isLoose(JSONObject p) { return p != null && LOOSE.equals(p.optString("id")); }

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
        if (!tmp.renameTo(new File(d, "pack.json"))) throw new Exception("Falha ao gravar o pacote");
    }

    public static synchronized void ensureLoose(Context c) {
        if (read(c, LOOSE) != null) return;
        try {
            JSONObject p = new JSONObject();
            p.put("id", LOOSE);
            p.put("name", "Figurinhas soltas");
            p.put("publisher", "");
            p.put("created", 0);
            p.put("version", 1);
            p.put("loose", true);
            p.put("mig", MIG);
            p.put("stickers", new JSONArray());
            write(c, LOOSE, p);
        } catch (Exception ignored) { }
    }

    /** Pacotes normais (e, se pedido, a pasta de soltas), do mais novo para o mais antigo. */
    public static synchronized List<JSONObject> all(Context c, boolean includeLoose) {
        ensureLoose(c);
        List<JSONObject> out = new ArrayList<>();
        File[] ds = root(c).listFiles();
        if (ds == null) return out;
        for (File d : ds) {
            JSONObject p = read(c, d.getName());
            if (p == null) continue;
            if (isLoose(p) && !includeLoose) continue;
            out.add(p);
        }
        out.sort((a, b) -> Long.compare(b.optLong("created"), a.optLong("created")));
        return out;
    }

    public static boolean stickerAnimated(JSONObject p, JSONObject s) {
        return s.has("animated") ? s.optBoolean("animated") : p.optBoolean("animated");
    }

    private static String newFileName(File dir) {
        String n;
        do { n = "s" + System.currentTimeMillis() + "_" + (++seq) + ".webp"; } while (new File(dir, n).exists());
        return n;
    }

    /* ===================== pacotes ===================== */

    public static synchronized String create(Context c, String name, String publisher, boolean animated) throws Exception {
        long now = System.currentTimeMillis();
        String id = "pack_" + now;
        while (dir(c, id).exists()) id = "pack_" + (++now);
        JSONObject p = new JSONObject();
        p.put("id", id);
        p.put("name", clip(name, 128, "Meu pacote"));
        p.put("publisher", clip(publisher, 128, "Eu"));
        p.put("created", now);
        p.put("version", 1);
        p.put("animated", animated);
        p.put("mig", MIG);
        p.put("stickers", new JSONArray());
        write(c, id, p);
        return id;
    }

    public static synchronized void rename(Context c, String id, String name, String publisher) throws Exception {
        JSONObject p = read(c, id);
        if (p == null) return;
        if (isLoose(p)) throw new Exception("A pasta de soltas não pode ser renomeada");
        p.put("name", clip(name, 128, p.optString("name")));
        p.put("publisher", clip(publisher, 128, p.optString("publisher")));
        bump(p);
        write(c, id, p);
    }

    public static synchronized void delete(Context c, String id) throws Exception {
        if (LOOSE.equals(id)) throw new Exception("A pasta de soltas não pode ser excluída");
        File d = dir(c, id);
        File[] fs = d.listFiles();
        if (fs != null) for (File f : fs) f.delete();
        d.delete();
    }

    /** Verifica se cabem n figurinhas desse tipo no pacote. */
    private static void checkFits(JSONObject p, boolean animated, boolean valid, int n) throws Exception {
        if (isLoose(p)) return;
        if (!valid) throw new Exception("Figurinha fora do padrão do WhatsApp: só pode ficar nas soltas");
        if (p.optBoolean("animated") != animated)
            throw new Exception(p.optBoolean("animated") ? "Este pacote é de figurinhas animadas" : "Este pacote é de figurinhas paradas");
        int livre = MAX_STICKERS - p.getJSONArray("stickers").length();
        if (n > livre) throw new Exception(livre <= 0 ? "O pacote já tem 30 figurinhas (limite do WhatsApp)" : "Cabem só mais " + livre + " neste pacote");
    }

    /* ===================== adicionar (editor) ===================== */

    /** Figurinha parada: recebe PNG 512x512 em base64 e converte para WebP <= 100 KB. */
    public static synchronized String addSticker(Context c, String id, String pngBase64, String emoji) throws Exception {
        JSONObject p = read(c, id);
        if (p == null) throw new Exception("Pacote não encontrado");
        checkFits(p, false, true, 1);
        byte[] raw = Base64.decode(stripPrefix(pngBase64), Base64.DEFAULT);
        Bitmap bmp = BitmapFactory.decodeByteArray(raw, 0, raw.length);
        if (bmp == null) throw new Exception("Imagem inválida");
        if (bmp.getWidth() != 512 || bmp.getHeight() != 512) bmp = Bitmap.createScaledBitmap(bmp, 512, 512, true);
        byte[] webp = toWebp(bmp, WebpTool.MAX_STATIC);
        return save(c, p, webp, false, null, infoDe(webp), emoji, null);
    }

    /** Figurinha animada: recebe o WebP animado pronto (montado no editor). */
    public static synchronized String addAnimated(Context c, String id, String webpBase64, String emoji) throws Exception {
        JSONObject p = read(c, id);
        if (p == null) throw new Exception("Pacote não encontrado");
        checkFits(p, true, true, 1);
        byte[] webp = Base64.decode(stripPrefix(webpBase64), Base64.DEFAULT);
        WebpTool.Info inf = WebpTool.parse(webp);
        if (inf == null || !inf.realAnimated()) throw new Exception("Arquivo animado inválido");
        String problema = WebpTool.problemaAnimada(inf, webp.length);
        if (problema != null) throw new Exception("Figurinha animada fora do padrão: " + problema);
        return save(c, p, webp, true, null, WebpTool.describe(inf, webp.length), emoji, null);
    }

    private static String infoDe(byte[] webp) {
        WebpTool.Info i = WebpTool.parse(webp);
        return i == null ? "" : WebpTool.describe(i, webp.length);
    }

    private static String save(Context c, JSONObject p, byte[] data, boolean animated, String reason, String info,
                               String emoji, String hash) throws Exception {
        String id = p.optString("id");
        File d = dir(c, id);
        d.mkdirs();
        String file = newFileName(d);
        try (FileOutputStream o = new FileOutputStream(new File(d, file))) { o.write(data); }
        JSONObject s = new JSONObject();
        s.put("file", file);
        s.put("emoji", clip(emoji, 32, "😀"));
        s.put("animated", animated);
        s.put("m", MIG);
        if (reason != null) { s.put("valid", false); s.put("reason", reason); }
        if (info != null && !info.isEmpty()) s.put("info", info);
        if (hash != null) s.put("hash", hash);
        p.getJSONArray("stickers").put(s);
        fixTray(c, p);
        bump(p);
        write(c, id, p);
        return file;
    }

    /* ===================== importar arquivos ===================== */

    public static String sha1(byte[] b) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-1").digest(b);
            StringBuilder sb = new StringBuilder();
            for (byte x : d) sb.append(String.format("%02x", x));
            return sb.toString();
        } catch (Exception e) { return null; }
    }

    /**
     * Importa um arquivo (WebP parado/animado, ou outra imagem) para o pacote.
     * - Parada fora do padrão: ajustada para 512x512 e até 100 KB.
     * - "Animada" de 1 quadro só: vira parada de verdade (o WhatsApp recusa 1 quadro num pacote animado).
     * - Animada de verdade: duração de quadro curta demais é corrigida; se ainda assim passar
     *   das regras (tamanho, peso, 10 s), fica guardada com o motivo e só pode ficar nas soltas.
     * @return "ok", "convertida", "animada", "invalida" ou "repetida"
     */
    public static synchronized String importBytes(Context c, String id, byte[] bytes) throws Exception {
        JSONObject p = read(c, id);
        if (p == null) throw new Exception("Pacote não encontrado");
        String hash = sha1(bytes);
        if (hash != null) {
            JSONArray st = p.getJSONArray("stickers");
            for (int i = 0; i < st.length(); i++) if (hash.equals(st.getJSONObject(i).optString("hash"))) return "repetida";
        }
        WebpTool.Info inf = WebpTool.parse(bytes);

        if (inf != null && inf.realAnimated()) {
            byte[] data = bytes;
            if (inf.minDur < WebpTool.MIN_FRAME_MS) {
                data = WebpTool.fixDurations(bytes, inf);
                inf = WebpTool.parse(data);
            }
            String reason = WebpTool.problemaAnimada(inf, data.length);
            checkFits(p, true, reason == null, 1);
            save(c, p, data, true, reason, WebpTool.describe(inf, data.length), "😀", hash);
            return reason == null ? "animada" : "invalida";
        }

        byte[] data;
        boolean convertida = false;
        if (inf != null && inf.animFlag) {                    // "animada" de 1 quadro
            Bitmap canvas = canvasDoPrimeiroQuadro(bytes, inf);
            if (canvas == null) throw new Exception("Não consegui ler o quadro da figurinha");
            data = toWebp(fit512(canvas), WebpTool.MAX_STATIC);
            convertida = true;
        } else if (inf != null && WebpTool.problemaParada(inf, bytes.length) == null) {
            data = bytes;                                     // já está no padrão: mantém a qualidade original
        } else {
            Bitmap bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
            if (bmp == null) throw new Exception("Arquivo não é imagem");
            data = toWebp(fit512(bmp), WebpTool.MAX_STATIC);
        }
        checkFits(p, false, true, 1);
        save(c, p, data, false, null, infoDe(data), "😀", hash);
        return convertida ? "convertida" : "ok";
    }

    /** Desenha o 1º quadro de uma "animada" no canvas inteiro, respeitando a posição dele. */
    private static Bitmap canvasDoPrimeiroQuadro(byte[] b, WebpTool.Info inf) {
        byte[] st = WebpTool.firstFrameAsStatic(b, inf);
        if (st == null) return null;
        Bitmap fr = BitmapFactory.decodeByteArray(st, 0, st.length);
        if (fr == null) return null;
        int cw = inf.w, ch = inf.h;
        boolean igual = cw == fr.getWidth() && ch == fr.getHeight() && inf.fx == 0 && inf.fy == 0;
        if (igual || cw <= 0 || ch <= 0 || (long) cw * ch > 16L * 1024 * 1024) return fr;
        Bitmap out = Bitmap.createBitmap(cw, ch, Bitmap.Config.ARGB_8888);
        new Canvas(out).drawBitmap(fr, inf.fx, inf.fy, null);
        return out;
    }

    private static Bitmap fit512(Bitmap src) {
        if (src.getWidth() == 512 && src.getHeight() == 512) return src;
        Bitmap out = Bitmap.createBitmap(512, 512, Bitmap.Config.ARGB_8888);
        float k = Math.min(512f / src.getWidth(), 512f / src.getHeight());
        float w = src.getWidth() * k, h = src.getHeight() * k;
        new Canvas(out).drawBitmap(src, null, new RectF((512 - w) / 2, (512 - h) / 2, (512 + w) / 2, (512 + h) / 2),
                new Paint(Paint.FILTER_BITMAP_FLAG | Paint.ANTI_ALIAS_FLAG));
        return out;
    }

    /** Troca o arquivo de uma animada pela versão ajustada (feita na tela). Devolve o nome novo do arquivo. */
    public static synchronized String replaceAnimated(Context c, String id, String oldFile, byte[] data) throws Exception {
        JSONObject p = read(c, id);
        if (p == null) throw new Exception("Pacote não encontrado");
        WebpTool.Info inf = WebpTool.parse(data);
        if (inf == null || !inf.realAnimated()) throw new Exception("Arquivo animado inválido");
        String reason = WebpTool.problemaAnimada(inf, data.length);
        JSONArray st = p.getJSONArray("stickers");
        for (int i = 0; i < st.length(); i++) {
            JSONObject s = st.getJSONObject(i);
            if (!s.optString("file").equals(oldFile)) continue;
            File d = dir(c, id);
            String nome = newFileName(d);   // nome novo: o WebView guarda as miniaturas em cache pelo nome
            try (FileOutputStream o = new FileOutputStream(new File(d, nome))) { o.write(data); }
            new File(d, safe(oldFile)).delete();
            s.put("file", nome);
            s.put("animated", true);
            s.put("m", MIG);
            s.put("info", WebpTool.describe(inf, data.length));
            if (reason == null) { s.remove("valid"); s.remove("reason"); }
            else { s.put("valid", false); s.put("reason", reason); }
            fixTray(c, p);
            bump(p);
            write(c, id, p);
            return nome;
        }
        throw new Exception("Figurinha não encontrada");
    }

    /* ===================== mover / copiar / excluir ===================== */

    private static Set<String> setOf(JSONArray files) {
        Set<String> s = new HashSet<>();
        for (int i = 0; i < files.length(); i++) s.add(files.optString(i));
        return s;
    }

    /** Move (ou copia) figurinhas de um pacote para outro. Devolve quantas foram. */
    public static synchronized int move(Context c, String from, String to, JSONArray files, boolean copy) throws Exception {
        if (from.equals(to)) throw new Exception("Escolha outro pacote");
        JSONObject P = read(c, from), Q = read(c, to);
        if (P == null || Q == null) throw new Exception("Pacote não encontrado");
        Set<String> want = setOf(files);
        JSONArray st = P.getJSONArray("stickers");
        List<JSONObject> sel = new ArrayList<>();
        JSONArray rest = new JSONArray();
        for (int i = 0; i < st.length(); i++) {
            JSONObject s = st.getJSONObject(i);
            if (want.contains(s.optString("file"))) sel.add(s); else rest.put(s);
        }
        if (sel.isEmpty()) throw new Exception("Nenhuma figurinha selecionada");

        if (!isLoose(Q)) {
            boolean anim0 = stickerAnimated(P, sel.get(0));
            for (JSONObject s : sel) {
                if (!s.optBoolean("valid", true)) throw new Exception("Há figurinhas fora do padrão do WhatsApp na seleção: elas só podem ficar nas soltas");
                if (stickerAnimated(P, s) != anim0) throw new Exception("A seleção mistura animadas e paradas; o WhatsApp não aceita as duas no mesmo pacote");
            }
            checkFits(Q, anim0, true, sel.size());
        }

        File dq = dir(c, to);
        dq.mkdirs();
        JSONArray qs = Q.getJSONArray("stickers");
        for (JSONObject s : sel) {
            File src = new File(dir(c, from), safe(s.optString("file")));
            if (!src.exists()) continue;
            String nome = newFileName(dq);
            Files.copy(src.toPath(), new File(dq, nome).toPath(), StandardCopyOption.REPLACE_EXISTING);
            JSONObject n = new JSONObject(s.toString());
            n.put("file", nome);
            n.put("animated", stickerAnimated(P, s));
            qs.put(n);
        }
        if (!copy) {
            for (JSONObject s : sel) new File(dir(c, from), safe(s.optString("file"))).delete();
            P.put("stickers", rest);
            fixTray(c, P);
            bump(P);
            write(c, from, P);
        }
        fixTray(c, Q);
        bump(Q);
        write(c, to, Q);
        return sel.size();
    }

    public static synchronized int deleteStickers(Context c, String id, JSONArray files) throws Exception {
        JSONObject p = read(c, id);
        if (p == null) return 0;
        Set<String> want = setOf(files);
        JSONArray st = p.getJSONArray("stickers"), nw = new JSONArray();
        int n = 0;
        for (int i = 0; i < st.length(); i++) {
            JSONObject s = st.getJSONObject(i);
            if (want.contains(s.optString("file"))) { new File(dir(c, id), safe(s.optString("file"))).delete(); n++; }
            else nw.put(s);
        }
        p.put("stickers", nw);
        fixTray(c, p);
        bump(p);
        write(c, id, p);
        return n;
    }

    /* ===================== conferência antes de enviar ao WhatsApp ===================== */

    private static JSONObject prob(int n, String file, String msg) throws Exception {
        return new JSONObject().put("n", n).put("file", file).put("msg", msg);
    }

    /**
     * Confere o pacote com as mesmas regras que o WhatsApp aplica ao adicionar, para mostrar
     * o motivo em vez da mensagem genérica "There is a problem with the sticker pack".
     * Devolve a lista de problemas (vazia se está tudo certo).
     */
    public static synchronized JSONArray validatePack(Context c, String id) throws Exception {
        JSONArray out = new JSONArray();
        JSONObject p = read(c, id);
        if (p == null) throw new Exception("Pacote não encontrado");
        if (isLoose(p)) { out.put(prob(0, "", "A pasta de soltas não pode ser enviada ao WhatsApp")); return out; }
        boolean anim = p.optBoolean("animated");
        JSONArray st = p.getJSONArray("stickers");
        if (st.length() < 3) out.put(prob(0, "", "o pacote precisa de pelo menos 3 figurinhas (tem " + st.length() + ")"));
        if (st.length() > MAX_STICKERS) out.put(prob(0, "", "o pacote passou de 30 figurinhas"));
        for (int i = 0; i < st.length(); i++) {
            String file = st.getJSONObject(i).optString("file");
            File f = new File(dir(c, id), safe(file));
            if (!f.exists()) { out.put(prob(i + 1, file, "arquivo ausente")); continue; }
            byte[] b = Files.readAllBytes(f.toPath());
            WebpTool.Info inf = WebpTool.parse(b);
            if (inf == null) { out.put(prob(i + 1, file, "não é um arquivo WebP")); continue; }
            String msg = null;
            if (anim) {
                if (!inf.realAnimated()) msg = "tem só 1 quadro: num pacote animado, todas precisam se mexer";
                else msg = WebpTool.problemaAnimada(inf, b.length);
            } else {
                if (inf.realAnimated()) msg = "é animada, mas este pacote é de figurinhas paradas";
                else msg = WebpTool.problemaParada(inf, b.length);
            }
            if (msg != null) out.put(prob(i + 1, file, msg));
        }
        File t = new File(dir(c, id), TRAY);
        if (st.length() > 0 && (!t.exists() || t.length() > MAX_TRAY)) out.put(prob(0, "", "o ícone do pacote está ausente ou pesado demais"));
        return out;
    }

    /* ===================== ícone do pacote ===================== */

    public static synchronized void setTray(Context c, String id, String file) throws Exception {
        JSONObject p = read(c, id);
        if (p == null || isLoose(p)) return;
        p.put("trayFile", file);
        makeTray(c, id, file);
        bump(p);
        write(c, id, p);
    }

    /** Mantém o ícone coerente: se a figurinha do ícone saiu, usa a primeira. */
    private static void fixTray(Context c, JSONObject p) throws Exception {
        if (isLoose(p)) return;
        String id = p.optString("id");
        JSONArray st = p.getJSONArray("stickers");
        File tray = new File(dir(c, id), TRAY);
        if (st.length() == 0) { tray.delete(); p.remove("trayFile"); return; }
        String tf = p.optString("trayFile", "");
        boolean presente = false;
        for (int i = 0; i < st.length(); i++) if (st.getJSONObject(i).optString("file").equals(tf)) presente = true;
        if (presente && tray.exists()) return;
        if (tf.isEmpty() && tray.exists()) return; // pacote antigo (v0.1/v0.2) que já tem ícone
        String first = st.getJSONObject(0).optString("file");
        p.put("trayFile", first);
        makeTray(c, id, first);
    }

    private static void makeTray(Context c, String id, String file) throws Exception {
        // Em WebP animado, o BitmapFactory devolve o 1º quadro
        Bitmap src = BitmapFactory.decodeFile(new File(dir(c, id), safe(file)).getAbsolutePath());
        if (src == null) return;
        byte[] data = null;
        for (int size : new int[]{96, 80, 64}) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            Bitmap t = Bitmap.createScaledBitmap(src, 96, 96, true);
            if (size != 96) { // reduz detalhe para caber em 50 KB, mantendo 96x96
                t = Bitmap.createScaledBitmap(Bitmap.createScaledBitmap(src, size, size, true), 96, 96, true);
            }
            t.compress(Bitmap.CompressFormat.PNG, 100, bo);
            data = bo.toByteArray();
            if (data.length <= MAX_TRAY) break;
        }
        try (FileOutputStream o = new FileOutputStream(new File(dir(c, id), TRAY))) { o.write(data); }
    }

    /* ===================== correção das figurinhas já guardadas (v0.6) ===================== */

    /**
     * As versões anteriores marcavam como "animada" qualquer WebP com o bit de animação,
     * inclusive os de 1 quadro só, e nunca conferiam a duração dos quadros. Aqui cada figurinha
     * já guardada é relida e corrigida, uma única vez. Roda em segundo plano, em lotes pequenos,
     * para não travar a tela. Devolve o aviso para o usuário ("" se nada mudou).
     */
    public static String migrate(Context c) {
        int convertidas = 0, movidas = 0;
        List<String> ids = new ArrayList<>();
        File[] ds = root(c).listFiles();
        if (ds != null) for (File d : ds) ids.add(d.getName());
        for (String id : ids) {
            List<String> paraSoltas = new ArrayList<>();
            boolean seguir = true;
            while (seguir) {
                synchronized (PackStore.class) {
                    JSONObject p = read(c, id);
                    if (p == null || p.optInt("mig", 0) >= MIG) break;
                    try {
                        int[] r = migrarLote(c, p, 12, paraSoltas);   // {faltam, convertidas}
                        convertidas += r[1];
                        if (r[0] == 0) {
                            p.put("mig", MIG);
                            seguir = false;
                        }
                        write(c, id, p);
                    } catch (Exception e) {
                        break;
                    }
                }
                try { Thread.sleep(5); } catch (InterruptedException ignored) { }
            }
            if (!paraSoltas.isEmpty()) {
                try { movidas += move(c, id, LOOSE, new JSONArray(paraSoltas), false); } catch (Exception ignored) { }
            }
        }
        StringBuilder sb = new StringBuilder();
        if (convertidas > 0)
            sb.append(convertidas == 1 ? "Corrigi 1 figurinha parada que estava marcada como animada."
                    : "Corrigi " + convertidas + " figurinhas paradas que estavam marcadas como animadas.");
        if (movidas > 0)
            sb.append(sb.length() > 0 ? " " : "").append(movidas == 1
                    ? "1 delas estava num pacote animado e foi para as Figurinhas soltas, porque o WhatsApp recusa figurinha parada em pacote animado."
                    : movidas + " delas estavam em pacotes animados e foram para as Figurinhas soltas, porque o WhatsApp recusa figurinha parada em pacote animado.");
        return sb.toString();
    }

    /** Processa até 'max' figurinhas ainda não corrigidas. Devolve {quantas faltam, quantas converti}. */
    private static int[] migrarLote(Context c, JSONObject p, int max, List<String> paraSoltas) throws Exception {
        String id = p.optString("id");
        JSONArray st = p.getJSONArray("stickers");
        int feitas = 0, convertidas = 0, faltam = 0;
        for (int i = 0; i < st.length(); i++) {
            JSONObject s = st.getJSONObject(i);
            if (s.optInt("m", 0) >= MIG) continue;
            if (feitas >= max) { faltam++; continue; }
            feitas++;
            s.put("m", MIG);
            File f = new File(dir(c, id), safe(s.optString("file")));
            if (!f.exists()) continue;
            byte[] b = Files.readAllBytes(f.toPath());
            WebpTool.Info inf = WebpTool.parse(b);
            if (inf == null) continue;
            if (inf.animFlag && !inf.realAnimated()) {              // "animada" de 1 quadro -> parada
                Bitmap canvas = canvasDoPrimeiroQuadro(b, inf);
                if (canvas == null) continue;
                byte[] webp = toWebp(fit512(canvas), WebpTool.MAX_STATIC);
                try (FileOutputStream o = new FileOutputStream(f)) { o.write(webp); }
                s.put("animated", false);
                s.remove("valid");
                s.remove("reason");
                s.put("info", infoDe(webp));
                convertidas++;
                if (!isLoose(p) && p.optBoolean("animated")) paraSoltas.add(s.optString("file"));
            } else if (inf.animFlag) {                              // animada de verdade
                if (inf.minDur < WebpTool.MIN_FRAME_MS) {
                    b = WebpTool.fixDurations(b, inf);
                    try (FileOutputStream o = new FileOutputStream(f)) { o.write(b); }
                    inf = WebpTool.parse(b);
                }
                String reason = WebpTool.problemaAnimada(inf, b.length);
                s.put("animated", true);
                if (reason == null) { s.remove("valid"); s.remove("reason"); }
                else { s.put("valid", false); s.put("reason", reason); }
                s.put("info", WebpTool.describe(inf, b.length));
            } else {                                                // parada
                s.put("animated", false);
                s.put("info", WebpTool.describe(inf, b.length));
            }
        }
        return new int[]{faltam, convertidas};
    }

    /* ===================== backup completo (.zip) ===================== */

    public interface ProgressCb {
        void onProgress(String msg);
    }

    public static final String BACKUP_FORMAT = "figurinhas-backup";
    public static final int BACKUP_VERSION = 1;
    private static final int MAX_BACKUP_ENTRIES = 10000;
    private static final long MAX_BACKUP_FILE_BYTES = 20L * 1024 * 1024;
    private static final long MAX_BACKUP_TOTAL_BYTES = 500L * 1024 * 1024;

    public static File importLogFile(Context c) {
        return new File(c.getFilesDir(), "importados_pasta.txt");
    }

    private static boolean isSafeSegment(String s) {
        return s != null && !s.isEmpty() && !s.equals(".") && !s.equals("..")
                && !s.contains("..") && s.matches("[A-Za-z0-9_.-]+");
    }

    private static void deleteRecursive(File f) {
        if (f == null || !f.exists()) return;
        if (f.isDirectory()) {
            File[] fs = f.listFiles();
            if (fs != null) for (File child : fs) deleteRecursive(child);
        }
        f.delete();
    }

    private static String sha1File(File f) {
        try (InputStream in = new BufferedInputStream(new FileInputStream(f), 64 * 1024)) {
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            byte[] d = md.digest();
            StringBuilder sb = new StringBuilder();
            for (byte x : d) sb.append(String.format("%02x", x));
            return sb.toString();
        } catch (Exception e) { return null; }
    }

    private static void writeZipFile(ZipOutputStream z, String entryName, File file) throws Exception {
        ZipEntry e = new ZipEntry(entryName);
        z.putNextEntry(e);
        try (InputStream in = new BufferedInputStream(new FileInputStream(file), 64 * 1024)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) z.write(buf, 0, n);
        }
        z.closeEntry();
    }

    private static void writeZipBytes(ZipOutputStream z, String entryName, byte[] data) throws Exception {
        ZipEntry e = new ZipEntry(entryName);
        z.putNextEntry(e);
        z.write(data);
        z.closeEntry();
    }

    private static JSONObject readJsonFile(File f) {
        try {
            if (f == null || !f.exists()) return null;
            return new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8));
        } catch (Exception e) { return null; }
    }

    private static List<String> readLines(File f) {
        List<String> lines = new ArrayList<>();
        try {
            if (f != null && f.exists()) {
                for (String l : new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8).split("\n")) {
                    if (!l.isEmpty()) lines.add(l);
                }
            }
        } catch (Exception ignored) { }
        return lines;
    }

    /**
     * Exporta todos os pacotes (incluindo "soltas"), pack.json, .webp, tray.png e importados_pasta.txt
     * para um único arquivo .zip.
     */
    public static synchronized JSONObject exportBackup(Context c, OutputStream out, String defaultAuthor, ProgressCb cb) throws Exception {
        ensureLoose(c);
        File[] packDirs = root(c).listFiles();
        List<File> validDirs = new ArrayList<>();
        int normalPacks = 0, looseStickers = 0, totalStickers = 0;

        if (packDirs != null) {
            for (File d : packDirs) {
                if (!d.isDirectory() || !isSafeSegment(d.getName())) continue;
                JSONObject p = readJsonFile(new File(d, "pack.json"));
                if (p == null) continue;
                validDirs.add(d);
                JSONArray st = p.optJSONArray("stickers");
                int cnt = st == null ? 0 : st.length();
                totalStickers += cnt;
                if (isLoose(p) || LOOSE.equals(d.getName())) looseStickers = cnt;
                else normalPacks++;
            }
        }

        File importLog = importLogFile(c);
        List<String> logLines = readLines(importLog);
        String appVersion = "";
        try {
            appVersion = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
        } catch (Exception ignored) { }

        JSONObject meta = new JSONObject();
        meta.put("format", BACKUP_FORMAT);
        meta.put("version", BACKUP_VERSION);
        meta.put("createdAt", System.currentTimeMillis());
        meta.put("appVersion", appVersion == null ? "" : appVersion);
        meta.put("packCount", normalPacks);
        meta.put("looseStickers", looseStickers);
        meta.put("totalStickers", totalStickers);
        meta.put("hasImportLog", !logLines.isEmpty());
        if (defaultAuthor != null && !defaultAuthor.trim().isEmpty()) {
            meta.put("author", clip(defaultAuthor, 128, "Davi"));
        }

        int filesWritten = 0;
        try (ZipOutputStream z = new ZipOutputStream(new BufferedOutputStream(out, 64 * 1024))) {
            writeZipBytes(z, "backup.json", meta.toString(2).getBytes(StandardCharsets.UTF_8));
            if (!logLines.isEmpty() && importLog.exists()) {
                writeZipFile(z, "importados_pasta.txt", importLog);
            }
            for (int i = 0; i < validDirs.size(); i++) {
                File d = validDirs.get(i);
                if (cb != null) cb.onProgress("Pacote " + (i + 1) + " de " + validDirs.size());
                File[] fs = d.listFiles();
                if (fs == null) continue;
                for (File f : fs) {
                    if (!f.isFile() || f.getName().endsWith(".tmp") || !isSafeSegment(f.getName())) continue;
                    writeZipFile(z, "packs/" + d.getName() + "/" + f.getName(), f);
                    filesWritten++;
                }
            }
            z.finish();
        }

        JSONObject res = new JSONObject();
        res.put("packs", normalPacks);
        res.put("looseStickers", looseStickers);
        res.put("totalStickers", totalStickers);
        res.put("files", filesWritten);
        res.put("importLogLines", logLines.size());
        return res;
    }

    /**
     * Restaura um backup .zip criado pelo app:
     * - Valida entradas (bloqueia path traversal e limites excessivos).
     * - Substitui pacotes normais com o mesmo id (mantendo outros pacotes locais).
     * - Mescla a pasta "soltas" sem duplicar figurinhas já existentes.
     * - Mescla importados_pasta.txt sem perder registros anteriores.
     */
    public static JSONObject restoreBackup(Context c, InputStream in, ProgressCb cb) throws Exception {
        File tmp = new File(c.getCacheDir(), "restore_tmp_" + System.currentTimeMillis());
        if (!tmp.mkdirs() && !tmp.exists()) throw new Exception("Não consegui criar pasta temporária");
        try {
            int entries = 0;
            long totalBytes = 0;
            byte[] buf = new byte[64 * 1024];

            if (cb != null) cb.onProgress("Lendo arquivo de backup…");
            try (ZipInputStream z = new ZipInputStream(new BufferedInputStream(in, 64 * 1024))) {
                ZipEntry e;
                while ((e = z.getNextEntry()) != null) {
                    if (++entries > MAX_BACKUP_ENTRIES) throw new Exception("Backup grande demais (muitos arquivos)");
                    if (e.isDirectory()) continue;
                    String rawName = e.getName();
                    if (rawName == null || rawName.isEmpty() || rawName.startsWith("/") || rawName.contains("\\") || rawName.contains("..")) {
                        throw new Exception("Backup inválido: caminho não permitido");
                    }

                    File dest = null;
                    if (rawName.equals("backup.json") || rawName.equals("importados_pasta.txt")) {
                        dest = new File(tmp, rawName);
                    } else if (rawName.startsWith("packs/")) {
                        String[] parts = rawName.split("/");
                        if (parts.length == 3 && isSafeSegment(parts[1]) && isSafeSegment(parts[2]) && !parts[2].endsWith(".tmp")) {
                            dest = new File(new File(new File(tmp, "packs"), parts[1]), parts[2]);
                        }
                    }
                    if (dest == null) continue;

                    File parent = dest.getParentFile();
                    if (parent != null && !parent.exists() && !parent.mkdirs()) {
                        throw new Exception("Falha ao preparar pasta de restauração");
                    }
                    long fileBytes = 0;
                    try (FileOutputStream fos = new FileOutputStream(dest)) {
                        int n;
                        while ((n = z.read(buf)) > 0) {
                            fileBytes += n;
                            totalBytes += n;
                            if (fileBytes > MAX_BACKUP_FILE_BYTES) throw new Exception("Arquivo dentro do backup excede 20 MB");
                            if (totalBytes > MAX_BACKUP_TOTAL_BYTES) throw new Exception("Backup excede o limite de 500 MB");
                            fos.write(buf, 0, n);
                        }
                    }
                }
            }

            File metaFile = new File(tmp, "backup.json");
            String author = "";
            if (metaFile.exists()) {
                JSONObject meta = readJsonFile(metaFile);
                if (meta == null || !BACKUP_FORMAT.equals(meta.optString("format"))) {
                    throw new Exception("Este arquivo .zip não é um backup válido do Figurinhas");
                }
                author = meta.optString("author", "");
            }

            File packsRoot = new File(tmp, "packs");
            File[] found = packsRoot.listFiles();
            List<File> validDirs = new ArrayList<>();
            if (found != null) {
                for (File d : found) {
                    if (!d.isDirectory() || !isSafeSegment(d.getName())) continue;
                    JSONObject p = readJsonFile(new File(d, "pack.json"));
                    if (p == null || p.optJSONArray("stickers") == null) continue;
                    validDirs.add(d);
                }
            }
            if (validDirs.isEmpty()) {
                throw new Exception("Nenhum pacote válido encontrado neste arquivo .zip");
            }

            int packsRestored = 0, looseAdded = 0, totalStickers = 0, importLogAdded = 0, missingFiles = 0;

            synchronized (PackStore.class) {
                ensureLoose(c);
                for (int i = 0; i < validDirs.size(); i++) {
                    File srcDir = validDirs.get(i);
                    String id = srcDir.getName();
                    if (cb != null) cb.onProgress("Restaurando " + (i + 1) + " de " + validDirs.size());
                    JSONObject srcPack = readJsonFile(new File(srcDir, "pack.json"));
                    if (srcPack == null) continue;

                    if (LOOSE.equals(id) || isLoose(srcPack)) {
                        int[] r = mergeLooseFromBackup(c, srcDir, srcPack);
                        looseAdded += r[0];
                        totalStickers += r[0];
                        missingFiles += r[1];
                    } else {
                        File targetDir = dir(c, id);
                        if (targetDir.exists()) {
                            File[] oldFiles = targetDir.listFiles();
                            if (oldFiles != null) for (File old : oldFiles) old.delete();
                        } else {
                            targetDir.mkdirs();
                        }
                        File[] srcFiles = srcDir.listFiles();
                        if (srcFiles != null) {
                            for (File sf : srcFiles) {
                                if (!sf.isFile() || sf.getName().equals("pack.json") || !isSafeSegment(sf.getName())) continue;
                                Files.copy(sf.toPath(), new File(targetDir, sf.getName()).toPath(), StandardCopyOption.REPLACE_EXISTING);
                            }
                        }
                        JSONArray st = srcPack.optJSONArray("stickers");
                        int cnt = 0;
                        if (st != null) {
                            for (int k = 0; k < st.length(); k++) {
                                JSONObject s = st.optJSONObject(k);
                                if (s != null && new File(targetDir, safe(s.optString("file"))).exists()) cnt++;
                                else missingFiles++;
                            }
                        }
                        srcPack.put("id", id);
                        write(c, id, srcPack);
                        packsRestored++;
                        totalStickers += cnt;
                    }
                }

                File backupLog = new File(tmp, "importados_pasta.txt");
                if (backupLog.exists()) {
                    File localLog = importLogFile(c);
                    LinkedHashSet<String> merged = new LinkedHashSet<>(readLines(localLog));
                    int before = merged.size();
                    merged.addAll(readLines(backupLog));
                    importLogAdded = merged.size() - before;
                    if (importLogAdded > 0 || !localLog.exists()) {
                        File tmpLog = new File(c.getFilesDir(), "importados_pasta.txt.tmp");
                        try (FileOutputStream o = new FileOutputStream(tmpLog)) {
                            for (String line : merged) o.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                        }
                        tmpLog.renameTo(localLog);
                    }
                }
            }

            JSONObject res = new JSONObject();
            res.put("packs", packsRestored);
            res.put("looseAdded", looseAdded);
            res.put("totalStickers", totalStickers);
            res.put("missingFiles", missingFiles);
            res.put("importLogAdded", importLogAdded);
            res.put("author", author);
            return res;
        } finally {
            deleteRecursive(tmp);
        }
    }

    private static int[] mergeLooseFromBackup(Context c, File srcDir, JSONObject srcPack) throws Exception {
        ensureLoose(c);
        JSONObject local = read(c, LOOSE);
        if (local == null) throw new Exception("Não consegui abrir a pasta de soltas");
        File targetDir = dir(c, LOOSE);
        targetDir.mkdirs();

        JSONArray localSt = local.optJSONArray("stickers");
        if (localSt == null) { localSt = new JSONArray(); local.put("stickers", localSt); }
        Set<String> existingFiles = new HashSet<>();
        Set<String> existingHashes = new HashSet<>();
        for (int i = 0; i < localSt.length(); i++) {
            JSONObject s = localSt.optJSONObject(i);
            if (s == null) continue;
            String fn = s.optString("file");
            if (!fn.isEmpty()) existingFiles.add(fn);
            String h = s.optString("hash");
            if (h.isEmpty() && !fn.isEmpty()) {
                File f = new File(targetDir, safe(fn));
                if (f.exists()) h = sha1File(f);
            }
            if (h != null && !h.isEmpty()) existingHashes.add(h);
        }

        int added = 0, missing = 0;
        JSONArray srcSt = srcPack.optJSONArray("stickers");
        if (srcSt != null) {
            for (int i = 0; i < srcSt.length(); i++) {
                JSONObject s = srcSt.optJSONObject(i);
                if (s == null) continue;
                String origName = safe(s.optString("file"));
                File srcFile = new File(srcDir, origName);
                if (origName.isEmpty() || !srcFile.exists()) { missing++; continue; }

                String h = s.optString("hash");
                if (h.isEmpty()) h = sha1File(srcFile);
                if (h != null && !h.isEmpty() && existingHashes.contains(h)) continue;

                String targetName = (!existingFiles.contains(origName) && !new File(targetDir, origName).exists())
                        ? origName : newFileName(targetDir);
                Files.copy(srcFile.toPath(), new File(targetDir, targetName).toPath(), StandardCopyOption.REPLACE_EXISTING);

                JSONObject copy = new JSONObject(s.toString());
                copy.put("file", targetName);
                if (h != null && !h.isEmpty()) {
                    copy.put("hash", h);
                    existingHashes.add(h);
                }
                existingFiles.add(targetName);
                localSt.put(copy);
                added++;
            }
        }
        if (added > 0) {
            bump(local);
            write(c, LOOSE, local);
        }
        return new int[]{added, missing};
    }

    /* ===================== utilitários ===================== */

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

