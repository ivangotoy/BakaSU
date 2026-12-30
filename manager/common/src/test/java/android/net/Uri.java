package android.net;

/** JVM stand-in for the android.jar stub: parse() keeps scheme, authority, host, path, query and fragment (java.net.URI rules). */
public abstract class Uri implements Comparable<Uri> {
    public static final Uri EMPTY = parse("");

    public abstract String getScheme();

    public abstract String getHost();

    public abstract String getAuthority();

    public abstract String getPath();

    public abstract String getLastPathSegment();

    public abstract String getQuery();

    public abstract String getFragment();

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
        public String getLastPathSegment() {
            String path = uri.getRawPath();
            if (path == null || path.isEmpty()) return null;
            return java.net.URI.create("/" + path.substring(path.lastIndexOf('/') + 1)).getPath().substring(1);
        }

        @Override
        public String getQuery() {
            return uri.getQuery();
        }

        @Override
        public String getFragment() {
            return uri.getFragment();
        }

        @Override
        public String toString() {
            return text;
        }
    }
}
