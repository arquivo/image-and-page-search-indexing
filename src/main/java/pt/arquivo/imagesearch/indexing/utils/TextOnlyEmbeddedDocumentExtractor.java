package pt.arquivo.imagesearch.indexing.utils;

import java.util.Locale;

import org.apache.tika.extractor.ParsingEmbeddedDocumentExtractor;
import org.apache.tika.metadata.Metadata;
import org.apache.tika.parser.ParseContext;

/**
 * Parses what a record embeds, except images. An image gives a page no text (OCR is off), so decoding one is wasted work:
 * pages inline icons, logos and photos as data: URIs, often hundreds of kilobytes of base64 each. Documents and archive
 * members are still parsed for their text.
 */
public class TextOnlyEmbeddedDocumentExtractor extends ParsingEmbeddedDocumentExtractor {

    public TextOnlyEmbeddedDocumentExtractor(ParseContext context) {
        super(context);
    }

    @Override
    public boolean shouldParseEmbedded(Metadata metadata) {
        String type = metadata.get(Metadata.CONTENT_TYPE);
        if (type != null && type.trim().toLowerCase(Locale.ROOT).startsWith("image/"))
            return false;
        return super.shouldParseEmbedded(metadata);
    }
}
