package app.morphe.extension.tiktok.adskip;

import android.content.SharedPreferences;

/** Local metadata only. A server ID alone doesn't prove that a mark is public. */
final class AdPublication {
    enum State {
        LOCAL("Only on this device"), QUEUED("Waiting to upload"), REVIEW("Awaiting review"),
        PUBLIC("Published"), MATCHED("In the shared base"), DUPLICATE("Duplicate"), HIDDEN("Hidden by the server"),
        REJECTED("Rejected by the server"), FAILED("Upload failed"), UNKNOWN("Status unknown");

        final String label;
        State(String label) { this.label = label; }
    }

    final State state;
    final int number;

    AdPublication(State state, int number) {
        this.state = state;
        this.number = Math.max(0, number);
    }

    static String key(AdSegment s) {
        return "publication_" + s.id + "_" + s.createdAt;
    }

    static AdPublication read(AdSegment s) {
        SharedPreferences prefs = AdSkipPrefs.get();
        String saved = prefs == null ? null : prefs.getString(key(s), null);
        if (saved != null) {
            int split = saved.indexOf(':');
            if (split > 0) {
                try {
                    return new AdPublication(State.valueOf(saved.substring(0, split)),
                            Integer.parseInt(saved.substring(split + 1)));
                } catch (IllegalArgumentException ignored) { }
            }
        }
        return new AdPublication(s.sharedServerId == null ? State.LOCAL : State.UNKNOWN, 0);
    }

    void save(AdSegment s) {
        SharedPreferences prefs = AdSkipPrefs.get();
        if (prefs != null) prefs.edit().putString(key(s), state.name() + ":" + number).apply();
    }

    static void forget(AdSegment s) {
        SharedPreferences prefs = AdSkipPrefs.get();
        if (prefs != null) prefs.edit().remove(key(s)).apply();
    }

    static AdPublication response(int code, boolean pending, boolean duplicate, int number) {
        if (code == 200 || code == 201) {
            return new AdPublication(pending ? State.REVIEW : duplicate ? State.DUPLICATE
                    : code == 201 ? State.PUBLIC : State.UNKNOWN, number);
        }
        if (code == 409) return new AdPublication(State.HIDDEN, 0);
        if (code == 400 || code == 403 || code == 413 || code == 422) return new AdPublication(State.REJECTED, 0);
        return new AdPublication(State.FAILED, 0);
    }

    AdPublication synced(boolean hidden, int num) {
        State next;
        if (hidden) next = State.HIDDEN;
        else if (state == State.DUPLICATE) next = State.DUPLICATE;
        else if (state == State.REVIEW || state == State.PUBLIC) next = State.PUBLIC;
        else next = State.MATCHED;
        return new AdPublication(next, num > 0 ? num : number);
    }
}
