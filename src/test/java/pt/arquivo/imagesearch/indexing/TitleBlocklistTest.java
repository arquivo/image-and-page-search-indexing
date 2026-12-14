package pt.arquivo.imagesearch.indexing;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

import org.junit.Test;

import pt.arquivo.imagesearch.indexing.processors.DocumentInformationExtractor;

public class TitleBlocklistTest {

    private static int indexed(String html, String url) throws Exception {
        DocumentInformationExtractor extractor = new DocumentInformationExtractor("test");
        extractor.parseTextRecord(new ByteArrayInputStream(html.getBytes(StandardCharsets.UTF_8)), "text/html", "x.warc.gz",
                url, "20240101000000", 0, 200, "utf-8");
        return extractor.getEntries().size();
    }

    private static String page(String title, String body) {
        return "<html><head><meta charset=\"utf-8\"><title>" + title + "</title></head><body><p>" + body + "</p></body></html>";
    }

    @Test
    public void wholeTitlesFromTheListAreBlocked() {
        assertTrue(DocumentInformationExtractor.isBlockedTitle("Request Rejected"));
        assertTrue(DocumentInformationExtractor.isBlockedTitle("Request rejected"));
        assertTrue(DocumentInformationExtractor.isBlockedTitle("  Just a moment...\n"));
        assertTrue(DocumentInformationExtractor.isBlockedTitle("Attention  Required! |  Cloudflare"));
        assertTrue(DocumentInformationExtractor.isBlockedTitle("Página não encontrada"));
        assertTrue(DocumentInformationExtractor.isBlockedTitle("Error"));
        assertTrue(DocumentInformationExtractor.isBlockedTitle("Loading... Protected by AntiBot.Cloud"));
        assertTrue(DocumentInformationExtractor.isBlockedTitle("Inube Verification"));
        assertTrue(DocumentInformationExtractor.isBlockedTitle("Sorry, page error, please reload"));
    }

    @Test
    public void titlesThatOnlyMentionAnErrorAreKept() {
        assertFalse(DocumentInformationExtractor.isBlockedTitle(null));
        assertFalse(DocumentInformationExtractor.isBlockedTitle(""));
        assertFalse(DocumentInformationExtractor.isBlockedTitle("Error - Sunrise Communications AG"));
        assertFalse(DocumentInformationExtractor.isBlockedTitle("Trial and Error: a history of science"));
        assertFalse(DocumentInformationExtractor.isBlockedTitle("Page not found | Australian Human Rights Commission"));
        assertFalse(DocumentInformationExtractor.isBlockedTitle("Access Denied (2023 film)"));
        assertFalse(DocumentInformationExtractor.isBlockedTitle("Loading..."));
    }

    @Test
    public void wafPageIsNotIndexed() throws Exception {
        assertEquals(0, indexed(page("Request Rejected",
                "The requested URL was rejected. Please consult with your administrator. Your support ID is: 123"),
                "http://example.com/a"));
    }

    @Test
    public void errorPageServedAtRobotsTxtIsNotIndexed() throws Exception {
        assertEquals(0, indexed(page("404 Not Found", "The requested URL was not found on this server."),
                "http://example.com/robots.txt"));
    }

    @Test
    public void pageWhoseTitleMentionsAnErrorIsIndexed() throws Exception {
        assertEquals(1, indexed(page("Trial and Error: a history of science",
                "A long article about how scientists learn from their mistakes over the centuries."), "http://example.com/b"));
    }

    @Test
    public void bodyTextIsNotCheckedAgainstTheList() throws Exception {
        // Without a <title>, the start of the body stands in for it; that text is never matched against the list
        assertEquals(1, indexed("<html><body><p>Error</p><p>Our shop is open again after the holidays.</p></body></html>",
                "http://example.com/c"));
    }
}
