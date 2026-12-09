package pt.arquivo.imagesearch.indexing.data.serializers;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonSerializationContext;
import com.google.gson.JsonSerializer;
import pt.arquivo.imagesearch.indexing.data.TextDocumentData;
import pt.arquivo.imagesearch.indexing.utils.CaptureFields;

import java.lang.reflect.Type;
import java.util.ArrayList;
import java.util.List;

/**
 * Configures JsonSerializable to export the object in the desired JSON format
 * Used in the COMPACT export format
 */
public class TextDocumentDataSerializer implements JsonSerializer<TextDocumentData> {

    /**
     * Converts the object into a JSON ready for writing
     *
     * @param src object to export
     * @param typeOfSrc (unused)
     * @param context Hadoop context
     * @return JsonElement ready for export
     */
    @Override
    public JsonElement serialize(TextDocumentData src, Type typeOfSrc, JsonSerializationContext context) {
        JsonObject obj = new JsonObject();
        //obj.addProperty("type", "document");

        obj.addProperty("id", src.getId());
        //obj.addProperty("digestContainer", src.getDigestContainer());

        //obj.addProperty("id", src.getDigestContainer());


        // The fields that describe the captures are all computed from the same captures (at most
        // CaptureFields.MAX_CAPTURES, the oldest), so that they never disagree with each other.
        List<CaptureFields.Capture> captures = CaptureFields.select(src.getUrlTimestamp());
        List<String> surtTimestampCollection = new ArrayList<>();
        List<String> capturedTimestamps = new ArrayList<>();
        List<String> attributeHashDay = new ArrayList<>();
        List<String> surtDomains = new ArrayList<>();
        List<String> captureCollections = new ArrayList<>();
        List<String> captureSurts = new ArrayList<>();
        for (CaptureFields.Capture capture : captures) {
            surtTimestampCollection.add(CaptureFields.surtTimestampCollection(capture));
            String capturedTimestamp = CaptureFields.capturedTimestamp(capture);
            if (capturedTimestamp != null)
                capturedTimestamps.add(capturedTimestamp);
            attributeHashDay.addAll(CaptureFields.attributeHashDay(capture));
            surtDomains.addAll(CaptureFields.surtDomains(capture.surt));
            captureCollections.add(capture.collection);
            captureSurts.add(capture.surt);
        }

        obj.add("collections", context.serialize(captures.isEmpty() ? src.getCollection() : CaptureFields.distinct(captureCollections)));

        obj.add("collectionOldest", context.serialize(src.getCollection().get(0)));
        if (src.getContent() != null && !src.getContent().isEmpty())
            obj.add("content", context.serialize(src.getContent()));
        
        if (src.getMetadata() != null && !src.getMetadata().isEmpty())
            obj.add("metadata", context.serialize(src.getMetadata()));
        obj.addProperty("type", src.getMimeTypeDetected());
        //obj.addProperty("typeReported", src.getMimeTypeReported());
        //obj.addProperty("tstamp", src.getTimestampString());
        obj.addProperty("dateOldest", src.getTimestampFormatted());
        obj.addProperty("dateLatest", src.getTimestampLatestFormatted());
        obj.addProperty("timeRange", src.getTimerange());
        //obj.add("host", context.serialize(src.getHost()));

        obj.add("surtTimestampCollection", context.serialize(surtTimestampCollection));
        obj.add("capturedTimestamps", context.serialize(capturedTimestamps));
        // decimal strings: they are 63-bit numbers, and are only ever merged by update-script.js
        obj.add("attributeHashDay", context.serialize(attributeHashDay));
        obj.add("surtDomains", context.serialize(CaptureFields.distinct(surtDomains)));

        //obj.add("urls", context.serialize(src.getURL()));
        obj.add("surts", context.serialize(captures.isEmpty() ? src.getSurts() : CaptureFields.distinct(captureSurts)));
        if (src.getTitle() != null && !src.getTitle().isEmpty())
            obj.add("title", context.serialize(src.getTitle()));
        obj.add("urlTokens", context.serialize(src.getURLTokens()));
 
        //obj.addProperty("warc", src.getWarc());
        //obj.addProperty("warcOffset", src.getWarcOffset());
        obj.addProperty("surtOldest", src.getSurts().get(0));
        //obj.addProperty("url", src.getURL().get(0));
        //obj.addProperty("protocol", src.getProtocol());
        //obj.addProperty("urlHash", src.getURLHash());
        //obj.add("outlinks", context.serialize(src.getOutlinks()));
        
        obj.add("inlinksInternal", context.serialize(src.getInlinkSurtsInternal().size()));
        obj.add("inlinksExternal", context.serialize(src.getInlinkSurtsExternal().size()));
        
        obj.add("inlinkAnchorsInternal", context.serialize(src.getConcatedInlinkAnchorsInternal()));
        obj.add("inlinkAnchorsExternal", context.serialize(src.getConcatedInlinkAnchorsExternal()));
        obj.add("captureCount", context.serialize(src.getCaptureCount()));

        obj.addProperty("language", src.getLanguage());
        obj.addProperty("languageConfidence", src.getLanguageConfidence());
        obj.addProperty("fileExtension", src.getFileExtension());

        //obj.addProperty("safe", 0);
        //obj.addProperty("reputation", 0.5);
        //obj.addProperty("blocked", 0);

        return obj;
    }
}
