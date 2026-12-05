package com.tony.angulo;

/* Detector de silbido (mismo algoritmo que la versión web).
   Busca un tono casi puro entre 600 y 3500 Hz, sin armónicos, continuo ~0,6 s y que cambie de nota.
   Recibe audio con feed() y se evalúa cada 40 ms de audio. Sin dependencias de Android (se prueba en el PC). */
public class Detector {
    public interface Listener { void onWhistle(long tMs); }
    /** carraspeo: «ejem-ejem» (3 o más golpes de garganta) */
    public interface ThroatListener { void onThroat(long tMs); }
    public ThroatListener throatListener;

    // ajustes (iguales que en index.html)
    // v2: reacciona en ~0,6 s (antes ~1,4 s) y acepta silbidos más suaves o con aire
    double lo = 550, hi = 3800, ratioMin = 14, harmMin = 9, subMin = 5, minDb = -85, need = 0.5, spread = 1.05;
    long winMs = 800, runMs = 500;

    static final int N = 4096;
    final int sr;
    final float[] ring = new float[N];
    int pos = 0, sinceFrame = 0;
    final int hop;
    final double[] win = new double[N], smooth = new double[N / 2], db = new double[N / 2];
    final double[] re = new double[N], im = new double[N];
    long nowMs = 0;
    boolean paused = false, waitQuiet = false;
    public boolean lastOk = false;
    Listener listener;

    // historial circular de fotogramas
    final long[] ht = new long[256]; final boolean[] hok = new boolean[256]; final double[] hf = new double[256];
    int hs = 0, hn = 0;

    public Detector(int sampleRate, Listener l) {
        sr = sampleRate; listener = l; hop = sampleRate * 40 / 1000;
        for (int i = 0; i < N; i++) win[i] = 0.42 - 0.5 * Math.cos(2 * Math.PI * i / N) + 0.08 * Math.cos(4 * Math.PI * i / N);
    }

    public void pause(boolean v) { if (paused != v) { paused = v; hn = 0; sn = 0; } }

    /** muestras en [-1,1] */
    public void feed(float[] x, int n) {
        for (int i = 0; i < n; i++) {
            throatSample(x[i]);
            ring[pos] = x[i]; pos = (pos + 1) % N;
            if (++sinceFrame >= hop) { sinceFrame = 0; nowMs += 40; frame(); }
        }
    }

