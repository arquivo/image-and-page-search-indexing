package pt.arquivo.imagesearch.indexing;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.GZIPOutputStream;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import pt.arquivo.imagesearch.indexing.processors.DocumentInformationExtractor;
import pt.arquivo.imagesearch.indexing.utils.ResumableHttpInputStream;
import pt.arquivo.imagesearch.indexing.utils.ResumableHttpInputStream.DownloadException;

/**
 * The transfer of a (W)ARC over HTTP: dropped connections, servers without ranges, files that change, and the readers on top.
 * The server is a bare socket that answers one request per connection and can be told to misbehave, request by request.
 */
public class ResumableHttpInputStreamTest {

    /** What the server does with one request. */
    private static class Answer {
        int status = 0; // 0: normal
        long cutAfter = -1; // bytes of the body sent before the connection is closed; -1: all of it
        String etag = "\"v1\"";
        boolean ignoreRange = false;

        static Answer cut(long bytes) {
            Answer a = new Answer();
            a.cutAfter = bytes;
            return a;
        }

        static Answer status(int status) {
            Answer a = new Answer();
            a.status = status;
            return a;
        }
    }

    private ServerSocket socket;
    private Thread acceptor;
    private byte[] data;
    private boolean ranges = true;
    private final List<Answer> plan = new ArrayList<>();
    private Answer afterPlan = new Answer();
    private final AtomicInteger requests = new AtomicInteger();
    private final List<String> rangeHeaders = new ArrayList<>();

    @Before
    public void startServer() throws Exception {
        socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        acceptor = new Thread(() -> {
            while (!socket.isClosed()) {
                try (Socket c = socket.accept()) {
                    serve(c);
                } catch (IOException e) {
                    // closed or reset: the client went away
                }
            }
        });
        acceptor.setDaemon(true);
        acceptor.start();
    }

    @After
    public void stopServer() throws Exception {
        socket.close();
    }

