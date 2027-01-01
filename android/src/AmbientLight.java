package jp.kohaku.roomlink;

/** Only the standby UI follows this sensor. Android controls the panel brightness. */
final class AmbientLight {
    private static final float DARK_LUX = 1f;
    private static final float LIGHT_LUX = 4f;
    private static final long ENTER_MS = 10_000;
    private static final long LEAVE_MS = 2_000;

    private float lux = -1f;
    private boolean dark;
    private long since = -1;

    synchronized void reset() {
        lux = -1f;
        dark = false;
        since = -1;
    }

    synchronized void observe(float value, long now) {
        if (!Float.isFinite(value) || value < 0f) {
            reset();
            return;
        }
        lux = value;
        boolean changing = dark ? value >= LIGHT_LUX : value <= DARK_LUX;
        if (!changing) since = -1;
        else if (since < 0) since = now;
        isDark(now);
    }

    // Many light sensors only report changes. The standby clock ticks even at constant lux.
    synchronized boolean isDark(long now) {
        if (since >= 0 && now - since >= (dark ? LEAVE_MS : ENTER_MS)) {
            dark = !dark;
            since = -1;
        }
        return dark;
    }

    synchronized int lux() {
        return Math.round(lux);
    }
}
