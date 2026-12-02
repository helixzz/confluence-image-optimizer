package com.helixzz.confluence.imgopt.filter;

import com.helixzz.confluence.imgopt.config.OptimizerSettings;
import com.helixzz.confluence.imgopt.config.OptimizerSettingsService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.servlet.Filter;
import javax.servlet.FilterChain;
import javax.servlet.FilterConfig;
import javax.servlet.ServletException;
import javax.servlet.ServletOutputStream;
import javax.servlet.ServletRequest;
import javax.servlet.ServletResponse;
import javax.servlet.WriteListener;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import javax.servlet.http.HttpServletResponseWrapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

/**
 * Rewrites view-page HTML responses to use lazy loading and adaptive previews.
 * Strictly skips editors, Scroll PDF/Word exporters, print/export views, REST APIs, and binary responses.
 */
public class PageImageRewriteFilter implements Filter {

    private static final Logger log = LoggerFactory.getLogger(PageImageRewriteFilter.class);
    private static final int MAX_BUFFER_HTML_BYTES = 5 * 1024 * 1024; // 5 MB safety cap

    private final OptimizerSettingsService settingsService;
    private final HtmlImageRewriter rewriter;

    public PageImageRewriteFilter(OptimizerSettingsService settingsService, HtmlImageRewriter rewriter) {
        this.settingsService = settingsService;
        this.rewriter = rewriter;
    }

    @Override
    public void init(FilterConfig filterConfig) {
        // no-op
    }

    @Override
    public void destroy() {
        // no-op
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        if (!(request instanceof HttpServletRequest req) || !(response instanceof HttpServletResponse resp)) {
            chain.doFilter(request, response);
            return;
        }
        if (!isEligibleViewPageRequest(req)) {
            chain.doFilter(request, response);
            return;
        }

        OptimizerSettings settings = settingsService.getSettings();
        if (!settings.isPreviewEnabled()) {
            chain.doFilter(request, response);
            return;
        }

        BufferingHtmlResponseWrapper wrapper = new BufferingHtmlResponseWrapper(resp);
        chain.doFilter(request, wrapper);
        wrapper.flushBufferToInternal();

        byte[] captured = wrapper.getCapturedBytes();
        if (wrapper.isPassThrough() || captured == null) {
            return;
        }

        if (wrapper.getStatusCode() == HttpServletResponse.SC_OK
                && wrapper.isHtmlResponse()
                && !wrapper.hasContentEncoding()
                && captured.length > 0
                && captured.length <= MAX_BUFFER_HTML_BYTES) {
            try {
                Charset cs = resolveCharset(wrapper.getCharacterEncoding());
                String html = new String(captured, cs);
                HtmlImageRewriter.RewriteOutcome outcome =
                        rewriter.rewritePageHtml(html, req.getContextPath(), settings);
                if (outcome.rewrittenCount > 0) {
                    byte[] outBytes = outcome.html.getBytes(cs);
                    resp.setHeader("X-ImgOpt-Rewritten", Integer.toString(outcome.rewrittenCount));
                    resp.setContentLength(outBytes.length);
                    resp.getOutputStream().write(outBytes);
                    return;
                }
            } catch (Exception e) {
                log.warn("HTML image rewrite failed safely (writing original HTML): {}", e.getMessage());
            }
        }

        // Write original unmodified bytes
        if (captured.length > 0) {
            resp.setContentLength(captured.length);
            resp.getOutputStream().write(captured);
        }
    }

    static boolean isEligibleViewPageRequest(HttpServletRequest req) {
        if (!"GET".equalsIgnoreCase(req.getMethod())) {
            return false;
        }
        String uri = req.getRequestURI();
        if (uri == null) {
            return false;
        }
        String lowerUri = uri.toLowerCase();
        // Exclude editors, attachments pages, exports, Scroll PDF/Word, REST, plugins
        if (lowerUri.contains("editpage")
                || lowerUri.contains("export")
                || lowerUri.contains("scroll")
                || lowerUri.contains("attachments")
                || lowerUri.contains("viewinfo")
                || lowerUri.contains("diffpages")
                || lowerUri.contains("viewpreviousversions")
                || lowerUri.contains("/rest/")
                || lowerUri.contains("/plugins/")
                || lowerUri.contains("/download/")) {
            return false;
        }

        String qs = req.getQueryString();
        if (qs != null) {
            String lowerQs = qs.toLowerCase();
            if (lowerQs.contains("decorator=printable")
                    || lowerQs.contains("decorator=none")
                    || lowerQs.contains("outputtype=")
                    || lowerQs.contains("action=edit")
                    || lowerQs.contains("imgopt=original")) {
                return false;
            }
        }

        String accept = req.getHeader("Accept");
        if (accept != null && !accept.contains("text/html") && !accept.contains("*/*")) {
            return false;
        }

        return lowerUri.contains("/pages/")
                || lowerUri.contains("/display/")
                || lowerUri.contains("/spaces/");
    }

