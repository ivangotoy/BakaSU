package android.net;

/** JVM stand-in for the android.jar stub: parse() keeps scheme, authority, host and path (java.net.URI rules). */
public abstract class Uri implements Comparable<Uri> {
    public abstract String getScheme();

    public abstract String getHost();

    public abstract String getAuthority();

    public abstract String getPath();

    public static Uri parse(String uriString) {
        return new Parsed(java.net.URI.create(uriString), uriString);
    }

    @Override
    public int compareTo(Uri other) {
        return toString().compareTo(other.toString());
    }

    private static final class Parsed extends Uri {
        private final java.net.URI uri;
        private final String text;

        Parsed(java.net.URI uri, String text) {
            this.uri = uri;
            this.text = text;
        }

        @Override
        public String getScheme() {
            return uri.getScheme();
        }

        @Override
        public String getHost() {
            return uri.getHost();
        }

        @Override
        public String getAuthority() {
            return uri.getRawAuthority();
        }

        @Override
        public String getPath() {
            return uri.getRawPath();
        }

        @Override
        public String toString() {
            return text;
        }
    }
}
