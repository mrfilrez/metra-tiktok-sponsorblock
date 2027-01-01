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
        return find(samples, length, video, -1, cancel);
    }

    /** The playback position is only a hint, never a required part of a candidate. */
    static List<Cut> find(short[] samples, int length, VideoActivity video, long hintMs, AtomicBoolean cancel) {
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
        // Video compression can flag a whole static overlay, including ordinary narration
        // before and after a short prerecorded read. Keep the broad candidate as a fallback,
        // but look for a distinct spoken insert inside it rather than treating its edges
        // as sound boundaries. The opening playhead helps when the user caught the ad live.
        Cut broad = best.isEmpty() ? null : best.get(0);
        Cut inner = null;
        if (broad != null && video != null && broad.endMs - broad.startMs >= 6500
                && video.evidence(broad.startMs / 100, broad.endMs / 100) > 0.35) {
            AudioProfile profile = new AudioProfile(samples, n, levels, cancel);
            inner = profile.refine(broad, hintMs, cancel);
            if (inner == null) inner = profile.refineGlobal(cancel);
        } else if (hintMs >= 1500 && hintMs < n * 100L - 1000) {
            // On audio-only posts (or sparse video tracks), where the user opened
            // the editor is a useful local search window. Other candidates remain
            // available if the hint is off or the person opened after the ad.
            int at = (int) (hintMs / 100);
            Cut neighborhood = new Cut(Math.max(0, at - 65), Math.min(n, at + 50), 0);
            AudioProfile profile = new AudioProfile(samples, n, levels, cancel);
            inner = profile.refine(neighborhood, hintMs, cancel);
            if (inner == null) inner = profile.refineGlobal(cancel);
        } else {
            // With neither a reliable overlay nor a playhead, require a strong
            // quiet seam before elevating a spectral-only suggestion.
            AudioProfile profile = new AudioProfile(samples, n, levels, cancel);
            inner = profile.refineGlobal(cancel);
        }
        if (inner != null) {
            // Preserve materially different boundary proposals, but not tiny
            // variations that would waste an editor choice.
            for (int i = best.size() - 1; i >= 0; i--) {
                Cut c = best.get(i);
                if (Math.abs(c.startMs - inner.startMs) < 350
                        && Math.abs(c.endMs - inner.endMs) < 350) best.remove(i);
            }
            best.add(0, inner);
            // Keep the three baseline suggestions as fallbacks: a spectral hit
            // can be a normal scene cut and should not hide the actual ad.
            if (best.size() > 4) best.remove(best.size() - 1);
        }
        return best;
    }

    /**
     * Small CPU-only spectral profile. Ten frequency bands describe timbre separately
     * from loudness. Cepstral coefficients summarize the shape (not the words or voice ID).
     * Normalize by within-video median absolute deviation so quiet and loud creators
     * get comparable change scores. No model, network request, or PCM persistence.
     */
    private static final class AudioProfile {
        private static final int FFT_SIZE = 256, PARTS = 5;
        private static final int[] BANDS = {0,125,250,400,600,900,1300,1800,2500,3500,4001};
        private static final int PROFILE_DIM = 12;
        private final int n;
        private final double[][] prefix;
        private final double[] edge, quiet;
        private final double[] levels;

        AudioProfile(short[] samples, int n, double[] levels, AtomicBoolean cancel) {
            this.n = n;
            this.levels = levels;
            double[][] data = new double[n][PROFILE_DIM];
            Landmarks.Fft fft = new Landmarks.Fft(FFT_SIZE);
            float[] re = new float[FFT_SIZE], im = new float[FFT_SIZE];
            int partSize = STEP / PARTS;
            double[] window = new double[partSize];
            for (int i = 0; i < partSize; i++) window[i] = 0.5 - 0.5 * Math.cos(2 * Math.PI * i / (partSize - 1));
            int[] bandOf = new int[FFT_SIZE / 2 + 1];
            for (int k = 0, band = 0; k < bandOf.length; k++) {
                double hz = k * (double) Landmarks.SAMPLE_RATE / FFT_SIZE;
                while (band + 1 < BANDS.length - 1 && hz >= BANDS[band + 1]) band++;
                bandOf[k] = band;
            }
            double[][] cepstrum = new double[9][10];
            for (int k = 0; k < 9; k++)
                for (int b = 0; b < 10; b++)
                    cepstrum[k][b] = Math.sqrt(0.2) * Math.cos(Math.PI * (k + 1) * (b + 0.5) / 10);
            double[] bands = new double[10];
            for (int t = 0; t < n; t++) {
                if ((t & 31) == 0) Landmarks.checkCancelled(cancel);
                for (int part = 0; part < PARTS; part++) {
                    java.util.Arrays.fill(re, 0); java.util.Arrays.fill(im, 0);
                    java.util.Arrays.fill(bands, 0);
                    int from = t * STEP + part * partSize;
                    double energy = 0, peak = 0;
                    int crossings = 0;
                    for (int i = 0; i < partSize; i++) {
                        double x = samples[from + i];
                        re[i] = (float) (x * window[i]);
                        energy += x * x;
                        peak = Math.max(peak, Math.abs(x));
                        if (i > 0 && (x < 0) != (samples[from + i - 1] < 0)) crossings++;
                    }
                    double rms = Math.sqrt(energy / partSize);
                    data[t][0] += Math.log1p(rms / 100) / PARTS;
                    data[t][1] += Math.log1p(peak / (rms + 1)) / PARTS;
                    data[t][2] += crossings / (double) (partSize - 1) / PARTS;
                    fft.transform(re, im);
                    for (int k = 0; k < bandOf.length; k++) {
                        bands[bandOf[k]] += re[k] * (double) re[k] + im[k] * (double) im[k];
                    }
                    double avg = 0;
                    for (int b = 0; b < 10; b++) { bands[b] = Math.log(Math.max(1, bands[b])); avg += bands[b] / 10; }
                    for (int k = 0; k < 9; k++)
                        for (int b = 0; b < 10; b++)
                            data[t][k + 3] += cepstrum[k][b] * (bands[b] - avg) / PARTS;
                }
            }
            prefix = new double[n + 1][PROFILE_DIM];
            double[] col = new double[n];
            for (int k = 0; k < PROFILE_DIM; k++) {
                for (int t = 0; t < n; t++) col[t] = data[t][k];
                java.util.Arrays.sort(col);
                double median = col[n / 2];
                for (int t = 0; t < n; t++) col[t] = Math.abs(data[t][k] - median);
                java.util.Arrays.sort(col);
                double floor = k == 0 ? 0.15 : k == 1 ? 0.04 : k == 2 ? 0.015 : 0.1;
                double scale = Math.max(floor, 1.4826 * col[n / 2]);
                for (int t = 0; t < n; t++)
                    prefix[t + 1][k] = prefix[t][k] + (data[t][k] - median) / scale;
            }
            edge = new double[n + 1]; quiet = new double[n + 1];
            double[] local = new double[61];
            for (int t = 10; t <= n - 10; t++) {
                if ((t & 63) == 0) Landmarks.checkCancelled(cancel);
                edge[t] = (distance(t-5,t,t,t+5) + distance(t-10,t,t,t+10)) / 2;
                int at = t * PARTS;
                for (int j = 0; j < local.length; j++) local[j] = levels[at - 30 + j];
                java.util.Arrays.sort(local);
                double low = Double.POSITIVE_INFINITY;
                for (int i = at - 6; i <= at + 6; i++)
                    low = Math.min(low, (levels[i-1] + levels[i] + levels[i+1]) / 3);
                quiet[t] = Math.max(0, Math.min(2, (local[45] - low - 12) / 20));
            }
        }
        double distance(int a,int b,int c,int d) {
            double total = 0;
            for (int k = 0; k < PROFILE_DIM; k++) {
                double v = (prefix[b][k] - prefix[a][k]) / (b - a) - (prefix[d][k] - prefix[c][k]) / (d - c);
                total += v * v;
            }
            return Math.sqrt(total / PROFILE_DIM);
        }
        Cut refine(Cut broad, long hintMs, AtomicBoolean cancel) {
            int from = Math.max(15, broad.startMs / 100 + 2);
            int to = Math.min(n - 15, broad.endMs / 100 - 2);
            int center = (from + to) / 2;
            if (hintMs >= from * 100L && hintMs <= to * 100L) center = (int) (hintMs / 100);
            int max = Math.min(70, (int) ((to - from) * 0.78));
            return refineCandidates(from, to, center, max, false, cancel);
        }
        Cut refineGlobal(AtomicBoolean cancel) {
            return refineCandidates(15, n - 15, -1, 70, true, cancel);
        }
        private Cut refineCandidates(int from, int to, int center, int max, boolean requireQuietEnd,
                AtomicBoolean cancel) {
            double bestScore = 0; int start = -1, end = -1;
            // A separate spectral pass proposes a crisp speech interval. On a
            // full-video search, insist on a quiet end seam to avoid promoting
            // ordinary short changes in speech alone.
            for (int a = from; (center < 0 || a <= center) && a + 30 <= to; a++) {
                if ((a & 31) == 0) Landmarks.checkCancelled(cancel);
                for (int b = Math.max(center, a + 30); b <= Math.min(to, a + max); b++) {
                    if (requireQuietEnd && quiet[b] < 1.2) continue;
                    if (edge[a] < 0.55 || edge[b] < 0.55) continue;
                    double l = distance(a-15,a,a,b), r = distance(a,b,b,b+15);
                    if (Math.min(l,r) < 0.42) continue;
                    double score = 0.65*Math.min(l,r)+0.35*Math.max(l,r)+0.6*Math.min(edge[a],edge[b])
                            +0.15*Math.max(edge[a],edge[b])-0.15*distance(a-15,a,b,b+15)
                            +0.28*(quiet[a]+quiet[b])-0.008*(b-a);
                    if (score > bestScore) { bestScore = score; start = a; end = b; }
                }
            }
            if (start < 0 || bestScore < 1.5) return null;
            // If a voice stops with a distinctive low tail, include its trailing
            // quiet/fade up to the next recovery (bounded to 400 ms).
            int refinedEnd = end;
            if (quiet[end] >= 1.2) {
                double low = Double.POSITIVE_INFINITY;
                int at = end * PARTS;
                for (int i = at-5; i <= at+5; i++) low = Math.min(low, levels[i]);
                for (int i = at; i <= Math.min(at+20, levels.length-3); i++) {
                    if (levels[i] > low+24 && levels[i+1] > low+24 && levels[i+2] > low+24 && i>=at+3) {
                        refinedEnd = Math.min(to, (i+4)/5 + 1);
                        break;
                    }
                }
            }
            return new Cut(start,refinedEnd,bestScore);
        }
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
