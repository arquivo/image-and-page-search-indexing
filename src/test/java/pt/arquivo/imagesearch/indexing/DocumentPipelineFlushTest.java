package pt.arquivo.imagesearch.indexing;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.PrintWriter;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPOutputStream;

import org.apache.commons.io.FileUtils;
import org.apache.hadoop.conf.Configuration;
import org.apache.hadoop.fs.FileSystem;
import org.apache.hadoop.fs.Path;
import org.apache.hadoop.util.Tool;
import org.junit.Test;

import com.google.gson.Gson;

import pt.arquivo.imagesearch.indexing.processors.DocumentInformationExtractor;
import pt.arquivo.imagesearch.indexing.utils.CaptureFields;

/**
 * The text jobs on real (W)ARCs, with and without the mapper writing its documents out early: the final documents must be the
 * same, since the reducers merge what a (W)ARC sends in several pieces.
 */
public class DocumentPipelineFlushTest {

    private List<String> run(String name, Long flushThresholdBytes, int reduces) throws Exception {
        ClassLoader classLoader = getClass().getClassLoader();
        File list = File.createTempFile("flush", ".txt");
        list.deleteOnExit();
        try (PrintWriter pw = new PrintWriter(list)) {
            for (String warc : new String[] { "warcs/site-DEM-2001.warc.gz", "warcs/rec-20200316144705644288-oreas-L3FPGFID.warc.gz" }) {
                URL url = classLoader.getResource(warc);
                pw.println("file://" + url.getPath());
            }
        }
        Configuration conf = new Configuration();
        conf.set("fs.default.name", "file:///");
        conf.set("mapred.job.tracker", "local");
        if (flushThresholdBytes != null)
            conf.setLong("warc.flush.threshold.bytes", flushThresholdBytes);
        FileSystem fs = FileSystem.getLocal(conf);
        String dups = "target/flush-" + name + "-dups";
        String out = "target/flush-" + name + "-out";
        fs.delete(new Path(dups), true);
        fs.delete(new Path(out), true);

        Tool job1 = new DocumentIndexerWithDupsJob();
        job1.setConf(conf);
        assertEquals(0, job1.run(new String[] { list.getPath(), "Teste", "1", String.valueOf(reduces), dups, "/tmp" }));
        Tool job2 = new DocumentDupDigestMergerJob();
        job2.setConf(conf);
        assertEquals(0, job2.run(new String[] { "Teste", String.valueOf(reduces), dups, out }));

        List<String> lines = new ArrayList<>();
        File[] parts = new File(out).listFiles((d, n) -> n.startsWith("part-"));
        for (File part : parts)
            lines.addAll(Files.readAllLines(part.toPath(), StandardCharsets.UTF_8));
        Collections.sort(lines);
        FileUtils.deleteQuietly(new File(dups));
        return lines;
    }

