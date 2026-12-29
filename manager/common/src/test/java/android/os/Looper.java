package android.os;

import java.util.concurrent.LinkedBlockingQueue;

/** JVM stand-in for the android.jar stub: the main looper has a thread of its own that runs posted work in order. */
public final class Looper {
    private static final Looper MAIN = new Looper();

    private final LinkedBlockingQueue<Runnable> queue = new LinkedBlockingQueue<>();
    private final Thread thread = new Thread(this::loop, "main-looper");

    private Looper() {
        thread.setDaemon(true);
        thread.start();
    }

    private void loop() {
        try {
            while (true) queue.take().run();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    boolean enqueue(Runnable work) {
        return queue.add(work);
    }

    public static Looper getMainLooper() { return MAIN; }

    public static Looper myLooper() { return Thread.currentThread() == MAIN.thread ? MAIN : null; }

    public Thread getThread() { return thread; }
}
