package jp.kohaku.roomlink;

import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/** One AudioRecord across activity, background wake and RTC. Acquire only off the UI thread. */
final class MicLease implements AutoCloseable {
    private static final Semaphore available = new Semaphore(1, true);
    private boolean released;

    private MicLease() {}

    static MicLease acquire() throws InterruptedException {
        return available.tryAcquire(1500, TimeUnit.MILLISECONDS) ? new MicLease() : null;
    }

    @Override public synchronized void close() {
        if (!released) {
            released = true;
            available.release();
        }
    }
}