    // ---------- carraspeo («ejem-ejem») ----------
    // Bloques de 10 ms con el motor filtrado (paso alto ~150 Hz).
    // Golpe = la energía sube de golpe (>=10 dB en 30 ms, 15 dB sobre el fondo) y cae 13 dB bajo su pico en 80-450 ms.
    // Serie = 3 o más golpes parecidos (fuerza y ritmo), cada uno 0,18-0,8 s después del anterior,
    // con tranquilidad antes y después. La voz normal no cumple todo esto a la vez (probado con 10 min de voz real).
    double hpA = 0, hpY = 0, hpX = 0, tAcc = 0, tbg = -70; int tCnt = 0, tt = 0;
    final double[] th = new double[256]; int thn = 0;          // historial de bloques (circular)
    boolean tIn = false; int tSt = 0, tDur = 0; double tPk = 0, tPre = 0;
    final int[] sSt = new int[16], sDur = new int[16]; final double[] sPk = new double[16]; int sn = 0;
    double tOn = 15, tRise = 10, tEnd = 13, tQuiet = 18, tPkR = 8, tIvR = 2.0, tDurR = 3.5;
    int tMinD = 8, tMaxD = 45, tGapMin = 18, tGapMax = 80, tNeed = 3, tPreN = 30, tPost = 25;
    public boolean lastThroat = false;
    double hb(int back) { return th[((thn - 1 - back) % 256 + 256) % 256]; }
    void throatSample(double v) {
        if (hpA == 0) hpA = Math.exp(-2 * Math.PI * 150 / sr);
        hpY = hpA * (hpY + v - hpX); hpX = v;
        tAcc += hpY * hpY;
        if (++tCnt < sr / 100) return;
        double e = 10 * Math.log10(tAcc / tCnt + 1e-20); tAcc = 0; tCnt = 0;
        throatBlock(e);
    }
    void throatBlock(double e) {
        tt++; th[thn % 256] = e; thn++; lastThroat = false;
        if (tIn) {
            tDur++; if (e > tPk) tPk = e;
            if (e < tPk - tEnd) {
                tIn = false;
                boolean ok = tDur >= tMinD && tDur <= tMaxD;
                if (ok && sn == 0 && tPre > tPk - tQuiet) ok = false;      // el primero necesita tranquilidad antes
                if (ok && sn < 16) { sSt[sn] = tSt; sDur[sn] = tDur; sPk[sn] = tPk; sn++; } else sn = 0;
            } else if (tDur > tMaxD) { tIn = false; sn = 0; }            // sonido largo: voz, claxon…
            return;
        }
        double prev = thn > 4 ? Math.min(hb(1), Math.min(hb(2), hb(3))) : e;
        if (e > tbg + tOn && e - prev >= tRise) {
            if (sn > 0 && tt - sSt[sn - 1] < tGapMin) sn = 0;
            if (sn == 0) {
                if (thn < tPreN + 4) return;
                double m = -1e9; for (int k = 3; k < tPreN + 3; k++) m = Math.max(m, hb(k));
                tPre = m;
            }
            tIn = true; tSt = tt; tDur = 0; tPk = e; return;
        }
        if (e < tbg + tOn) tbg += (e > tbg ? 0.01 : 0.08) * (e - tbg);
        if (sn == 0) return;
        int lastEnd = sSt[sn - 1] + sDur[sn - 1];
        boolean fin = tt - sSt[sn - 1] > tGapMax;
        if (!fin && !(sn >= tNeed && tt - lastEnd >= tPost)) return;
        double top = -1e9; for (int i = 0; i < sn; i++) top = Math.max(top, sPk[i]);
        double after = -1e9; for (int k = 0; k < tPost; k++) after = Math.max(after, hb(k));
        boolean quiet = after <= top - tQuiet;
        if (!quiet && !fin) return;                                     // aún suena la cola: espera
        // golpes muy flojos no cuentan
        int n = 0; int[] st = new int[sn], du = new int[sn]; double[] pk = new double[sn];
        for (int i = 0; i < sn; i++) if (sPk[i] >= top - 15) { st[n] = sSt[i]; du[n] = sDur[i]; pk[n] = sPk[i]; n++; }
        sn = 0;
        if (n < tNeed || !quiet) return;
        int dMin = 999, dMax = 0; double pMin = 1e9, pMax = -1e9; int iMin = 999, iMax = 0;
        for (int i = 0; i < n; i++) {
            dMin = Math.min(dMin, du[i]); dMax = Math.max(dMax, du[i]); pMin = Math.min(pMin, pk[i]); pMax = Math.max(pMax, pk[i]);
            if (i > 0) { int iv = st[i] - st[i - 1]; iMin = Math.min(iMin, iv); iMax = Math.max(iMax, iv); }
        }
        if (dMax > dMin * tDurR || pMax - pMin > tPkR || iMax > iMin * tIvR) return;
        if (!paused && throatListener != null) { lastThroat = true; throatListener.onThroat(tt * 10L); }
    }

    void fft() {
        int n = N;
        for (int i = 1, j = 0; i < n; i++) {
            int bit = n >> 1;
            for (; (j & bit) != 0; bit >>= 1) j ^= bit;
            j ^= bit;
            if (i < j) { double t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t; }
        }
        for (int len = 2; len <= n; len <<= 1) {
            double ang = -2 * Math.PI / len, wr = Math.cos(ang), wi = Math.sin(ang);
            for (int i = 0; i < n; i += len) {
                double cr = 1, ci = 0;
                for (int k = 0; k < len / 2; k++) {
                    int a = i + k, b = i + k + len / 2;
                    double xr = re[b] * cr - im[b] * ci, xi = re[b] * ci + im[b] * cr;
                    re[b] = re[a] - xr; im[b] = im[a] - xi; re[a] += xr; im[a] += xi;
                    double t = cr * wr - ci * wi; ci = cr * wi + ci * wr; cr = t;
                }
            }
        }
    }

