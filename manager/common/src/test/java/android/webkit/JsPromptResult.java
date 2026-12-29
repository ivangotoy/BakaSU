package android.webkit;

/** JVM stand-in for the android.jar stub, see JsResult. */
public class JsPromptResult extends JsResult {
    public void confirm(String result) {
        answer(result);
    }
}
