package pt.arquivo.imagesearch.indexing.utils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.DateTimeException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * The per-capture fields of the pages collection: <code>surtTimestampCollection</code>, <code>capturedTimestamps</code>,
 * <code>attributeHashDay</code> and <code>surtDomains</code>. A capture is a (SURT, timestamp, collection).
 * <p>
 * The format is described in <code>pages/capture-fields-contract.md</code> of arquivo-solr-tools, and checked against its
 * test vectors (<code>capture-fields-test-vectors.json</code>); the page-search-api builds its queries with the same
 * rules, so changes here must be made there too.
 */
public final class CaptureFields {

    /** A document keeps about this many captures (update-script.js has the other half of the rule). */
    public static final int MAX_CAPTURES = 100;

    /** Days since 1970-01-01 that fit in the 16 bits of an attributeHashDay value. */
    public static final int MAX_DAY = (1 << 16) - 1;

    private CaptureFields() {
    }

    /** One capture of a document. */
    public static final class Capture {
        public final String surt;
        /** 14 digits, yyyyMMddHHmmss, UTC */
        public final String timestamp;
        public final String collection;

        public Capture(String surt, String timestamp, String collection) {
            this.surt = surt;
            this.timestamp = timestamp;
            this.collection = collection;
        }

        /**
         * Parses an entry of {@link pt.arquivo.imagesearch.indexing.data.TextDocumentData#getUrlTimestamp()},
         * <code>collection/timestamp/surt</code>. The collection and the timestamp never contain a "/", the SURT does.
         *
         * @return the capture, or null for an entry that is not of that form
         */
        public static Capture fromUrlTimestamp(String entry) {
            int first = entry.indexOf('/');
            int second = first < 0 ? -1 : entry.indexOf('/', first + 1);
            if (first <= 0 || second < 0)
                return null;
            return new Capture(entry.substring(second + 1), entry.substring(first + 1, second), entry.substring(0, first));
        }
    }

    /**
     * The captures to export for a document: at most {@link #MAX_CAPTURES}, the oldest first.
     *
     * @param urlTimestamps entries of the form <code>collection/timestamp/surt</code>
     */
    public static List<Capture> select(Collection<String> urlTimestamps) {
        List<Capture> captures = new ArrayList<>();
        for (String entry : urlTimestamps) {
            Capture capture = Capture.fromUrlTimestamp(entry);
            if (capture != null && isTimestamp(capture.timestamp))
                captures.add(capture);
        }
        Collections.sort(captures, new Comparator<Capture>() {
            @Override
            public int compare(Capture a, Capture b) {
                int byTimestamp = a.timestamp.compareTo(b.timestamp);
                if (byTimestamp != 0)
                    return byTimestamp;
                int bySurt = a.surt.compareTo(b.surt);
                return bySurt != 0 ? bySurt : a.collection.compareTo(b.collection);
            }
        });
        return captures.size() > MAX_CAPTURES ? new ArrayList<>(captures.subList(0, MAX_CAPTURES)) : captures;
    }

    private static boolean isTimestamp(String timestamp) {
        if (timestamp.length() != 14)
            return false;
        for (int i = 0; i < 14; i++)
            if (timestamp.charAt(i) < '0' || timestamp.charAt(i) > '9')
                return false;
        return true;
    }

    /** <code>&lt;surt&gt; &lt;timestamp&gt; &lt;collection&gt;</code>, with the spaces of the SURT written %20. */
    public static String surtTimestampCollection(Capture capture) {
        return capture.surt.replace(" ", "%20") + " " + capture.timestamp + " " + capture.collection;
    }

    /** The timestamp as yyyy-MM-ddTHH:mm:ssZ, or null when it is not a valid date. */
    public static String capturedTimestamp(Capture capture) {
        String t = capture.timestamp;
        try {
            LocalDate.of(Integer.parseInt(t.substring(0, 4)), Integer.parseInt(t.substring(4, 6)), Integer.parseInt(t.substring(6, 8)));
        } catch (DateTimeException e) {
            return null;
        }
        if (Integer.parseInt(t.substring(8, 10)) > 23 || Integer.parseInt(t.substring(10, 12)) > 59 || Integer.parseInt(t.substring(12, 14)) > 59)
            return null;
        return t.substring(0, 4) + "-" + t.substring(4, 6) + "-" + t.substring(6, 8) + "T" + t.substring(8, 10) + ":"
                + t.substring(10, 12) + ":" + t.substring(12, 14) + "Z";
    }

