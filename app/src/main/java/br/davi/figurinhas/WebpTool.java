package br.davi.figurinhas;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Leitura e pequenos ajustes de arquivos WebP, sem depender do Android
 * (por isso dá para testar no computador).
 * Entende o cabeçalho, conta quadros e lê duração, para o app saber se uma
 * figurinha é de fato animada e se cabe nas regras do WhatsApp.
 */
public final class WebpTool {
    private WebpTool() { }

    public static final int STICKER_PX = 512;
    public static final int MAX_STATIC = 100 * 1024;
    public static final int MAX_ANIMATED = 500 * 1024;
    public static final int MIN_FRAME_MS = 8;
    public static final int MAX_TOTAL_MS = 10000;

    public static final class Info {
        /** O cabeçalho diz que é animado (pode ter só 1 quadro). */
        public boolean animFlag;
        /** Tamanho do quadro (canvas) em pixels. */
        public int w, h;
        /** Número de quadros (1 para figurinha parada). */
        public int frames = 1;
        /** Menor duração de quadro, em ms (só faz sentido se animada). */
        public int minDur = Integer.MAX_VALUE;
        /** Duração total, em ms. */
        public long totalDur;
        final List<Integer> durPos = new ArrayList<>();
        // primeiro quadro (para converter animada de 1 quadro em parada)
        public int fx, fy, fw, fh, fdStart = -1, fdEnd = -1;

        /** Animada de verdade: marcada como animada E com 2 quadros ou mais. */
        public boolean realAnimated() { return animFlag && frames >= 2; }
    }

    private static int u24(byte[] b, int o) {
        return (b[o] & 0xff) | (b[o + 1] & 0xff) << 8 | (b[o + 2] & 0xff) << 16;
    }

    private static long u32(byte[] b, int o) {
        return (b[o] & 0xffL) | (b[o + 1] & 0xffL) << 8 | (b[o + 2] & 0xffL) << 16 | (b[o + 3] & 0xffL) << 24;
    }

    /** Lê o arquivo. Devolve null se não for WebP. */
    public static Info parse(byte[] b) {
        if (b == null || b.length < 20) return null;
        if (b[0] != 'R' || b[1] != 'I' || b[2] != 'F' || b[3] != 'F'
                || b[8] != 'W' || b[9] != 'E' || b[10] != 'B' || b[11] != 'P') return null;
        Info i = new Info();
        boolean temVp8x = false;
        int n = 0;
        long o = 12;
        while (o + 8 <= b.length) {
            String id = new String(b, (int) o, 4, StandardCharsets.US_ASCII);
            long sz = u32(b, (int) o + 4);
            int p = (int) o + 8;
            long fim = Math.min((long) b.length, o + 8 + sz);
            switch (id) {
                case "VP8X":
                    if (sz >= 10 && p + 10 <= b.length) {
                        temVp8x = true;
                        i.animFlag = (b[p] & 0x02) != 0;
                        i.w = 1 + u24(b, p + 4);
                        i.h = 1 + u24(b, p + 7);
                    }
                    break;
                case "VP8 ":
                    if (!temVp8x && sz >= 10 && p + 10 <= b.length) {
                        i.w = ((b[p + 6] & 0xff) | (b[p + 7] & 0xff) << 8) & 0x3fff;
                        i.h = ((b[p + 8] & 0xff) | (b[p + 9] & 0xff) << 8) & 0x3fff;
                    }
                    break;
                case "VP8L":
                    if (!temVp8x && sz >= 5 && p + 5 <= b.length) {
                        long bits = u32(b, p + 1);
                        i.w = (int) (bits & 0x3fff) + 1;
                        i.h = (int) ((bits >> 14) & 0x3fff) + 1;
                    }
                    break;
                case "ANMF":
                    if (sz >= 16 && p + 16 <= b.length) {
                        n++;
                        int dur = u24(b, p + 12);
                        i.durPos.add(p + 12);
                        if (dur < i.minDur) i.minDur = dur;
                        i.totalDur += dur;
                        if (n == 1) {
                            i.fx = 2 * u24(b, p);
                            i.fy = 2 * u24(b, p + 3);
                            i.fw = 1 + u24(b, p + 6);
                            i.fh = 1 + u24(b, p + 9);
                            i.fdStart = p + 16;
                            i.fdEnd = (int) fim;
                        }
                    }
                    break;
                default:
                    break;
            }
            o += 8 + sz + (sz & 1);
        }
        if (i.w <= 0 || i.h <= 0) return null;
        i.frames = i.animFlag ? Math.max(1, n) : 1;
        if (i.minDur == Integer.MAX_VALUE) i.minDur = 0;
        return i;
    }

