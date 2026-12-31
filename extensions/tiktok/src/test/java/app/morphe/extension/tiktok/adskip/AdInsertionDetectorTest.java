package app.morphe.extension.tiktok.adskip;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.Test;
import static org.junit.Assert.*;

public class AdInsertionDetectorTest {
    private static short[] signal(int start, int end) {
        short[] pcm = new short[20 * 8000];
        for (int i = 0; i < pcm.length; i++) {
            int hz = i >= start * 8 && i < end * 8 ? 1150 : 250;
            pcm[i] = (short) (5000 * Math.sin(2 * Math.PI * hz * i / 8000));
        }
        return pcm;
    }

    @Test public void detectsEqualVolumeChangesAtBothDurationLimits() {
        for (int duration : new int[]{2000, 4300, 10000}) {
            short[] pcm = signal(5200, 5200 + duration);
            AdInsertionDetector.Cut cut = AdInsertionDetector.find(pcm, pcm.length).get(0);
            assertEquals(5200, cut.startMs, 100);
            assertEquals(5200 + duration, cut.endMs, 100);
        }
    }

    @Test public void ignoresSilenceAndUnchangedSound() {
        short[] pcm = signal(0, 0);
        assertTrue(AdInsertionDetector.find(pcm, pcm.length).isEmpty());
        assertTrue(AdInsertionDetector.find(new short[40000], 40000).isEmpty());
    }

    private static AdInsertionDetector.VideoActivity overlay(int length, int from, int to) {
        AdInsertionDetector.VideoActivity video = new AdInsertionDetector.VideoActivity(length);
        // Non-monotone sample delivery, three frames per 100 ms.
        for (int ms = 0; ms < length / 8; ms += 100) {
            int size = ms >= from && ms < to ? 350 : 3500;
            video.add(ms * 1000L, size);
            video.add(ms * 1000L + 66000, size);
            video.add(ms * 1000L + 33000, size);
        }
        return video;
    }

    @Test public void overlayAloneCannotTriggerSuggestion() {
        short[] pcm = signal(0, 0);
        assertTrue(AdInsertionDetector.find(pcm, pcm.length, overlay(pcm.length, 7100, 11800)).isEmpty());
    }

    @Test public void pairedEditsFavorTheCompleteClipOverAnEarlierAudioChange() {
        short[] pcm = signal(2100, 5200);
        short[] other = signal(11100, 15600);
        System.arraycopy(other, 80000, pcm, 80000, 80000);
        // A brief return to the background sound inside the insert isn't the exit.
        System.arraycopy(pcm, 0, pcm, 13200 * 8, 300 * 8);
        AdInsertionDetector.Cut first = AdInsertionDetector.find(pcm, pcm.length,
                overlay(pcm.length, 11100, 15600)).get(0);
        assertEquals(11100, first.startMs, 100);
        assertEquals(15600, first.endMs, 100);
    }

    @Test public void missingVideoSamplesFallBackToSound() {
        short[] pcm = signal(3800, 7600);
        AdInsertionDetector.VideoActivity video = new AdInsertionDetector.VideoActivity(pcm.length);
        video.add(-1, 100);
        video.add(0, 900);
        video.add(Long.MAX_VALUE, 800);
        AdInsertionDetector.Cut cut = AdInsertionDetector.find(pcm, pcm.length, video).get(0);
        assertEquals(3800, cut.startMs, 100);
        assertEquals(7600, cut.endMs, 100);
    }

    @Test(expected = java.util.concurrent.CancellationException.class)
    public void closedEditorCancelsQueuedSearch() {
        AdInsertionDetector.find(new short[8000], 8000, null, new java.util.concurrent.atomic.AtomicBoolean(true));
    }

    /**
     * Mimic a banner shown over a longer part of the video than the audible ad.
     * The narration changes at the banner boundaries too, then a distinctly
     * louder and different spoken passage has a short quiet tail.
     */
    private static short[] nestedSpeech() {
        short[] pcm = new short[24 * 8000];
        java.util.Random random = new java.util.Random(17);
        for (int i = 0; i < pcm.length; i++) {
            double t = i / 8000.0;
            int hz = t < 7 || t >= 16 ? 240 : t < 10 ? 330 : t < 14.3 ? 650 : 330;
            double env = 0.65 + 0.35 * Math.sin(2 * Math.PI * 3 * t);
            double amp = t >= 10 && t < 14.3 ? 6500 : 4000;
            double x = amp * env * (Math.sin(2*Math.PI*hz*t) + 0.4*Math.sin(4*Math.PI*hz*t))
                    + 110 * (random.nextDouble() - 0.5);
            if (t >= 14.0 && t < 14.28) x = 0;
            if (t >= 9.86 && t < 10.0) x *= 0.05;
            pcm[i] = (short) x;
        }
        return pcm;
    }

    @Test public void longOverlayDoesNotDefineTheAudibleAdBoundaries() {
        short[] pcm = nestedSpeech();
        java.util.List<AdInsertionDetector.Cut> cuts = AdInsertionDetector.find(pcm, pcm.length,
                overlay(pcm.length, 7000, 16000));
        assertEquals(10000, cuts.get(0).startMs, 200);
        assertEquals(14300, cuts.get(0).endMs, 200);
        assertTrue(cuts.size() >= 2);
        assertTrue(cuts.get(1).endMs - cuts.get(1).startMs > 8000);
    }

    @Test public void distinctSpeechAndQuietTailWorkWithoutVideo() {
        short[] pcm = nestedSpeech();
        AdInsertionDetector.Cut first = AdInsertionDetector.find(pcm, pcm.length).get(0);
        assertEquals(10000, first.startMs, 200);
        assertEquals(14300, first.endMs, 200);
        first = AdInsertionDetector.find(pcm, pcm.length, null, 12000, null).get(0);
        assertEquals(10000, first.startMs, 200);
        assertEquals(14300, first.endMs, 200);
    }

    @Test public void playheadAloneCannotInventAnAd() {
        short[] pcm = signal(0, 0);
        assertTrue(AdInsertionDetector.find(pcm, pcm.length, null, 10000, null).isEmpty());
        assertTrue(AdInsertionDetector.find(new short[80000], 80000, null, 4000, null).isEmpty());
    }

    @Test public void previewContainsOnlySelectedSamples() {
        short[] pcm = signal(2000, 4200);
        byte[] data = AdPreview.wav(pcm, pcm.length, 2000, 4200);
        ByteBuffer clip = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
        assertEquals(8000, clip.getInt(24));
        assertEquals(35200, clip.getInt(40));
        assertEquals(35244, data.length);
        clip.position(44);
        for (int i = 16000; i < 33600; i++) assertEquals(pcm[i], clip.getShort());
        assertNull(AdPreview.wav(pcm, pcm.length, 2000, 21000));
    }
}