    /** Days between 1970-01-01 and the capture (UTC), or -1 when the day does not fit in 16 bits or the timestamp is invalid. */
    public static int dayNumber(Capture capture) {
        if (capturedTimestamp(capture) == null)
            return -1;
        String t = capture.timestamp;
        long day = LocalDate.of(Integer.parseInt(t.substring(0, 4)), Integer.parseInt(t.substring(4, 6)), Integer.parseInt(t.substring(6, 8))).toEpochDay();
        return day < 0 || day > MAX_DAY ? -1 : (int) day;
    }

    /**
     * The host section of a SURT, everything up to and including the first ")". The SURT of a URL without a path has no
     * ")" ("(pt,fccn,"): its host section is the SURT closed with ")". Null for a value without a host.
     */
    public static String hostSurt(String surt) {
        if (!surt.startsWith("("))
            return null;
        int closing = surt.indexOf(')');
        if (closing >= 0)
            return surt.substring(0, closing + 1);
        return surt.endsWith(",") ? surt + ")" : surt + ",)";
    }

    private static List<String> hostLabels(String host) {
        List<String> labels = new ArrayList<>();
        String inner = host.substring(1, host.length() - 1);
        for (String label : inner.split(",")) {
            if (!label.isEmpty())
                labels.add(label);
        }
        return labels;
    }

    private static boolean isIp(List<String> labels) {
        if (labels.size() != 4)
            return false;
        for (String label : labels)
            if (label.isEmpty() || !label.matches("[0-9]+"))
                return false;
        return true;
    }

    private static String join(List<String> labels, int count) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < count; i++) {
            if (i > 0)
                sb.append(',');
            sb.append(labels.get(i));
        }
        return sb.toString();
    }

    /** Keys of the host of a SURT: "S:(pt,fccn" for the host and its subdomains, "E:(pt,fccn,)" for exactly the host. */
    public static List<String> domainKeys(String surt) {
        List<String> keys = new ArrayList<>();
        String host = hostSurt(surt);
        if (host == null)
            return keys;
        List<String> labels = hostLabels(host);
        if (!isIp(labels))
            for (int n = 2; n <= labels.size(); n++)
                keys.add("S:(" + join(labels, n));
        keys.add("E:" + host);
        return keys;
    }

    /** Terms of surtDomains for a SURT: the host section, then each ancestor without the closing ",)" down to the TLD. */
    public static List<String> surtDomains(String surt) {
        List<String> terms = new ArrayList<>();
        String host = hostSurt(surt);
        if (host == null)
            return terms;
        terms.add(host);
        List<String> labels = hostLabels(host);
        if (!isIp(labels))
            for (int n = labels.size(); n >= 1; n--)
                terms.add("(" + join(labels, n));
        return terms;
    }

    /** The first 48 bits of the SHA-256 of the UTF-8 key, big-endian. */
    public static long keyHash48(String key) {
        byte[] digest;
        try {
            digest = MessageDigest.getInstance("SHA-256").digest(key.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
        long hash = 0;
        for (int i = 0; i < 6; i++)
            hash = (hash << 8) | (digest[i] & 0xFF);
        return hash;
    }

    /** (hash48 &lt;&lt; 16) | day as a signed 64-bit value: about half of the values are negative, which is intended. */
    public static long attributeValue(String key, int day) {
        return (keyHash48(key) << 16) | day;
    }

    /**
     * attributeHashDay values of a capture, as decimal strings (the update script and any JSON tool must not turn them
     * into doubles). Empty when the day does not fit in 16 bits.
     */
    public static List<String> attributeHashDay(Capture capture) {
        List<String> values = new ArrayList<>();
        int day = dayNumber(capture);
        if (day < 0)
            return values;
        List<String> keys = domainKeys(capture.surt);
        keys.add("C:" + capture.collection);
        for (String key : keys)
            values.add(Long.toString(attributeValue(key, day)));
        return values;
    }

    /** The distinct values, in order of first appearance. */
    public static List<String> distinct(Collection<String> values) {
        return new ArrayList<>(new LinkedHashSet<>(values));
    }
}
