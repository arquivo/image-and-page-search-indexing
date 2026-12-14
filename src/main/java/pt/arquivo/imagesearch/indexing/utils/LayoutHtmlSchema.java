package pt.arquivo.imagesearch.indexing.utils;

import org.ccil.cowan.tagsoup.HTMLSchema;

/**
 * TagSoup's HTML 4 schema, plus the HTML5 layout elements. Tika parses with ignore-bogons on, so without this TagSoup drops
 * header, nav, main... (keeping their text) before {@link LayoutHtmlMapper} sees them. They get the content model of a div.
 */
public class LayoutHtmlSchema extends HTMLSchema {

    private static final String[] HTML5_LAYOUT = { "header", "footer", "nav", "aside", "main", "article", "section",
            "dialog" };

    /** Read-only once built, so one is shared, as Tika does with its own. */
    public static final LayoutHtmlSchema INSTANCE = new LayoutHtmlSchema();

    public LayoutHtmlSchema() {
        super();
        for (String name : HTML5_LAYOUT) {
            // what a div holds and where it goes
            elementType(name, M_PCDATA | M_INLINE | M_BLOCK, M_BLOCK, 0);
            parent(name, "body");
        }
    }
}
