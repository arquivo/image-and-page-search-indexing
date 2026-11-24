package pt.arquivo.imagesearch.indexing.utils;

import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Random;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.log4j.Logger;

/**
 * Reads a file over HTTP as one continuous stream and survives dropped connections: when the connection ends before the whole
 * file has arrived (or fails), it asks the server for the rest with a Range request and carries on from the byte where it stopped.
 * The reader on top never sees the interruption and nothing is written to disk, so a WARC of any size needs only a small buffer.
 * <p>
 * A transfer is given up (with a {@link DownloadException}) only after {@link Options#maxFailures} failures in a row without
 * receiving a byte, or when the file changed on the server in between, and a transfer that has failed keeps failing: later reads
 * throw the same exception, so a reader that swallows one error cannot go on with a gap in the data.
 * <p>
 * The whole file is checked against the length the server reports (Content-Length, or the total of Content-Range); a server that
 * reports no length cannot be checked, and its end of stream is taken as the end of the file.
 */
public class ResumableHttpInputStream extends InputStream {

    private static final Logger logger = Logger.getLogger(ResumableHttpInputStream.class);
    private static final Pattern CONTENT_RANGE = Pattern.compile("bytes\\s+(\\d+)-(\\d+)/(\\d+|\\*)");

    /** The transfer cannot be completed. */
    public static class DownloadException extends IOException {
        public DownloadException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public static class Options {
        public int connectTimeoutMs = 120_000;
        public int readTimeoutMs = 60_000;
        /** Failures in a row, without receiving a byte in between, before the transfer is given up. */
        public int maxFailures = 8;
        /** Failures over the whole file before the transfer is given up, whatever the progress in between. */
        public int maxTotalFailures = 200;
        /** First wait before reconnecting; doubles at every failure in a row up to {@link #backoffMaxMs}. */
        public long backoffBaseMs = 1_000;
        public long backoffMaxMs = 60_000;
        /** Size of the range requested at a time; 0 asks for the rest of the file in one request. */
        public long chunkBytes = 0;
    }

    public interface Listener {
        /** A connection failed or ended early and the transfer will resume at {@code position} after a pause. */
        default void onRetry(long position, int failuresInARow, IOException cause) {
        }

        /** Bytes were received; called at most every few seconds, for keep-alive signals such as Hadoop's progress. */
        default void onProgress(long position) {
        }
    }

    private static final long PROGRESS_INTERVAL_MS = 5_000;

    private final URL url;
    private final Options options;
    private final Listener listener;
    private final Random random = new Random();

    private HttpURLConnection connection;
    private InputStream in;
    private long position;
    private long total = -1;
    private long chunkEnd = -1;
    private String etag;
    private String lastModified;
    private boolean validatorsKnown;
    private int failuresInARow;
    private int totalFailures;
    private boolean eof;
    private IOException failure;
    private long lastProgress;
    private final byte[] one = new byte[1];

    public ResumableHttpInputStream(URL url, Options options, Listener listener) {
        this.url = url;
        this.options = options;
        this.listener = listener == null ? new Listener() {
        } : listener;
    }

    /** Bytes handed to the reader so far. */
    public long getPosition() {
        return position;
    }

    /** Length of the file as reported by the server, or -1 if not known (yet). */
    public long getTotalLength() {
        return total;
    }

    @Override
    public int read() throws IOException {
        int n = read(one, 0, 1);
        return n < 0 ? -1 : one[0] & 0xFF;
    }

    @Override
    public int read(byte[] b, int off, int len) throws IOException {
        if (failure != null)
            throw failure;
        if (len == 0)
            return 0;
        while (true) {
            if (eof)
                return -1;
            try {
                if (in == null)
                    open();
                if (chunkEnd >= 0 && position >= chunkEnd) {
                    if (total >= 0 && position >= total) {
                        finish();
                        return -1;
                    }
                    closeConnection(); // the range is used up: ask for the next one
                    continue;
                }
                int want = chunkEnd >= 0 ? (int) Math.min(len, chunkEnd - position) : len;
                int n = in.read(b, off, want);
                if (n > 0) {
                    position += n;
                    failuresInARow = 0;
                    reportProgress();
                    return n;
                }
                if (n == 0)
                    continue;
                // the connection ended
                if (total < 0 || position >= total) {
                    finish();
                    return -1;
                }
                if (chunkEnd >= 0 && position >= chunkEnd) {
                    closeConnection();
                    continue;
                }
                throw new IOException("Connection closed at byte " + position + " of " + total);
            } catch (DownloadException e) {
                failure = e;
                closeConnection();
                throw e;
            } catch (IOException e) {
                closeConnection();
                failuresInARow++;
                totalFailures++;
                if (failuresInARow > options.maxFailures || totalFailures > options.maxTotalFailures) {
                    failure = new DownloadException("Download of " + url + " failed at byte " + position + " of " + total + " after "
                            + failuresInARow + " failures in a row (" + totalFailures + " in all): " + e, e);
                    throw failure;
                }
                listener.onRetry(position, failuresInARow, e);
                logger.warn("Download of " + url + " interrupted at byte " + position + " of " + total + " (" + e + "), resuming; failure "
                        + failuresInARow + " of " + options.maxFailures);
                pause(failuresInARow);
            }
        }
    }

