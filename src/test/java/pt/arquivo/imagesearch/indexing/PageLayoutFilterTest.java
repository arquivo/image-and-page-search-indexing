package pt.arquivo.imagesearch.indexing;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;

import org.apache.tika.metadata.Metadata;
import org.apache.tika.parser.ParseContext;
import org.apache.tika.parser.html.HtmlMapper;
import org.apache.tika.parser.html.HtmlParser;
import org.apache.tika.sax.BodyContentHandler;
import org.apache.tika.sax.Link;
import org.apache.tika.sax.LinkContentHandler;
import org.apache.tika.sax.TeeContentHandler;
import org.ccil.cowan.tagsoup.Schema;
import org.junit.Test;

import pt.arquivo.imagesearch.indexing.utils.LayoutHtmlMapper;
import pt.arquivo.imagesearch.indexing.utils.LayoutHtmlSchema;
import pt.arquivo.imagesearch.indexing.utils.PageLayoutFilter;

public class PageLayoutFilterTest {

    private static class Result {
        String full, main, plainTika;
        int links;
        boolean removed;
    }

    private static Result parse(String html) throws Exception {
        Result r = new Result();
        BodyContentHandler full = new BodyContentHandler(-1);
        BodyContentHandler main = new BodyContentHandler(-1);
        PageLayoutFilter filter = new PageLayoutFilter(main);
        LinkContentHandler links = new LinkContentHandler();
        ParseContext context = new ParseContext();
        context.set(HtmlMapper.class, LayoutHtmlMapper.INSTANCE);
        context.set(Schema.class, LayoutHtmlSchema.INSTANCE);
        new HtmlParser().parse(new ByteArrayInputStream(html.getBytes(StandardCharsets.UTF_8)),
                new TeeContentHandler(full, filter, links), new Metadata(), context);
        r.full = full.toString();
        r.main = main.toString();
        r.removed = filter.removedAny();
        for (Link l : links.getLinks())
            if (l.isAnchor())
                r.links++;

        BodyContentHandler plain = new BodyContentHandler(-1);
        new HtmlParser().parse(new ByteArrayInputStream(html.getBytes(StandardCharsets.UTF_8)), plain, new Metadata(),
                new ParseContext());
        r.plainTika = plain.toString();
        return r;
    }

    private static final String PAGE = "<html><head><title>T</title><style>.x{color:red}</style></head><body>"
            + "<header><a href='/'>LogoSite</a> Entrar Carrinho</header>"
            + "<nav><a href='/a'>MenuA</a> <a href='/b'>MenuB</a></nav>"
            + "<main><article><header><h1>Título do artigo</h1><p>Por Autora, 3 de maio</p></header>"
            + "<p>Corpo do artigo.</p><aside>Nota do artigo</aside></article></main>"
            + "<aside>Mais lidas lista</aside>"
            + "<div role='search'>Pesquisar</div>"
            + "<footer>Rua Direita 1, Lisboa · 210 000 000</footer>"
            + "<script>var hidden = 1;</script></body></html>";

    @Test
    public void removesPageLayout() throws Exception {
        Result r = parse(PAGE);
        assertTrue(r.removed);
        assertFalse(r.main.contains("LogoSite"));
        assertFalse(r.main.contains("MenuA"));
        assertFalse(r.main.contains("Mais lidas"));
        assertFalse(r.main.contains("Pesquisar"));
    }

    @Test
    public void keepsArticleHeaderAsideAndPageFooter() throws Exception {
        Result r = parse(PAGE);
        assertTrue(r.main.contains("Título do artigo"));
        assertTrue(r.main.contains("Por Autora"));
        assertTrue(r.main.contains("Corpo do artigo."));
        assertTrue(r.main.contains("Nota do artigo"));
        assertTrue(r.main.contains("Rua Direita 1"));
    }

    @Test
    public void fullTextAndLinksUnchanged() throws Exception {
        Result r = parse(PAGE);
        assertEquals(r.plainTika, r.full);
        assertTrue(r.full.contains("MenuA"));
        assertFalse(r.full.contains("var hidden"));
        assertEquals(3, r.links);
    }

    @Test
    public void ariaRolesAndNesting() throws Exception {
        Result r = parse("<html><body><div role='banner'>Banner <div role='navigation'>Nav</div></div>"
                + "<div role='main'><div role='complementary'>Caixa no conteúdo</div>Texto</div>"
                + "<p>antes<menu><li>Menu</li></menu>depois</p></body></html>");
        assertFalse(r.main.contains("Banner"));
        assertFalse(r.main.contains("Nav"));
        assertTrue(r.main.contains("Caixa no conteúdo"));
        assertTrue(r.main.contains("Texto"));
        assertFalse(r.main.contains("Menu"));
        assertTrue(r.main.matches("(?s).*antes\\s+depois.*"));
    }

    @Test
    public void pageWithoutLayoutIsUntouched() throws Exception {
        Result r = parse("<html><body><div><p>Só texto</p></div><form><p>No formulário</p></form></body></html>");
        assertFalse(r.removed);
        assertEquals(r.full, r.main);
    }
}
