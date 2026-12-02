package com.helixzz.confluence.imgopt.filter;

import com.helixzz.confluence.imgopt.config.OptimizerSettings;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class HtmlImageRewriterTest {

    private final HtmlImageRewriter rewriter = new HtmlImageRewriter();
    private final OptimizerSettings settings = OptimizerSettings.defaults();

    @Test
    void rewritesMainContentEmbeddedImagesWithAdaptiveBucketsAndLazyLoad() {
        String html = "<html><body>"
                + "<header><img class=\"confluence-embedded-image\" src=\"/download/attachments/1/logo.png\" "
                + "data-linked-resource-type=\"attachment\" data-linked-resource-id=\"999\" "
                + "data-linked-resource-version=\"1\" data-linked-resource-content-type=\"image/png\"></header>"
                + "<div id=\"main-content\">"
                + "<img class=\"confluence-embedded-image\" width=\"333\" "
                + "src=\"/download/attachments/100001/a.png?version=2&amp;api=v2\" "
                + "data-image-src=\"/download/attachments/100001/a.png?version=2&amp;api=v2\" "
                + "data-linked-resource-id=\"200001\" data-linked-resource-version=\"2\" "
                + "data-linked-resource-type=\"attachment\" data-linked-resource-content-type=\"image/png\">"
                + "<img class=\"confluence-embedded-image\" height=\"250\" "
                + "src=\"/download/attachments/100001/b.jpg?version=1\" "
                + "data-image-src=\"/download/attachments/100001/b.jpg?version=1\" "
                + "data-linked-resource-id=\"200002\" data-linked-resource-version=\"1\" "
                + "data-linked-resource-type=\"attachment\" data-linked-resource-content-type=\"image/jpeg\">"
                + "<img class=\"confluence-embedded-image\" "
                + "src=\"/download/attachments/100001/anim.gif\" "
                + "data-linked-resource-id=\"200003\" data-linked-resource-version=\"1\" "
                + "data-linked-resource-type=\"attachment\" data-linked-resource-content-type=\"image/gif\">"
                + "</div></body></html>";

        HtmlImageRewriter.RewriteOutcome outcome = rewriter.rewritePageHtml(html, "", settings);
        assertEquals(2, outcome.rewrittenCount);

        Document doc = Jsoup.parse(outcome.html);
        // Header image outside #main-content must NOT be rewritten
        Element headerImg = doc.selectFirst("header img");
        assertNotNull(headerImg);
        assertEquals("/download/attachments/1/logo.png", headerImg.attr("src"));

        // Width=333 -> 2x=666 -> quantized to 960
        Element img1 = doc.selectFirst("img[data-linked-resource-id=200001]");
        assertNotNull(img1);
        assertEquals("lazy", img1.attr("loading"));
        assertEquals("async", img1.attr("decoding"));
        assertEquals("/plugins/servlet/img-opt/preview?attachmentId=200001&v=2&w=960", img1.attr("src"));
        assertEquals("/download/attachments/100001/a.png?version=2&api=v2", img1.attr("data-imgopt-orig-src"));

        // Height=250 -> estimated width 900 -> quantized to 960
        Element img2 = doc.selectFirst("img[data-linked-resource-id=200002]");
        assertNotNull(img2);
        assertEquals("/plugins/servlet/img-opt/preview?attachmentId=200002&v=1&w=960", img2.attr("src"));

        // GIF preserves original src but gets loading=lazy
        Element gifImg = doc.selectFirst("img[data-linked-resource-id=200003]");
        assertNotNull(gifImg);
        assertEquals("/download/attachments/100001/anim.gif", gifImg.attr("src"));
        assertEquals("lazy", gifImg.attr("loading"));
    }

    @Test
    void rejectsMalformedResourceIdToPreventInjection() {
        String html = "<div id=\"main-content\">"
                + "<img class=\"confluence-embedded-image\" "
                + "src=\"/download/attachments/1/x.png\" "
                + "data-linked-resource-id=\"123&quot; onload=alert(1)\" "
                + "data-linked-resource-version=\"1\" "
                + "data-linked-resource-type=\"attachment\" "
                + "data-linked-resource-content-type=\"image/png\">"
                + "</div>";
        HtmlImageRewriter.RewriteOutcome outcome = rewriter.rewritePageHtml(html, "", settings);
        assertEquals(0, outcome.rewrittenCount);
        assertEquals(html, outcome.html);
    }
}
