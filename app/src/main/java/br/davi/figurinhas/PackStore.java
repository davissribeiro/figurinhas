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

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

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

