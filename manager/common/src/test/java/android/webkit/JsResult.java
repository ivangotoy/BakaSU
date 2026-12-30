package android.webkit;

/** JVM stand-in for the android.jar stub, whose final methods return nothing a test could see: keeps the first answer a page gets. */
public class JsResult {
    private String answer;

    protected final void answer(String text) {
        if (answer == null) answer = text;
    }

    /** "confirm", "cancel", the text of a prompt, or null while the page still waits. */
    public final String getAnswer() {
        return answer;
    }

    public void confirm() {
        answer("confirm");
    }

    public void cancel() {
        answer("cancel");
    }
}
