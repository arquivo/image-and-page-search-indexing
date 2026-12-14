package pt.arquivo.imagesearch.indexing;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;

import org.junit.Test;

import pt.arquivo.imagesearch.indexing.data.TextDocumentData;
import pt.arquivo.imagesearch.indexing.processors.DocumentInformationExtractor;

public class EmbeddedContentTest {

    private static String indexedText(String html) throws Exception {
        DocumentInformationExtractor extractor = new DocumentInformationExtractor("test");
        extractor.parseTextRecord(new ByteArrayInputStream(html.getBytes(StandardCharsets.UTF_8)), "text/html", "x.warc.gz",
                "http://example.pt/a", "20240101000000", 0, 200, "utf-8");
        assertEquals(1, extractor.getEntries().size());
        TextDocumentData doc = extractor.getEntries().values().iterator().next();
        return String.join(" ", doc.getContent());
    }

    private static String dataUri(String type, String body) {
        return "data:" + type + ";base64," + Base64.getEncoder().encodeToString(body.getBytes(StandardCharsets.UTF_8));
    }

    private static String page(String src) {
        return "<html><head><title>Página</title></head><body><p>O texto da página, que deve ser indexado.</p>"
                + "<img src=\"" + src + "\"><a href=\"" + src + "\">anexo</a></body></html>";
    }

    @Test
    public void inlineImagesAddNothing() throws Exception {
        String svg = "<svg xmlns=\"http://www.w3.org/2000/svg\"><text x=\"0\" y=\"10\">TextoDentroDaImagem</text></svg>";
        String text = indexedText(page(dataUri("image/svg+xml", svg)));
        assertTrue(text, text.contains("O texto da página"));
        assertFalse(text, text.contains("TextoDentroDaImagem"));
    }

    @Test
    public void inlineTextIsStillParsed() throws Exception {
        String text = indexedText(page(dataUri("text/plain", "TextoDoAnexoEmbutido")));
        assertTrue(text, text.contains("TextoDoAnexoEmbutido"));
    }
}