    private void serve(Socket c) throws IOException {
        InputStream in = c.getInputStream();
        StringBuilder head = new StringBuilder();
        while (!head.toString().endsWith("\r\n\r\n")) { // up to the empty line
            int b = in.read();
            if (b < 0)
                return;
            head.append((char) b);
        }
        int index = requests.getAndIncrement();
        Answer a = index < plan.size() ? plan.get(index) : afterPlan;
        String range = null;
        for (String line : head.toString().split("\r\n"))
            if (line.toLowerCase().startsWith("range:"))
                range = line.substring(6).trim();
        synchronized (rangeHeaders) {
            rangeHeaders.add(range);
        }
        OutputStream out = c.getOutputStream();
        if (a.status != 0) {
            out.write(("HTTP/1.1 " + a.status + " X\r\nContent-Length: 0\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.ISO_8859_1));
            out.flush();
            return;
        }
        long start = 0, end = data.length - 1;
        boolean partial = false;
        if (range != null && ranges && !a.ignoreRange) {
            String[] r = range.replace("bytes=", "").split("-", -1);
            start = Long.parseLong(r[0]);
            if (!r[1].isEmpty())
                end = Math.min(end, Long.parseLong(r[1]));
            partial = true;
        }
        long length = end - start + 1;
        StringBuilder h = new StringBuilder(partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
        if (ranges)
            h.append("Accept-Ranges: bytes\r\n");
        h.append("ETag: ").append(a.etag).append("\r\n");
        if (partial)
            h.append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(data.length).append("\r\n");
        h.append("Content-Length: ").append(length).append("\r\nConnection: close\r\n\r\n");
        out.write(h.toString().getBytes(StandardCharsets.ISO_8859_1));
        long send = a.cutAfter >= 0 ? Math.min(a.cutAfter, length) : length;
        out.write(data, (int) start, (int) send);
        out.flush();
    }

    private URL url() throws Exception {
        return new URL("http://127.0.0.1:" + socket.getLocalPort() + "/file.warc.gz");
    }

    private static ResumableHttpInputStream.Options fast() {
        ResumableHttpInputStream.Options o = new ResumableHttpInputStream.Options();
        o.backoffBaseMs = 1;
        o.backoffMaxMs = 5;
        o.readTimeoutMs = 5_000;
        o.connectTimeoutMs = 5_000;
        return o;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int n;
        while ((n = in.read(buffer)) >= 0)
            out.write(buffer, 0, n);
        return out.toByteArray();
    }

    private void randomData(int size) {
        data = new byte[size];
        new Random(42).nextBytes(data);
    }

    @Test
    public void droppedConnectionsAreResumedWhereTheyStopped() throws Exception {
        randomData(3_000_000);
        plan.add(Answer.cut(700_000));
        plan.add(Answer.cut(0)); // headers and then nothing
        plan.add(Answer.cut(1_000_000));
        AtomicInteger retries = new AtomicInteger();
        try (ResumableHttpInputStream in = new ResumableHttpInputStream(url(), fast(), new ResumableHttpInputStream.Listener() {
            @Override
            public void onRetry(long position, int failuresInARow, IOException cause) {
                retries.incrementAndGet();
            }
        })) {
            assertArrayEquals(data, readAll(in));
            assertEquals(data.length, in.getPosition());
        }
        assertEquals(3, retries.get());
        assertEquals(4, requests.get());
        assertEquals("bytes=700000-", rangeHeaders.get(1));
        assertEquals("bytes=700000-", rangeHeaders.get(2)); // nothing arrived in the second
        assertEquals("bytes=1700000-", rangeHeaders.get(3));
    }

    @Test
    public void aServerThatIgnoresRangesIsReadAgainAndSkipped() throws Exception {
        randomData(2_000_000);
        ranges = false;
        plan.add(Answer.cut(500_000));
        try (ResumableHttpInputStream in = new ResumableHttpInputStream(url(), fast(), null)) {
            assertArrayEquals(data, readAll(in));
        }
        assertEquals(2, requests.get());
    }

    @Test
    public void chunksAreRequestedOneByOne() throws Exception {
        randomData(3_145_728);
        ResumableHttpInputStream.Options o = fast();
        o.chunkBytes = 1_000_000;
        try (ResumableHttpInputStream in = new ResumableHttpInputStream(url(), o, null)) {
            assertArrayEquals(data, readAll(in));
        }
        assertEquals(4, requests.get());
        assertEquals("bytes=0-999999", rangeHeaders.get(0));
        assertEquals("bytes=3000000-3145727", rangeHeaders.get(3));
    }

    @Test
    public void aDroppedChunkIsResumedInsideTheChunk() throws Exception {
        randomData(2_500_000);
        ResumableHttpInputStream.Options o = fast();
        o.chunkBytes = 1_000_000;
        plan.add(Answer.cut(300_000));
        try (ResumableHttpInputStream in = new ResumableHttpInputStream(url(), o, null)) {
            assertArrayEquals(data, readAll(in));
        }
        assertEquals("bytes=300000-1299999", rangeHeaders.get(1));
    }

    @Test
    public void givesUpAfterTheFailuresInARowAndKeepsFailing() throws Exception {
        randomData(1_000);
        afterPlan = Answer.status(503);
        ResumableHttpInputStream.Options o = fast();
        o.maxFailures = 3;
        ResumableHttpInputStream in = new ResumableHttpInputStream(url(), o, null);
        try {
            in.read();
            fail("no exception");
        } catch (DownloadException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("failed at byte 0"));
        }
        assertEquals(4, requests.get());
        try {
            in.read(new byte[10]);
            fail("a failed transfer must keep failing");
        } catch (DownloadException e) {
            // the same failure again, without a new request
        }
        assertEquals(4, requests.get());
    }

    @Test
    public void aFileThatChangesIsNotGluedTogether() throws Exception {
        randomData(2_000_000);
        plan.add(Answer.cut(500_000));
        Answer changed = new Answer();
        changed.etag = "\"v2\"";
        plan.add(changed);
        try (ResumableHttpInputStream in = new ResumableHttpInputStream(url(), fast(), null)) {
            readAll(in);
            fail("no exception");
        } catch (DownloadException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("changed"));
        }
        assertEquals(2, requests.get());
    }

    @Test
    public void notFoundIsNotRetried() throws Exception {
        randomData(1_000);
        afterPlan = Answer.status(404);
        try (ResumableHttpInputStream in = new ResumableHttpInputStream(url(), fast(), null)) {
            in.read();
            fail("no exception");
        } catch (DownloadException e) {
            assertTrue(e.getMessage(), e.getMessage().contains("404"));
        }
        assertEquals(1, requests.get());
    }

    // ---- the readers on top ----

    private static String repeat(String s, int times) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < times; i++)
            b.append(s);
        return b.toString();
    }

    private static byte[] warcGz(int records) throws Exception {
        ByteArrayOutputStream warc = new ByteArrayOutputStream();
        for (int i = 1; i <= records; i++) {
            String page = "<html><head><meta charset=\"utf-8\"><title>Página " + i + "</title></head><body><p>"
                    + "A informação da página número " + i + repeat(" tem acentuação e texto suficiente. ", 40)
                    + "</p></body></html>";
            byte[] body = page.getBytes(StandardCharsets.UTF_8);
            byte[] httpHead = ("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: " + body.length + "\r\n\r\n")
                    .getBytes(StandardCharsets.ISO_8859_1);
            ByteArrayOutputStream http = new ByteArrayOutputStream();
            http.write(httpHead);
            http.write(body);
            String head = "WARC/1.0\r\nWARC-Type: response\r\nWARC-Target-URI: http://a.example/" + i
                    + "\r\nWARC-Date: 2016-03-14T11:53:20Z\r\nWARC-Record-ID: <urn:uuid:00000000-0000-0000-0000-00000000000" + i
                    + ">\r\nContent-Type: application/http; msgtype=response\r\nContent-Length: " + http.size() + "\r\n\r\n";
            ByteArrayOutputStream record = new ByteArrayOutputStream();
            record.write(head.getBytes(StandardCharsets.ISO_8859_1));
            record.write(http.toByteArray());
            record.write("\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
            try (GZIPOutputStream gz = new GZIPOutputStream(warc)) {
                gz.write(record.toByteArray());
            }
        }
        return warc.toByteArray();
    }

    @Test
    public void aWarcThatIsCutTwiceIsIndexedAsIfNothingHappened() throws Exception {
        data = warcGz(5);
        plan.add(Answer.cut(data.length / 3));
        plan.add(Answer.cut(data.length / 4));
        DocumentInformationExtractor extractor = new DocumentInformationExtractor("test");
        try (InputStream in = new ResumableHttpInputStream(url(), fast(), null)) {
            extractor.parseRecord("flaky.warc.gz", in);
        }
        assertEquals(5, extractor.getEntries().size());
        assertEquals(3, requests.get());
    }

    @Test
    public void aWarcWhoseTransferFailsForGoodFailsTheTaskInsteadOfKeepingAPartialResult() throws Exception {
        data = warcGz(5);
        plan.add(Answer.cut(data.length / 2));
        afterPlan = Answer.status(503);
        ResumableHttpInputStream.Options o = fast();
        o.maxFailures = 2;
        DocumentInformationExtractor extractor = new DocumentInformationExtractor("test");
        try (InputStream in = new ResumableHttpInputStream(url(), o, null)) {
            extractor.parseRecord("flaky.warc.gz", in);
            fail("the failed transfer was taken for the end of the WARC");
        } catch (UncheckedIOException e) {
            assertTrue(e.getCause() instanceof DownloadException);
        }
    }

    @Test
    public void aCorruptWarcIsStillToleratedWhenTheTransferWasFine() throws Exception {
        byte[] good = warcGz(4);
        data = java.util.Arrays.copyOf(good, good.length - 40); // the file itself is truncated, the transfer is complete
        DocumentInformationExtractor extractor = new DocumentInformationExtractor("test");
        try (InputStream in = new ResumableHttpInputStream(url(), fast(), null)) {
            extractor.parseRecord("cut.warc.gz", in);
        }
        assertEquals(3, extractor.getEntries().size());
        assertEquals(1, requests.get());
    }
}
