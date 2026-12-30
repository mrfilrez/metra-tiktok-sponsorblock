package app.morphe.extension.tiktok.adskip;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/** Editor-only ranking of changes in sound, optionally supported by video edits. */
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

    /** Coarse video activity from the compressed frame sizes, without decoding frames.
     * Bucket by presentation timestamp because samples can arrive in decode order. */
    static final class VideoActivity {
        private final int[] counts;
        private final double[] sizes, peaks;
        private final double[] prefix, spike;

        VideoActivity(int length) {
            int n = length / STEP;
            counts = new int[n];
            sizes = new double[n];
            peaks = new double[n];
            prefix = new double[n + 1];
            spike = new double[n + 1];
        }

        void add(long timeUs, long bytes) {
            if (timeUs < 0 || timeUs / 100_000 >= counts.length || bytes <= 0) return;
            int t = (int) (timeUs / 100_000);
            double size = Math.log1p(bytes);
            sizes[t] += size;
            counts[t]++;
            peaks[t] = Math.max(peaks[t], size);
        }

        boolean prepare() {
            int missing = 0;
            double previous = 0;
            for (int t = 0; t < counts.length; t++) {
                // Avoid interpreting a missing sample as a freeze. Fall back to audio
                // on a sparse track or if audio and video don't cover the same timeline.
                if (counts[t] != 0) previous = sizes[t] / counts[t];
                else if (t == 0 || counts[t - 1] == 0 || ++missing > counts.length / 20) return false;
                prefix[t + 1] = prefix[t] + previous;
            }
            for (int t = 10; t + 10 <= counts.length; t++) {
                double peak = 0;
                for (int j = t - 3; j <= t + 3; j++) {
                    peak = Math.max(peak, peaks[j] - 0.1 * Math.abs(j - t));
                }
                double background = Math.max(mean(t - 10, t - 1), mean(t + 2, t + 10));
                spike[t] = Math.min(2, Math.max(0, peak - background - 1.5));
            }
            return true;
        }

        private double mean(int start, int end) {
            return (prefix[end] - prefix[start]) / (end - start);
        }

        double evidence(int a, int b) {
            if (a < 10 || b + 10 > counts.length) return 0;
            // A static graphic over moving footage often lowers the frame budget on both sides.
            // Compare against this video's neighbours, never an absolute bitrate or resolution.
            double in = mean(a + 1, b);
            double before = mean(Math.max(0, a - 15), a);
            double after = mean(b, Math.min(counts.length, b + 15));
            double drop = Math.min(before, after) - in;
            double left = mean(a - 10, a) - mean(a + 1, a + 9);
            double right = mean(b, b + 10) - mean(b - 8, b);
            if (drop <= 0 || Math.min(left, right) <= 0) return 0;
            return Math.min(2.5, 0.85 * drop + 0.3 * Math.min(left, right) + 0.1 * Math.max(left, right)
                    + 0.2 * (spike[a] + spike[b]));
        }
    }

    static List<Cut> find(short[] samples, int length) {
        return find(samples, length, null);
    }

    static List<Cut> find(short[] samples, int length, VideoActivity video) {
        return find(samples, length, video, null);
    }

    static List<Cut> find(short[] samples, int length, VideoActivity video, AtomicBoolean cancel) {
        Landmarks.checkCancelled(cancel);
        int n = length / STEP;
        if (n < 28) return java.util.Collections.emptyList();
        if (video != null && !video.prepare()) video = null;
        double[][] sum = new double[n + 1][DIM];
        // Five short RMS measurements per 100 ms tick preserve pauses between syllables.
        double[] levels = new double[n * 5];
        for (int t = 0; t < n; t++) {
            if ((t & 31) == 0) Landmarks.checkCancelled(cancel);
            int offset = t * STEP;
            double energy = 0;
            for (int part = 0; part < 5; part++) {
                double power = 0;
                int from = offset + part * (STEP / 5);
                for (int i = from; i < from + STEP / 5; i++) {
                    double x = samples[i];
                    power += x * x;
                }
                energy += power;
                levels[t * 5 + part] = 10 * Math.log10(1 + power / (STEP / 5));
            }
            double rms = Math.sqrt(energy / STEP);
            sum[t + 1][0] = sum[t][0] + Math.log1p(rms / 100);
            for (int k = 0; k < LAGS.length; k++) {
                double cross = 0;
                for (int i = LAGS[k]; i < STEP; i++) {
                    cross += samples[offset + i] * (double) samples[offset + i - LAGS[k]];
                }
                sum[t + 1][k + 1] = sum[t][k + 1] + cross / (energy + STEP * 2500);
            }
        }

        Landmarks.checkCancelled(cancel);
        double[] sorted = levels.clone();
        java.util.Arrays.sort(sorted);
        double loud = sorted[sorted.length * 4 / 5] - 1;
        int[] active = new int[n + 1];
        double[] edge = new double[n + 1];
        for (int t = 0; t < n; t++) {
            active[t + 1] = active[t];
            for (int j = 0; j < 5; j++) if (levels[t * 5 + j] >= loud) active[t + 1]++;
            if (t < 8 || n - t < 8) continue;
            int w = Math.min(10, Math.min(t, n - t));
            edge[t] = (distance(sum, t - 5, t, t, t + 5) + distance(sum, t - w, t, t, t + w)) / 2;
        }

        List<Cut> ranked = new ArrayList<>();
        for (int a = 0; a <= n - 20; a++) {
            if ((a & 31) == 0) Landmarks.checkCancelled(cancel);
            if (a != 0 && edge[a] < 0.2) continue;
            int bestEnd = -1;
            double bestScore = 0;
            for (int b = a + 20; b <= Math.min(n, a + 100); b++) {
                if ((b != n && edge[b] < 0.2) || (a == 0 && b == n)) continue;
                if ((sum[b][0] - sum[a][0]) / (b - a) < 0.9) continue;
                int left = Math.max(0, a - 15), right = Math.min(n, b + 15);
                double l = a > 0 ? distance(sum, left, a, a, b) : 0;
                double r = b < n ? distance(sum, a, b, b, right) : 0;
                double score;
                if (a == 0 || b == n) {
                    score = 0.65 * Math.min(l + r, edge[a] + edge[b]);
                } else {
                    // Both seams matter. A new speaker or scene may follow the inserted clip.
                    score = 0.7 * Math.min(l, r) + 0.3 * Math.max(l, r)
                            - 0.3 * distance(sum, left, a, b, right) + 0.5 * Math.min(edge[a], edge[b]);
                    if (video != null) {
                        // Full visual weight requires at least one loud 20 ms window per
                        // 100 ms on average. A quiet game menu is weak evidence on its own.
                        double activity = Math.min(1, (double) (active[b] - active[a]) / (b - a));
                        score += video.evidence(a, b) * (0.3 + 0.85 * activity);
                    }
                }
                if (score > bestScore) {
                    bestScore = score;
                    bestEnd = b;
                }
            }
            if (bestScore < 0.9) continue;
            int start = pause(levels, a, false);
            int end = pause(levels, bestEnd, true);
            if (end - start < 20 || end - start > 100) {
                start = a;
                end = bestEnd;
            }
            ranked.add(new Cut(start, end, bestScore));
        }
        java.util.Collections.sort(ranked, (x, y) -> Double.compare(y.score, x.score));
        List<Cut> best = new ArrayList<>();
        outer: for (Cut cut : ranked) {
            if (cut.score < ranked.get(0).score * 0.75) break;
            for (Cut other : best) {
                if (other.startMs < cut.endMs && cut.startMs < other.endMs) continue outer;
            }
            best.add(cut);
            if (best.size() == 3) break;
        }
        return best;
    }

    // Snap to a nearby 60 ms dip. Require a recovery on both sides so fades and
    // steady sounds keep their original boundaries. Leave a short tail after the last word.
    private static int pause(double[] levels, int tick, boolean end) {
        int at = tick * 5;
        if (at == 0 || at == levels.length) return tick;
        double best = 4;
        int result = tick;
        for (int i = at - 13; i <= at + 13; i++) {
            if (i < 11 || i + 11 > levels.length) continue;
            double quiet = (levels[i - 1] + levels[i] + levels[i + 1]) / 3;
            double before = 0, after = 0;
            for (int j = 3; j <= 10; j++) {
                before += levels[i - j];
                after += levels[i + j];
            }
            double score = Math.min(before, after) / 8 - quiet - 0.15 * Math.abs(i - at);
            if (score > best) {
                best = score;
                // Middle of window i is at i + 0.5. Round to 100 ms and
                // leave an extra 60 ms on the way out.
                result = (i + (end ? 6 : 3)) / 5;
            }
        }
        return result;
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
