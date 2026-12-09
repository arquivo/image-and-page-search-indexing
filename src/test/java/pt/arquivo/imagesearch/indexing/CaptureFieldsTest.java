package pt.arquivo.imagesearch.indexing;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.junit.Test;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import pt.arquivo.imagesearch.indexing.data.TextDocumentData;
import pt.arquivo.imagesearch.indexing.data.serializers.TextDocumentDataSerializer;
import pt.arquivo.imagesearch.indexing.utils.CaptureFields;
import pt.arquivo.imagesearch.indexing.utils.CaptureFields.Capture;

import com.google.gson.GsonBuilder;

/**
 * Checks the capture fields against capture-fields-test-vectors.json, a copy of the vectors in arquivo-solr-tools
 * (pages/capture-fields-test-vectors.json) that the Python reference implementation, this indexer and the
 * page-search-api all must agree with.
 */
public class CaptureFieldsTest {

    private static JsonObject vectors() throws Exception {
        try (Reader reader = new InputStreamReader(CaptureFieldsTest.class.getResourceAsStream("/capture-fields-test-vectors.json"),
                StandardCharsets.UTF_8)) {
            return new Gson().fromJson(reader, JsonObject.class);
        }
    }

    private static List<String> strings(JsonArray array) {
        List<String> list = new ArrayList<>();
        for (JsonElement element : array)
            list.add(element.getAsString());
        return list;
    }

    @Test
    public void keyHashesMatchTheVectors() throws Exception {
        boolean negative = false;
        for (JsonElement element : vectors().getAsJsonArray("keyHashes")) {
            JsonObject vector = element.getAsJsonObject();
            String key = vector.get("key").getAsString();
            assertEquals(key, vector.get("hash48").getAsLong(), CaptureFields.keyHash48(key));
            for (java.util.Map.Entry<String, JsonElement> value : vector.getAsJsonObject("values").entrySet()) {
                String expected = value.getValue().getAsString();
                assertEquals(key + " day " + value.getKey(), expected, Long.toString(CaptureFields.attributeValue(key, Integer.parseInt(value.getKey()))));
                negative |= expected.startsWith("-");
            }
        }
        assertTrue("the vectors include negative values", negative);
    }

    @Test
    public void capturesMatchTheVectors() throws Exception {
        for (JsonElement element : vectors().getAsJsonArray("captures")) {
            JsonObject vector = element.getAsJsonObject();
            Capture capture = new Capture(vector.get("surt").getAsString(), vector.get("timestamp").getAsString(), vector.get("collection").getAsString());
            String name = capture.surt + " " + capture.timestamp;
            assertEquals(name, vector.get("surtTimestampCollection").getAsString(), CaptureFields.surtTimestampCollection(capture));
            assertEquals(name, vector.get("capturedTimestamps").getAsString(), CaptureFields.capturedTimestamp(capture));
            assertEquals(name, strings(vector.getAsJsonArray("attributeHashDay")), CaptureFields.attributeHashDay(capture));
            assertEquals(name, strings(vector.getAsJsonArray("surtDomains")), CaptureFields.surtDomains(capture.surt));
        }
    }

    @Test
    public void invalidTimestampsGetNoDateFields() {
        Capture capture = new Capture("(pt,fccn,)/", "20150230000000", "AWP1");
        assertNull(CaptureFields.capturedTimestamp(capture));
        assertEquals(-1, CaptureFields.dayNumber(capture));
        assertTrue(CaptureFields.attributeHashDay(capture).isEmpty());
    }

    @Test
    public void selectKeepsTheOldestCapturesAndSkipsMalformedEntries() {
        List<String> entries = new ArrayList<>();
        for (int i = 0; i < CaptureFields.MAX_CAPTURES + 20; i++)
            entries.add(String.format("AWP1/2010%02d%02d000000/(pt,x,)/p%d", 1 + i / 28 % 12, 1 + i % 28, i));
        entries.add("not-a-capture");
        entries.add("AWP2/short/(pt,x,)/");
        List<Capture> captures = CaptureFields.select(entries);
        assertEquals(CaptureFields.MAX_CAPTURES, captures.size());
        for (int i = 1; i < captures.size(); i++)
            assertTrue(captures.get(i - 1).timestamp.compareTo(captures.get(i).timestamp) <= 0);
        assertEquals("(pt,x,)/p0", captures.get(0).surt);
        assertEquals("a SURT with slashes keeps them", "(pt,x,)/a/b", Capture.fromUrlTimestamp("AWP1/20100101000000/(pt,x,)/a/b").surt);
    }

    @Test
    public void serializerWritesTheCaptureFields() {
        TextDocumentData doc = new TextDocumentData();
        doc.setTimestamp("20150402101530");
        doc.setDigestContent("digest");
        doc.setDigestContainer("container");
        doc.addContent("body");
        doc.addTitle("title");
        doc.addCollection("AWP12");
        doc.addURL("http://filesender.fccn.pt/something", "20150402101530", "AWP12");
        doc.addURL("http://www.fccn.pt/", "20100101000000", "AWP1");
        doc.addCollection("AWP1");
        doc.setMimeTypeDetected("text/html");
        Gson gson = new GsonBuilder().registerTypeAdapter(TextDocumentData.class, new TextDocumentDataSerializer()).create();
        JsonObject json = gson.toJsonTree(doc).getAsJsonObject();

        assertNull("urlTimestamp is replaced", json.get("urlTimestamp"));
        assertEquals(Arrays.asList("(pt,fccn, 20100101000000 AWP1", "(pt,fccn,filesender,)/something 20150402101530 AWP12"),
                strings(json.getAsJsonArray("surtTimestampCollection")));
        assertEquals(Arrays.asList("2010-01-01T00:00:00Z", "2015-04-02T10:15:30Z"), strings(json.getAsJsonArray("capturedTimestamps")));
        assertEquals(Arrays.asList("AWP1", "AWP12"), strings(json.getAsJsonArray("collections")));
        assertEquals(Arrays.asList("(pt,fccn,", "(pt,fccn,filesender,)/something"), strings(json.getAsJsonArray("surts")));
        List<String> domains = strings(json.getAsJsonArray("surtDomains"));
        assertTrue(domains.containsAll(Arrays.asList("(pt,fccn,)", "(pt,fccn,filesender,)", "(pt,fccn,filesender", "(pt,fccn", "(pt")));
        assertEquals("no repeated term", domains.size(), new java.util.HashSet<>(domains).size());
        JsonArray attributes = json.getAsJsonArray("attributeHashDay");
        assertTrue("decimal strings, not numbers", attributes.get(0).getAsJsonPrimitive().isString());
        assertNotNull(json.get("captureCount"));
    }
}
