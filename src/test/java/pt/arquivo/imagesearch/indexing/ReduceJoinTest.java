package pt.arquivo.imagesearch.indexing;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.GZIPOutputStream;

import org.apache.hadoop.io.Writable;
import org.junit.Test;

import pt.arquivo.imagesearch.indexing.DocumentIndexerWithDupsJob.DOCUMENT_COUNTERS;
import pt.arquivo.imagesearch.indexing.data.Outlink;
import pt.arquivo.imagesearch.indexing.data.TextDocumentData;
import pt.arquivo.imagesearch.indexing.data.TextDocumentDataOutlinkPair;
import pt.arquivo.imagesearch.indexing.processors.DocumentInformationExtractor;

/** The join of the documents of a SURT with the inlinks that point to it (the reducer of the first text job). */
public class ReduceJoinTest {

    private static final LocalDateTime CAPTURE = LocalDateTime.of(2016, 3, 14, 11, 53, 20);

    /** A real document, as the mapper makes it: a page captured at {@link #CAPTURE}. */
    private static TextDocumentData document(int number) throws Exception {
        return document(number, "2016-03-14T11:53:20Z");
    }

    private static TextDocumentData document(int number, String warcDate) throws Exception {
        String page = "<html><head><meta charset=\"utf-8\"><title>Página " + number + "</title></head><body><p>Texto da página " + number
                + " com acentuação suficiente para ser indexada, e mais algum texto para não ficar vazio.</p></body></html>";
        byte[] body = page.getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream http = new ByteArrayOutputStream();
        http.write(("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: " + body.length + "\r\n\r\n")
                .getBytes(StandardCharsets.ISO_8859_1));
        http.write(body);
        String head = "WARC/1.0\r\nWARC-Type: response\r\nWARC-Target-URI: http://a.example/" + number
                + "\r\nWARC-Date: " + warcDate + "\r\nWARC-Record-ID: <urn:uuid:00000000-0000-0000-0000-" + String.format("%012d", number)
                + ">\r\nContent-Type: application/http; msgtype=response\r\nContent-Length: " + http.size() + "\r\n\r\n";
        ByteArrayOutputStream record = new ByteArrayOutputStream();
        record.write(head.getBytes(StandardCharsets.ISO_8859_1));
        record.write(http.toByteArray());
        record.write("\r\n\r\n".getBytes(StandardCharsets.ISO_8859_1));
        ByteArrayOutputStream warc = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(warc)) {
            gz.write(record.toByteArray());
        }
        DocumentInformationExtractor extractor = new DocumentInformationExtractor("test");
        extractor.parseRecord("doc.warc.gz", new ByteArrayInputStream(warc.toByteArray()));
        assertEquals(1, extractor.getEntries().size());
        return extractor.getEntries().values().iterator().next();
    }

    private static TextDocumentDataOutlinkPair page(TextDocumentData doc) {
        return new TextDocumentDataOutlinkPair(doc, null);
    }

    private static Outlink inlink(TextDocumentData target, String source, int number, LocalDateTime date) {
        return new Outlink(target.getSurts().get(0), "http://a.example/1", "anchor " + number, date, source);
    }

    private static TextDocumentDataOutlinkPair inlinkPair(TextDocumentData target, String source, int number, LocalDateTime date) {
        return new TextDocumentDataOutlinkPair(null, inlink(target, source, number, date));
    }

    /** What the join reports. */
    private static class Result {
        final Map<DOCUMENT_COUNTERS, Long> counters = new TreeMap<>();
        final List<TextDocumentData> documents = new ArrayList<>();

        long count(DOCUMENT_COUNTERS counter) {
            return counters.getOrDefault(counter, 0L);
        }
    }

    private static Result join(Iterable<? extends Writable> values) {
        Result result = new Result();
        DocumentIndexerWithDupsJob.Reduce.join(values, c -> result.counters.merge(c, 1L, Long::sum), result.documents::add);
        return result;
    }

    @Test
    public void inlinksAreAddedToTheDocumentsTheirDatesFit() throws Exception {
        TextDocumentData doc = document(1);
        List<Writable> values = new ArrayList<>();
        values.add(page(doc));
        values.add(inlinkPair(doc, "(example,a,)/from1", 1, CAPTURE));
        values.add(inlinkPair(doc, "(example,a,)/from2", 2, CAPTURE.plusDays(20)));
        values.add(inlinkPair(doc, "(org,other,)/from3", 3, CAPTURE.minusDays(10)));
        values.add(inlinkPair(doc, "(org,other,)/too-late", 4, CAPTURE.plusYears(2)));
        values.add(inlinkPair(doc, "(org,other,)/too-early", 5, CAPTURE.minusYears(2)));

        Result result = join(values);

        assertEquals(1, result.documents.size());
        assertEquals(2, result.documents.get(0).getInlinksInternal().size());
        assertEquals(1, result.documents.get(0).getInlinksExternal().size());
        assertEquals(5, result.count(DOCUMENT_COUNTERS.REDUCE_TOTAL_INLINKS));
        assertEquals(2, result.count(DOCUMENT_COUNTERS.REDUCE_IGNORED_INLINKS));
        assertEquals(1, result.count(DOCUMENT_COUNTERS.REDUCE_UNIQUE_PAGES));
        assertEquals(0, result.count(DOCUMENT_COUNTERS.REDUCE_DOCUMENTS_AFTER_INLINKS));
    }

    @Test
    public void aDocumentWithoutInlinksIsStillWritten() throws Exception {
        TextDocumentData doc = document(1);
        List<Writable> values = new ArrayList<>();
        values.add(page(doc));
        Result result = join(values);
        assertEquals(1, result.documents.size());
        assertEquals(1, result.count(DOCUMENT_COUNTERS.REDUCE_UNIQUE_PAGES));
    }

    @Test
    public void aRedirectIsNotWritten() throws Exception {
        TextDocumentData doc = document(1);
        doc.setRedirect(true);
        List<Writable> values = new ArrayList<>();
        values.add(page(doc));
        values.add(inlinkPair(doc, "(example,a,)/from", 1, CAPTURE));
        assertEquals(0, join(values).documents.size());
    }

    @Test
    public void aSurtWithoutDocumentsIsSkippedAtItsFirstInlink() throws Exception {
        TextDocumentData doc = document(1); // only to have a SURT to point to
        long[] produced = { 0 };
        Iterable<Writable> manyInlinks = () -> new Iterator<Writable>() {
            public boolean hasNext() {
                return produced[0] < 10_000_000L;
            }

            public Writable next() {
                return inlinkPair(doc, "(org,other,)/s" + produced[0]++, 1, CAPTURE);
            }
        };
        Result result = join(manyInlinks);
        assertEquals(0, result.documents.size());
        assertEquals(1, result.count(DOCUMENT_COUNTERS.REDUCE_MISSING_PAGES));
        assertEquals("the rest of the inlinks were read for nothing", 1, produced[0]);
    }

    @Test
    public void inlinksAreNoLongerReadOnceEveryDocumentHoldsAsManyAsItCan() throws Exception {
        TextDocumentData doc = document(1);
        long[] produced = { 0 };
        long total = 50_000L;
        Iterable<Writable> values = () -> new Iterator<Writable>() {
            boolean documentSent = false;

            public boolean hasNext() {
                return !documentSent || produced[0] < total;
            }

            public Writable next() {
                if (!documentSent) {
                    documentSent = true;
                    return page(doc);
                }
                long i = produced[0]++;
                return inlinkPair(doc, (i % 2 == 0 ? "(example,a,)/s" : "(org,other,)/s") + i, 1, CAPTURE);
            }
        };
        Result result = join(values);
        assertEquals(1, result.documents.size());
        assertEquals(TextDocumentData.MAX_INLINKS_INTERNAL + 1, result.documents.get(0).getInlinksInternal().size());
        assertEquals(TextDocumentData.MAX_INLINKS_EXTERNAL + 1, result.documents.get(0).getInlinksExternal().size());
        assertEquals(1, result.count(DOCUMENT_COUNTERS.REDUCE_INLINKS_NOT_READ));
        assertTrue("read " + produced[0] + " inlinks", produced[0] < total / 2);
    }

    /**
     * The point of the streaming join: memory does not grow with the inlinks. A document and three million inlinks that do not
     * fit its dates, so none is kept; keeping them all, as the reducer did, takes more than a gigabyte.
     */
    @Test
    public void memoryDoesNotGrowWithTheNumberOfInlinks() throws Exception {
        TextDocumentData doc = document(1);
        long total = 3_000_000L;
        long[] produced = { 0 };
        long[] peak = { 0 };
        System.gc();
        long baseline = used();
        Iterable<Writable> values = () -> new Iterator<Writable>() {
            boolean documentSent = false;

            public boolean hasNext() {
                return !documentSent || produced[0] < total;
            }

            public Writable next() {
                if (!documentSent) {
                    documentSent = true;
                    return page(doc);
                }
                long i = produced[0]++;
                if (i % 250_000 == 0) {
                    System.gc();
                    peak[0] = Math.max(peak[0], used() - baseline);
                }
                return inlinkPair(doc, "(org,other,)/s" + i, (int) (i % 7), CAPTURE.plusYears(3));
            }
        };
        Result result = join(values);
        assertEquals(1, result.documents.size());
        assertEquals(total, result.count(DOCUMENT_COUNTERS.REDUCE_IGNORED_INLINKS));
        assertTrue("memory grew by " + (peak[0] >> 20) + " MB while the inlinks went by", peak[0] < 100L * 1024 * 1024);
    }

    private static long used() {
        Runtime runtime = Runtime.getRuntime();
        return runtime.totalMemory() - runtime.freeMemory();
    }

    @Test
    public void aCaptureIsCountedOnceHoweverOftenTheDocumentIsMerged() throws Exception {
        TextDocumentData first = document(1);
        TextDocumentData later = document(1, "2017-01-01T00:00:00Z");
        assertEquals(1, first.getCaptureCount());
        TextDocumentData merged = TextDocumentData.merge(first, later);
        assertEquals(2, merged.getCaptureCount());
        // the same captures again, as when the document is written once per SURT and the copies are merged
        merged = TextDocumentData.merge(merged, new TextDocumentData(merged));
        merged = TextDocumentData.merge(merged, document(1));
        assertEquals(2, merged.getCaptureCount());
        assertEquals(merged.getUrlTimestamp().size(), merged.getCaptureCount());
    }
}
