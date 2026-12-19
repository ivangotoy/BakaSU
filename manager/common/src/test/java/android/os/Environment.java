package android.os;

import java.io.File;

/** JVM stand-in for the android.jar stub: the public Downloads directory comes from a test system property. */
public class Environment {
    public static final String DIRECTORY_DOWNLOADS = "Download";

    public static File getExternalStoragePublicDirectory(String type) {
        return new File(System.getProperty("test.external.storage"), type);
    }
}