    private static Charset resolveCharset(String encoding) {
        if (encoding != null && !encoding.isBlank()) {
            try {
                return Charset.forName(encoding);
            } catch (Exception ignored) {
                // fallback UTF-8
            }
        }
        return StandardCharsets.UTF_8;
    }

    private static final class BufferingHtmlResponseWrapper extends HttpServletResponseWrapper {
        private final ByteArrayOutputStream buffer = new ByteArrayOutputStream(32 * 1024);
        private ServletOutputStream outStream;
        private PrintWriter writer;
        private int statusCode = SC_OK;
        private boolean passThrough = false;
        private boolean hasContentEncoding = false;

        BufferingHtmlResponseWrapper(HttpServletResponse response) {
            super(response);
        }

        @Override
        public void setStatus(int sc) {
            this.statusCode = sc;
            super.setStatus(sc);
        }

        @Override
        public void sendError(int sc) throws IOException {
            this.statusCode = sc;
            this.passThrough = true;
            super.sendError(sc);
        }

        @Override
        public void sendError(int sc, String msg) throws IOException {
            this.statusCode = sc;
            this.passThrough = true;
            super.sendError(sc, msg);
        }

        @Override
        public void sendRedirect(String location) throws IOException {
            this.statusCode = SC_MOVED_TEMPORARILY;
            this.passThrough = true;
            super.sendRedirect(location);
        }

        @Override
        public void setHeader(String name, String value) {
            if ("Content-Length".equalsIgnoreCase(name)) {
                return; // length may change after rewrite
            }
            if ("Content-Encoding".equalsIgnoreCase(name) && value != null && !value.isBlank()) {
                this.hasContentEncoding = true;
            }
            super.setHeader(name, value);
        }

        @Override
        public void addHeader(String name, String value) {
            if ("Content-Length".equalsIgnoreCase(name)) {
                return;
            }
            if ("Content-Encoding".equalsIgnoreCase(name) && value != null && !value.isBlank()) {
                this.hasContentEncoding = true;
            }
            super.addHeader(name, value);
        }

        @Override
        public void setContentLength(int len) {
            // deferred until rewrite completes
        }

        @Override
        public void setContentLengthLong(long len) {
            // deferred until rewrite completes
        }

        @Override
        public ServletOutputStream getOutputStream() throws IOException {
            if (passThrough) {
                return super.getOutputStream();
            }
            if (outStream == null) {
                outStream = new ServletOutputStream() {
                    @Override
                    public void write(int b) throws IOException {
                        writeBytes(new byte[]{(byte) b}, 0, 1);
                    }

                    @Override
                    public void write(byte[] b, int off, int len) throws IOException {
                        writeBytes(b, off, len);
                    }

                    private void writeBytes(byte[] b, int off, int len) throws IOException {
                        if (passThrough) {
                            getResponse().getOutputStream().write(b, off, len);
                            return;
                        }
                        if (!isHtmlResponse() && getContentType() != null) {
                            switchToPassThrough();
                            getResponse().getOutputStream().write(b, off, len);
                            return;
                        }
                        if (buffer.size() + len > MAX_BUFFER_HTML_BYTES) {
                            switchToPassThrough();
                            getResponse().getOutputStream().write(b, off, len);
                            return;
                        }
                        buffer.write(b, off, len);
                    }

                    @Override
                    public boolean isReady() {
                        return true;
                    }

                    @Override
                    public void setWriteListener(WriteListener writeListener) {
                        // no-op
                    }
                };
            }
            return outStream;
        }

        @Override
        public PrintWriter getWriter() throws IOException {
            if (passThrough) {
                return super.getWriter();
            }
            if (writer == null) {
                Charset cs = resolveCharset(getCharacterEncoding());
                writer = new PrintWriter(new OutputStreamWriter(getOutputStream(), cs), false);
            }
            return writer;
        }

        private void switchToPassThrough() throws IOException {
            passThrough = true;
            if (buffer.size() > 0) {
                getResponse().getOutputStream().write(buffer.toByteArray());
                buffer.reset();
            }
        }

        void flushBufferToInternal() {
            if (writer != null) {
                writer.flush();
            }
        }

        boolean isPassThrough() {
            return passThrough;
        }

        int getStatusCode() {
            return statusCode;
        }

        boolean hasContentEncoding() {
            return hasContentEncoding;
        }

        boolean isHtmlResponse() {
            String ct = getContentType();
            return ct != null && ct.toLowerCase().startsWith("text/html");
        }

        byte[] getCapturedBytes() {
            return passThrough ? null : buffer.toByteArray();
        }
    }
}
