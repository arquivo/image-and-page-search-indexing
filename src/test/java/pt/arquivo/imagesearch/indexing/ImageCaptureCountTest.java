package pt.arquivo.imagesearch.indexing;

import static org.junit.Assert.assertEquals;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.Test;

import pt.arquivo.imagesearch.indexing.data.FullImageMetadata;
import pt.arquivo.imagesearch.indexing.data.ImageData;
import pt.arquivo.imagesearch.indexing.data.PageImageData;
import pt.arquivo.imagesearch.indexing.processors.ImageInformationMerger;

/**
 * Replays the image pipeline (map, reduce by image SURT and split by digest, merge by digest) and checks that each
 * digest counts only its own image and page captures.
 */
public class ImageCaptureCountTest {

    private static ImageData image(String surt, String digest, String timestamp) {
        ImageData image = new ImageData("hash-" + surt, timestamp, "http://" + surt, surt, "image/png", "image/png",
                "collection", new byte[]{1}, "warc", 0);
        image.setContentHash(digest);
        return image;
    }

    private static PageImageData page(String surt, String alt, String timestamp) {
        return new PageImageData("page", "", alt, "", "", "title", "", "http://" + surt, surt, 1, timestamp,
                "http://example.pt/page", "example.pt", "http", "img", "warc", 0, "collection");
    }

    /** Copies a record the way Hadoop does between stages. */
    private static FullImageMetadata roundTrip(FullImageMetadata metadata) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        metadata.write(new DataOutputStream(bytes));
        FullImageMetadata copy = new FullImageMetadata();
        copy.readFields(new DataInputStream(new ByteArrayInputStream(bytes.toByteArray())));
        return copy;
    }

    /**
     * @param bySurt the image and page captures found for each image SURT, all in one map task each
     * @return the merged record of each digest
     */
    private static Map<String, FullImageMetadata> pipeline(Map<String, List<Object>> bySurt) throws IOException {
        Map<String, List<Object>> byDigest = new HashMap<>();
        for (List<Object> captures : bySurt.values()) {
            FullImageMetadata mapped = new FullImageMetadata();
            for (Object capture : captures) {
                if (capture instanceof ImageData)
                    mapped.addImageData((ImageData) capture);
                else
                    mapped.addPageImageData((PageImageData) capture);
            }

            ImageInformationMerger merger = new ImageInformationMerger();
            merger.mergeAll(Arrays.<Object>asList(roundTrip(mapped)));
            for (Map.Entry<String, FullImageMetadata> split : merger.getBestMatch().splitByDigest().entrySet())
                byDigest.computeIfAbsent(split.getKey(), k -> new ArrayList<>()).add(roundTrip(split.getValue()));
        }

        Map<String, FullImageMetadata> merged = new HashMap<>();
        for (Map.Entry<String, List<Object>> entry : byDigest.entrySet()) {
            ImageInformationMerger merger = new ImageInformationMerger();
            merger.mergeAll(entry.getValue());
            merged.put(entry.getKey(), merger.getBestMatch());
        }
        return merged;
    }

    @Test
    public void countsOnlyTheDigestsOwnCapturesWhenAnImageUrlChanges() throws IOException {
        Map<String, List<Object>> bySurt = new HashMap<>();
        bySurt.put("pt,example)/img.png", Arrays.asList(
                image("pt,example)/img.png", "X", "20200101000000"),
                image("pt,example)/img.png", "X", "20200201000000"),
                image("pt,example)/img.png", "Y", "20200301000000"),
                page("pt,example)/img.png", "a", "20200101000000"),
                page("pt,example)/img.png", "a", "20200201000000"),
                page("pt,example)/img.png", "b", "20200301000000")));

        Map<String, FullImageMetadata> merged = pipeline(bySurt);

        assertEquals(2, merged.get("X").getMatchingImages());
        assertEquals(2, merged.get("X").getMatchingPages());
        assertEquals(1, merged.get("Y").getMatchingImages());
        assertEquals(1, merged.get("Y").getMatchingPages());
    }

    @Test
    public void countsEveryRecordEvenWithTheSameTimestamp() throws IOException {
        Map<String, List<Object>> bySurt = new HashMap<>();
        bySurt.put("pt,example)/img.png", Arrays.asList(
                image("pt,example)/img.png", "X", "20200101000000"),
                image("pt,example)/img.png", "X", "20200101000000"),
                page("pt,example)/img.png", "a", "20200101000000")));

        Map<String, FullImageMetadata> merged = pipeline(bySurt);

        assertEquals(2, merged.get("X").getMatchingImages());
        assertEquals(1, merged.get("X").getMatchingPages());
    }

    @Test
    public void addsUpADigestsCapturesAcrossImageUrls() throws IOException {
        Map<String, List<Object>> bySurt = new HashMap<>();
        bySurt.put("pt,example)/a.png", Arrays.asList(
                image("pt,example)/a.png", "X", "20200101000000"),
                page("pt,example)/a.png", "a", "20200101000000")));
        bySurt.put("pt,example)/b.png", Arrays.asList(
                image("pt,example)/b.png", "X", "20200201000000"),
                page("pt,example)/b.png", "b", "20200201000000")));

        Map<String, FullImageMetadata> merged = pipeline(bySurt);

        assertEquals(2, merged.get("X").getMatchingImages());
        assertEquals(2, merged.get("X").getMatchingPages());
    }
}
