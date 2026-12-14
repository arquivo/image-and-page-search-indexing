package pt.arquivo.imagesearch.indexing.utils;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

import org.apache.tika.parser.html.DefaultHtmlMapper;

/**
 * Tika's default mapper, plus the HTML5 layout elements, div and the ARIA role attribute. The default mapper drops all
 * of them (their text is kept, the tags are not), so without this {@link PageLayoutFilter} could not tell a menu from an
 * article. Everything the default mapper discards (script, style...) is still discarded.
 * The page's full text is unchanged: Tika ends a line after a div whether it is passed on or not, and the HTML5
 * elements end none.
 * <p>
 * Needs {@link LayoutHtmlSchema}, or TagSoup drops the HTML5 elements first.
 */
public class LayoutHtmlMapper extends DefaultHtmlMapper {

    public static final LayoutHtmlMapper INSTANCE = new LayoutHtmlMapper();

    static final Set<String> LAYOUT_ELEMENTS = new HashSet<>(Arrays.asList("header", "footer", "nav", "aside", "main",
            "article", "section", "menu", "dialog"));

    @Override
    public String mapSafeElement(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        if (LAYOUT_ELEMENTS.contains(lower))
            return lower;
        if (lower.equals("div"))
            return "div";
        return super.mapSafeElement(name);
    }

    @Override
    public String mapSafeAttribute(String elementName, String attributeName) {
        if ("role".equalsIgnoreCase(attributeName))
            return "role";
        return super.mapSafeAttribute(elementName, attributeName);
    }
}