    /** Corrige quadros com menos de 8 ms (o WhatsApp recusa). Usa 100 ms, como os navegadores. */
    public static byte[] fixDurations(byte[] b, Info i) {
        byte[] c = b.clone();
        for (int p : i.durPos) {
            if (u24(c, p) < MIN_FRAME_MS) {
                c[p] = 100;
                c[p + 1] = 0;
                c[p + 2] = 0;
            }
        }
        return c;
    }

    /**
     * Monta um WebP parado só com o primeiro quadro de uma animada.
     * O resultado tem o tamanho do QUADRO (não do canvas); a posição (fx, fy) fica em Info.
     */
    public static byte[] firstFrameAsStatic(byte[] b, Info i) {
        if (i == null || i.fdStart < 0 || i.fdEnd <= i.fdStart || i.fdEnd > b.length) return null;
        int len = i.fdEnd - i.fdStart;
        int pad = len & 1;
        ByteArrayOutputStream o = new ByteArrayOutputStream(len + 40);
        ascii(o, "RIFF");
        w32(o, 4 + 18 + len + pad);
        ascii(o, "WEBP");
        ascii(o, "VP8X");
        w32(o, 10);
        o.write(0x10);           // tem transparência
        o.write(0);
        o.write(0);
        o.write(0);
        w24(o, i.fw - 1);
        w24(o, i.fh - 1);
        o.write(b, i.fdStart, len);
        if (pad == 1) o.write(0);
        return o.toByteArray();
    }

    private static void ascii(ByteArrayOutputStream o, String s) {
        byte[] x = s.getBytes(StandardCharsets.US_ASCII);
        o.write(x, 0, x.length);
    }

    private static void w24(ByteArrayOutputStream o, int v) {
        o.write(v & 255);
        o.write((v >> 8) & 255);
        o.write((v >> 16) & 255);
    }

    private static void w32(ByteArrayOutputStream o, int v) {
        o.write(v & 255);
        o.write((v >> 8) & 255);
        o.write((v >> 16) & 255);
        o.write((v >>> 24) & 255);
    }

    /* ===================== regras do WhatsApp ===================== */

    public static String seg(long ms) {
        return String.format(java.util.Locale.US, "%.1f", ms / 1000.0).replace('.', ',') + " s";
    }

    private static long kb(long bytes) { return (bytes + 1023) / 1024; }

    /** null se a animada cabe nas regras; senão, o motivo em português. */
    public static String problemaAnimada(Info i, long bytes) {
        List<String> p = new ArrayList<>();
        if (i.w != STICKER_PX || i.h != STICKER_PX) p.add("tamanho " + i.w + "×" + i.h + " px (precisa ser 512×512)");
        if (bytes > MAX_ANIMATED) p.add("peso " + kb(bytes) + " KB (limite 500 KB)");
        if (i.totalDur > MAX_TOTAL_MS) p.add("duração " + seg(i.totalDur) + " (limite 10 s)");
        if (i.minDur < MIN_FRAME_MS) p.add("quadro com menos de 8 ms");
        return p.isEmpty() ? null : String.join("; ", p);
    }

    /** null se a parada cabe nas regras; senão, o motivo. */
    public static String problemaParada(Info i, long bytes) {
        List<String> p = new ArrayList<>();
        if (i.w != STICKER_PX || i.h != STICKER_PX) p.add("tamanho " + i.w + "×" + i.h + " px (precisa ser 512×512)");
        if (bytes > MAX_STATIC) p.add("peso " + kb(bytes) + " KB (limite 100 KB)");
        return p.isEmpty() ? null : String.join("; ", p);
    }

    /** Linha curta para mostrar ao usuário. */
    public static String describe(Info i, long bytes) {
        String s = i.w + "×" + i.h + " px · " + kb(bytes) + " KB";
        if (i.realAnimated()) s += " · " + i.frames + " quadros · " + seg(i.totalDur);
        return s;
    }
}

