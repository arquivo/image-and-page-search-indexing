package pt.arquivo.imagesearch.indexing.utils;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

import org.apache.tika.sax.ContentHandlerDecorator;
import org.xml.sax.Attributes;
import org.xml.sax.ContentHandler;
import org.xml.sax.SAXException;

/**
 * Passes on the text of a page without its site-wide layout: menus, the page header (logo, login, cart, social links),
 * sidebars, search boxes and dialogs such as cookie notices. Headers, footers and asides inside an article or the main
 * content are kept (title, author, date, sources), and so is the page footer, which is where a site's address and contacts
 * usually are. Forms and hidden elements are kept too: some sites wrap the whole page in one.
 * <p>
 * Only text is dropped; elements still reach the wrapped handler. Needs {@link LayoutHtmlMapper}, or Tika strips the
 * layout elements and the role attribute before they get here.
 */
public class PageLayoutFilter extends ContentHandlerDecorator {

    /** Removed wherever they are. */
    private static final Set<String> ALWAYS_ELEMENTS = new HashSet<>(Arrays.asList("nav", "menu", "dialog"));
    private static final Set<String> ALWAYS_ROLES = new HashSet<>(Arrays.asList("navigation", "menu", "menubar", "search",
            "dialog", "alertdialog"));

    /** Removed only at page level, outside an article and the main content. */
    private static final Set<String> PAGE_LEVEL_ELEMENTS = new HashSet<>(Arrays.asList("header", "aside"));
    private static final Set<String> PAGE_LEVEL_ROLES = new HashSet<>(Arrays.asList("banner", "complementary"));

    private static final Set<String> CONTENT_ELEMENTS = new HashSet<>(Arrays.asList("article", "main"));
    private static final Set<String> CONTENT_ROLES = new HashSet<>(Arrays.asList("main", "article"));

    private static final int SKIP = 1, CONTENT = 2;

    /** What each open element started: SKIP, CONTENT or nothing. */
    private final Deque<Integer> open = new ArrayDeque<>();
    private int skipping;
    private int inContent;
    private boolean removedAny;

    public PageLayoutFilter(ContentHandler handler) {
        super(handler);
    }

    /** True if some layout text was left out. */
    public boolean removedAny() {
        return removedAny;
    }

    @Override
    public void startElement(String uri, String localName, String qName, Attributes atts) throws SAXException {
        String name = localName.toLowerCase(Locale.ROOT);
        String role = atts.getValue("role");
        role = role == null ? "" : role.trim().toLowerCase(Locale.ROOT);
        int kind = 0;
        if (skipping == 0) {
            if (ALWAYS_ELEMENTS.contains(name) || ALWAYS_ROLES.contains(role)
                    || inContent == 0 && (PAGE_LEVEL_ELEMENTS.contains(name) || PAGE_LEVEL_ROLES.contains(role))) {
                kind = SKIP;
                skipping++;
                removedAny = true;
            } else if (CONTENT_ELEMENTS.contains(name) || CONTENT_ROLES.contains(role)) {
                kind = CONTENT;
                inContent++;
            }
        }
        open.push(kind);
        super.startElement(uri, localName, qName, atts);
    }

    @Override
    public void endElement(String uri, String localName, String qName) throws SAXException {
        super.endElement(uri, localName, qName);
        Integer kind = open.poll();
        if (kind == null)
            return;
        if (kind == SKIP) {
            skipping--;
            // keeps the words on either side of a removed inline menu apart
            if (skipping == 0)
                super.characters(new char[] { ' ' }, 0, 1);
        } else if (kind == CONTENT) {
            inContent--;
        }
    }

    @Override
    public void characters(char[] ch, int start, int length) throws SAXException {
        if (skipping == 0)
            super.characters(ch, start, length);
    }

    @Override
    public void ignorableWhitespace(char[] ch, int start, int length) throws SAXException {
        if (skipping == 0)
            super.ignorableWhitespace(ch, start, length);
    }
}