    double maxAround(int c, int w) {
        double m = Double.NEGATIVE_INFINITY;
        for (int i = Math.max(1, c - w); i <= Math.min(N / 2 - 1, c + w); i++) if (db[i] > m) m = db[i];
        return m;
    }

    void frame() {
        for (int i = 0; i < N; i++) { re[i] = ring[(pos + i) % N] * win[i]; im[i] = 0; }
        fft();
        for (int k = 0; k < N / 2; k++) {
            double mag = Math.hypot(re[k], im[k]) / N;
            smooth[k] = 0.15 * smooth[k] + 0.85 * mag;
            db[k] = 20 * Math.log10(smooth[k] + 1e-30);
        }
        double hz = (double) sr / N;
        int l = (int) Math.round(lo / hz), h = (int) Math.round(hi / hz), p = l;
        for (int i = l; i <= h; i++) if (db[i] > db[p]) p = i;
        double s = 0; int n = 0;
        for (int i = l; i <= h; i++) if (Math.abs(i - p) > 5) { s += Math.pow(10, db[i] / 10); n++; }
        double ratio = db[p] - 10 * Math.log10(s / n + 1e-30);
        double h2 = 2 * p < N / 2 - 3 ? db[p] - maxAround(2 * p, 3) : 99;
        double sub = db[p] - maxAround((int) Math.round(p / 2.0), 3), sub3 = db[p] - maxAround((int) Math.round(p / 3.0), 3);
        double a = db[p - 1], b = db[p], c = db[p + 1], den = a - 2 * b + c, off = den != 0 ? (a - c) / (2 * den) : 0;
        double f = (p + (Double.isFinite(off) ? off : 0)) * hz;
        boolean ok = db[p] > minDb && ratio >= ratioMin && h2 >= harmMin && sub >= subMin && sub3 >= subMin;
        lastOk = ok;
        // historial
        int idx = (hs + hn) % 256; ht[idx] = nowMs; hok[idx] = ok; hf[idx] = f;
        if (hn < 256) hn++; else hs = (hs + 1) % 256;
        while (hn > 0 && ht[hs] < nowMs - winMs) { hs = (hs + 1) % 256; hn--; }
        if (paused || hn == 0) return;
        // tras reconocer un silbido, espera a que pare (0,6 s sin silbar) para no contarlo dos veces
        if (waitQuiet) { for (int i = 0; i < hn; i++) { int j = (hs + i) % 256; if (hok[j] && ht[j] > nowMs - 600) return; } waitQuiet = false; }
        long span = nowMs - ht[hs];
        int good = 0; for (int i = 0; i < hn; i++) if (hok[(hs + i) % 256]) good++;
        if (span < winMs * 0.9 || good < hn * need) return;
        long best = 0, st = -1; int miss = 0;
        for (int i = 0; i < hn; i++) {
            int j = (hs + i) % 256;
            if (hok[j]) { if (st < 0) st = ht[j]; miss = 0; best = Math.max(best, ht[j] - st); }
            else if (st >= 0 && ++miss > 2) { st = -1; miss = 0; }
        }
        if (best < runMs) return;
        double[] fs = new double[good]; int g = 0;
        for (int i = 0; i < hn; i++) { int j = (hs + i) % 256; if (hok[j]) fs[g++] = hf[j]; }
        java.util.Arrays.sort(fs);
        if (fs[(int) (good * 0.9)] / fs[(int) (good * 0.1)] < spread) return;
        hn = 0; waitQuiet = true;
        if (listener != null) listener.onWhistle(nowMs);
    }
}