    /**
     * What may legitimately differ when a (W)ARC is sent in several pieces: the order of the values of a list (which of several
     * captures with the same timestamp comes first) and the order of the anchor texts joined in one string. The capture count may
     * not: every capture is counted once, so it is the number of captures listed.
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> normalised(String json) {
        Map<String, Object> doc = new Gson().fromJson(json, Map.class);
        List<Object> surts = (List<Object>) doc.get("surts");
        assertTrue("the oldest SURT is one of the SURTs", surts.contains(doc.get("surtOldest")));
        assertEquals("captureCount of " + doc.get("id") + " against its captures", ((List<Object>) doc.get("surtTimestampCollection")).size(),
                Math.min(((Number) doc.get("captureCount")).intValue(), CaptureFields.MAX_CAPTURES));
        doc.remove("surtOldest");
        for (Map.Entry<String, Object> e : doc.entrySet()) {
            if (e.getValue() instanceof List) {
                List<Object> sorted = new ArrayList<>((List<Object>) e.getValue());
                sorted.sort((x, y) -> String.valueOf(x).compareTo(String.valueOf(y)));
                e.setValue(sorted);
            } else if (e.getKey().startsWith("inlinkAnchors") && e.getValue() instanceof String) {
                List<String> words = new ArrayList<>(java.util.Arrays.asList(((String) e.getValue()).split(" ")));
                Collections.sort(words);
                e.setValue(words);
            }
        }
        return doc;
    }

    private static Map<String, Map<String, Object>> byId(List<String> lines) {
        Map<String, Map<String, Object>> docs = new java.util.TreeMap<>();
        for (String line : lines) {
            Map<String, Object> doc = normalised(line);
            docs.put((String) doc.get("id"), doc);
        }
        return docs;
    }

    @Test
    public void flushingEarlyGivesTheSameDocuments() throws Exception {
        Map<String, Map<String, Object>> whole = byId(run("whole", null, 2));
        assertTrue("no documents", whole.size() > 50);
        Map<String, Map<String, Object>> pieces = byId(run("pieces", 200_000L, 2)); // a flush every few hundred KB of text
        Map<String, Map<String, Object>> perRecord = byId(run("record", 1L, 1)); // a flush after every record
        assertEquals(whole, pieces);
        assertEquals(whole, perRecord);
    }

    private static byte[] warcGz(int records) throws Exception {
        ByteArrayOutputStream warc = new ByteArrayOutputStream();
        for (int i = 1; i <= records; i++) {
            StringBuilder page = new StringBuilder("<html><head><meta charset=\"utf-8\"><title>Página " + i + "</title></head><body><p>");
            for (int k = 0; k < 40; k++)
                page.append("A informação da página número ").append(i).append(" tem acentuação e texto suficiente. ");
            page.append("</p></body></html>");
            byte[] body = page.toString().getBytes(StandardCharsets.UTF_8);
            ByteArrayOutputStream http = new ByteArrayOutputStream();
            http.write(("HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: " + body.length + "\r\n\r\n")
                    .getBytes(StandardCharsets.ISO_8859_1));
            http.write(body);
            String head = "WARC/1.0\r\nWARC-Type: response\r\nWARC-Target-URI: http://a.example/" + i
                    + "\r\nWARC-Date: 2016-03-14T11:53:20Z\r\nWARC-Record-ID: <urn:uuid:00000000-0000-0000-0000-" + String.format("%012d", i)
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
    public void theExtractorFlushesWhenEnoughIsBufferedAndKeepsNothingBack() throws Exception {
        DocumentInformationExtractor extractor = new DocumentInformationExtractor("test");
        int[] flushes = { 0 };
        int[] written = { 0 };
        extractor.setFlushHandler(20_000, () -> { // about two pages of this size
            flushes[0]++;
            written[0] += extractor.getEntries().size();
            extractor.clearEntries();
        });
        extractor.parseRecord("many.warc.gz", new ByteArrayInputStream(warcGz(30)));
        written[0] += extractor.getEntries().size(); // what the mapper writes at the end
        assertEquals(30, written[0]);
        assertTrue("flushes: " + flushes[0], flushes[0] >= 5 && flushes[0] < 30);
    }

    @Test
    public void withoutAHandlerEverythingIsKeptUntilTheEnd() throws Exception {
        DocumentInformationExtractor extractor = new DocumentInformationExtractor("test");
        extractor.parseRecord("many.warc.gz", new ByteArrayInputStream(warcGz(30)));
        assertEquals(30, extractor.getEntries().size());
    }

    @Test
    public void aFailureToWriteTheFlushFailsTheTaskInsteadOfCountingBadRecords() throws Exception {
        DocumentInformationExtractor extractor = new DocumentInformationExtractor("test");
        extractor.setFlushHandler(1, () -> {
            throw new pt.arquivo.imagesearch.indexing.utils.ImageSearchIndexingUtil.OutputWriteException("disk full", new java.io.IOException("disk full"));
        });
        try {
            extractor.parseRecord("many.warc.gz", new ByteArrayInputStream(warcGz(5)));
            org.junit.Assert.fail("the failed flush was swallowed");
        } catch (pt.arquivo.imagesearch.indexing.utils.ImageSearchIndexingUtil.OutputWriteException e) {
            assertEquals("disk full", e.getMessage());
        }
    }
}
