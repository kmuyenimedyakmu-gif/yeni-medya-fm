package tr.edu.kmu.yenimedyafm;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Uygulama genelinde çalma durumu ve şarkı bilgisi. Tüm çağrılar ana iş parçacığından yapılır. */
final class RadioState {

    static final int IDLE = 0;
    static final int LOADING = 1;
    static final int PLAYING = 2;
    static final int ERROR = 3;

    interface Listener {
        void onStatusChanged(int status);
        void onTrackChanged(String rawTitle);
        /** Uyku zamanlayıcısının bitiş anı (System.currentTimeMillis), kapalıysa 0. */
        default void onSleepChanged(long endAt) {}
    }

    private static final List<Listener> LISTENERS = new CopyOnWriteArrayList<>();
    private static int status = IDLE;
    private static String track = "";
    private static long sleepEnd = 0L;
    static volatile float volume = 0.78f;

    private RadioState() {}

    static int status() { return status; }

    static String track() { return track; }

    static long sleepEnd() { return sleepEnd; }

    static void setSleepEnd(long endAt) {
        if (sleepEnd == endAt) return;
        sleepEnd = endAt;
        for (Listener l : LISTENERS) l.onSleepChanged(endAt);
    }

    static String statusName(int s) {
        switch (s) {
            case LOADING: return "loading";
            case PLAYING: return "playing";
            case ERROR: return "error";
            default: return "idle";
        }
    }

    static void setStatus(int s) {
        if (status == s) return;
        status = s;
        for (Listener l : LISTENERS) l.onStatusChanged(s);
    }

    static void setTrack(String raw) {
        if (raw == null) return;
        raw = raw.trim();
        if (raw.isEmpty() || raw.equals(track)) return;
        track = raw;
        for (Listener l : LISTENERS) l.onTrackChanged(raw);
    }

    /** "Sanatçı - Şarkı" biçimindeki yayın başlığını {şarkı, sanatçı} olarak ayırır. */
    static String[] split(String raw) {
        if (raw == null || raw.isEmpty()) return new String[] {"Yeni Medya FM", "Online Radyo"};
        int i = raw.indexOf(" - ");
        if (i > 0) return new String[] {raw.substring(i + 3).trim(), raw.substring(0, i).trim()};
        return new String[] {raw, "Yeni Medya FM"};
    }

    static void addListener(Listener l) { LISTENERS.add(l); }

    static void removeListener(Listener l) { LISTENERS.remove(l); }
}
