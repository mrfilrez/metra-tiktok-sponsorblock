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