    private void finish() {
        eof = true;
        closeConnection();
    }

    private void reportProgress() {
        long now = System.currentTimeMillis();
        if (now - lastProgress >= PROGRESS_INTERVAL_MS) {
            lastProgress = now;
            listener.onProgress(position);
        }
    }

    private void pause(int failures) throws IOException {
        long wait = Math.min(options.backoffMaxMs, options.backoffBaseMs << Math.min(failures - 1, 20));
        wait = wait / 2 + (wait <= 1 ? 0 : (long) (random.nextDouble() * (wait / 2)));
        if (wait <= 0)
            return;
        try {
            Thread.sleep(wait);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new InterruptedIOException("Interrupted while waiting to resume " + url);
        }
    }

    private void open() throws IOException {
        long end = -1;
        if (options.chunkBytes > 0) {
            end = position + options.chunkBytes - 1;
            if (total >= 0)
                end = Math.min(end, total - 1);
        }
        HttpURLConnection c = (HttpURLConnection) url.openConnection();
        c.setConnectTimeout(options.connectTimeoutMs);
        c.setReadTimeout(options.readTimeoutMs);
        c.setRequestProperty("Accept-Encoding", "identity");
        if (position > 0 || end >= 0)
            c.setRequestProperty("Range", "bytes=" + position + "-" + (end >= 0 ? Long.toString(end) : ""));
        connection = c;
        int code = c.getResponseCode();
        if (code == 206) {
            Matcher m = CONTENT_RANGE.matcher(String.valueOf(c.getHeaderField("Content-Range")));
            if (!m.matches())
                throw new IOException("Unusable Content-Range: " + c.getHeaderField("Content-Range"));
            long first = Long.parseLong(m.group(1));
            long last = Long.parseLong(m.group(2));
            if (first != position)
                throw new IOException("Server answered with bytes " + first + "-" + last + " when asked for " + position);
            if (!m.group(3).equals("*"))
                setTotal(Long.parseLong(m.group(3)));
            chunkEnd = last + 1;
        } else if (code == 200) {
            // the whole file: either the first request or a server that does not do ranges
            setTotal(c.getContentLengthLong());
            chunkEnd = -1;
        } else if (code == 416 && total >= 0 && position >= total) {
            in = c.getErrorStream();
            chunkEnd = position;
            return;
        } else if (code >= 400 && code < 500 && code != 408 && code != 429) {
            throw new DownloadException("HTTP " + code + " for " + url, null);
        } else {
            throw new IOException("HTTP " + code + " for " + url);
        }
        checkValidators(c);
        in = c.getInputStream();
        if (code == 200 && position > 0)
            skipForward(position);
        lastProgress = System.currentTimeMillis();
    }

    private void setTotal(long length) throws IOException {
        if (length < 0)
            return;
        if (total >= 0 && total != length)
            throw new DownloadException("The size of " + url + " changed from " + total + " to " + length + " during the download", null);
        total = length;
    }

    /** The file must be the same one on every reconnection: a resumed transfer would otherwise glue two files together. */
    private void checkValidators(HttpURLConnection c) throws IOException {
        String e = c.getHeaderField("ETag");
        String m = c.getHeaderField("Last-Modified");
        if (!validatorsKnown) {
            etag = e;
            lastModified = m;
            validatorsKnown = true;
            return;
        }
        if ((etag != null && e != null && !etag.equals(e)) || (lastModified != null && m != null && !lastModified.equals(m)))
            throw new DownloadException(url + " changed on the server during the download (ETag " + etag + " -> " + e + ", Last-Modified "
                    + lastModified + " -> " + m + ")", null);
    }

    private void skipForward(long bytes) throws IOException {
        byte[] buffer = new byte[65536];
        long left = bytes;
        while (left > 0) {
            int n = in.read(buffer, 0, (int) Math.min(buffer.length, left));
            if (n < 0)
                throw new IOException("Connection closed while skipping to byte " + position);
            left -= n;
        }
    }

    private void closeConnection() {
        if (in != null) {
            try {
                in.close();
            } catch (IOException ignored) {
                // closing a broken connection
            }
            in = null;
        }
        if (connection != null) {
            connection.disconnect();
            connection = null;
        }
    }

    @Override
    public void close() {
        closeConnection();
        eof = true;
    }
}
