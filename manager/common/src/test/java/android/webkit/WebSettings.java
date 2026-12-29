package android.webkit;

/** JVM stand-in for the android.jar stub, whose about ninety abstract methods keep a test from creating one: what a WebUI sets. */
public class WebSettings {
    private boolean javaScriptEnabled;
    private boolean domStorageEnabled;
    private boolean allowFileAccess;

    public boolean getJavaScriptEnabled() {
        return javaScriptEnabled;
    }

    public void setJavaScriptEnabled(boolean flag) {
        javaScriptEnabled = flag;
    }

    public boolean getDomStorageEnabled() {
        return domStorageEnabled;
    }

    public void setDomStorageEnabled(boolean flag) {
        domStorageEnabled = flag;
    }

    public boolean getAllowFileAccess() {
        return allowFileAccess;
    }

    public void setAllowFileAccess(boolean allow) {
        allowFileAccess = allow;
    }
}
