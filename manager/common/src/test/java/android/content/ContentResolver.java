package android.content;

import android.net.Uri;
import java.io.FileNotFoundException;
import java.io.InputStream;

/** JVM stand-in for the android.jar stub: openInputStream returns null like the stub, but a test can override it. */
public abstract class ContentResolver {
    public ContentResolver(Context context) {}

    public InputStream openInputStream(Uri uri) throws FileNotFoundException {
        return null;
    }
}
