package android.os;

/** JVM stand-in for the android.jar stub: posts to the stand-in {@link Looper}. */
public class Handler {
    private final Looper looper;

    public Handler(Looper looper) {
        this.looper = looper;
    }

    public final boolean post(Runnable work) {
        return looper.enqueue(work);
    }
}
