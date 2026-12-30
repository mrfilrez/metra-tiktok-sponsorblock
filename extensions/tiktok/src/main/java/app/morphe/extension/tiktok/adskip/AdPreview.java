package app.morphe.extension.tiktok.adskip;

import android.content.Context;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.Comparator;

/** Local mono WAV clips. No clip is included in the database, export or upload. */
final class AdPreview {
    private static final int RATE = Landmarks.SAMPLE_RATE;
    private static final int MAX_CACHED = 64;
    private static final String DIRECTORY = "metra-ad-previews";

    private static File file(Context context, AdSegment segment, boolean saved) {
        File root = saved ? context.getNoBackupFilesDir() : context.getCacheDir();
        return new File(new File(root, DIRECTORY), segment.id + "-" + segment.createdAt + ".wav");
    }

    static File lookup(Context context, AdSegment segment) {
        File saved = file(context, segment, true);
        return saved.isFile() ? saved : file(context, segment, false);
    }

    static byte[] wav(short[] samples, int length, long start, long end) {
        if (start < 0 || start >= end || end > length * 1000L / RATE || end - start > 33000) return null;
        int from = (int) (start * RATE / 1000), to = (int) (end * RATE / 1000);
        int bytes = (to - from) * 2;
        ByteBuffer out = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN);
        out.putInt(0x46464952).putInt(36 + bytes).putInt(0x45564157); // RIFF, WAVE
        out.putInt(0x20746d66).putInt(16).putShort((short) 1).putShort((short) 1);
        out.putInt(RATE).putInt(RATE * 2).putShort((short) 2).putShort((short) 16);
        out.putInt(0x61746164).putInt(bytes);
        out.asShortBuffer().put(samples, from, to - from);
        return out.array();
    }

    static synchronized void write(Context context, AdSegment segment, byte[] data, boolean saved) {
        if (data == null || !AdSegmentStore.all().contains(segment)) return;
        File target = file(context, segment, saved);
        File dir = target.getParentFile();
        if (!dir.isDirectory() && !dir.mkdirs()) return;
        File temp = new File(dir, "clip.tmp");
        try {
            try (FileOutputStream stream = new FileOutputStream(temp)) {
                stream.write(data);
            }
            if (!temp.renameTo(target)) return;
            if (!saved) {
                File[] files = dir.listFiles((folder, name) -> name.endsWith(".wav"));
                if (files == null || files.length <= MAX_CACHED) return;
                Arrays.sort(files, Comparator.comparingLong(File::lastModified));
                for (int i = 0; i < files.length - MAX_CACHED; i++) files[i].delete();
            }
        } catch (IOException ignored) {
            // Preview storage is optional. Never interrupt matching or submission.
        } finally {
            temp.delete();
        }
    }

    static synchronized void remove(Context context, AdSegment segment) {
        file(context, segment, true).delete();
        file(context, segment, false).delete();
    }

    static synchronized void clear(Context context) {
        for (File root : new File[]{context.getNoBackupFilesDir(), context.getCacheDir()}) {
            File[] clips = new File(root, DIRECTORY).listFiles();
            if (clips != null) for (File clip : clips) clip.delete();
        }
    }
}
