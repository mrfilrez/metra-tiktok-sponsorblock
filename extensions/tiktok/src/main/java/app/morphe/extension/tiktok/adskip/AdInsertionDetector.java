package app.morphe.extension.tiktok.adskip;

import java.util.ArrayList;
import java.util.List;

/** Ranks short changes of timbre and loudness. Only the editor uses these suggestions. */
final class AdInsertionDetector {
    private static final int STEP = Landmarks.SAMPLE_RATE / 10;
    private static final int[] LAGS = {1, 2, 3, 5, 8, 13};
    private static final int DIM = LAGS.length + 1;

    static final class Cut {
        final int startMs, endMs;
        final double score;

        Cut(int start, int end, double score) {
            startMs = start * 100;
            endMs = end * 100;
            this.score = score;
        }
    }

    static List<Cut> find(short[] samples, int length) {
        int n = length / STEP;
        double[][] sum = new double[n + 1][DIM];
        for (int t = 0; t < n; t++) {
            int offset = t * STEP;
            double energy = 0;
            for (int i = 0; i < STEP; i++) {
                double x = samples[offset + i];
                energy += x * x;
            }
            double rms = Math.sqrt(energy / STEP);
            sum[t + 1][0] = sum[t][0] + Math.log1p(rms / 100);
            // Normalized short-lag correlations describe the spectrum independently of gain.
            for (int k = 0; k < LAGS.length; k++) {
                double cross = 0;
                for (int i = LAGS[k]; i < STEP; i++) {
                    cross += samples[offset + i] * (double) samples[offset + i - LAGS[k]];
                }
                sum[t + 1][k + 1] = sum[t][k + 1] + cross / (energy + STEP * 2500);
            }
        }
        List<Cut> ranked = new ArrayList<>();
        for (int a = 0; a <= n - 20; a++) {
            for (int b = a + 20; b <= Math.min(n, a + 100); b++) {
                int left = Math.max(0, a - 15), right = Math.min(n, b + 15);
                boolean before = a >= 8, after = n - b >= 8;
                if ((!before && a != 0) || (!after && b != n) || (!before && !after)) continue;
                if ((sum[b][0] - sum[a][0]) / (b - a) < 0.9) continue;
                double l = before ? distance(sum, left, a, a, b) : 0;
                double r = after ? distance(sum, a, b, b, right) : 0;
                double score = before && after
                        ? Math.min(l, r) - 0.45 * distance(sum, left, a, b, right)
                        : 0.65 * (l + r);
                // Prefer a clean cut over a gradual drift or an arbitrary slice of a longer change.
                if (before) score = Math.min(score, distance(sum, a - 5, a, a, a + 5));
                if (after) score = Math.min(score, distance(sum, b - 5, b, b, b + 5));
                if (score >= 0.55) ranked.add(new Cut(a, b, score));
            }
        }
        java.util.Collections.sort(ranked, (x, y) -> Double.compare(y.score, x.score));
        List<Cut> best = new ArrayList<>();
        outer: for (Cut cut : ranked) {
            for (Cut other : best) {
                if (other.startMs < cut.endMs && cut.startMs < other.endMs) continue outer;
            }
            best.add(cut);
            if (best.size() == 5) break;
        }
        return best;
    }

    private static double distance(double[][] s, int a, int b, int c, int d) {
        double total = 0;
        for (int k = 0; k < DIM; k++) {
            double delta = (s[b][k] - s[a][k]) / (b - a) - (s[d][k] - s[c][k]) / (d - c);
            total += delta * delta * (k == 0 ? 0.35 : 1);
        }
        return Math.sqrt(total);
    }
}
