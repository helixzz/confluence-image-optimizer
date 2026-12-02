# Security Policy

## Defense-in-Depth Architecture

Processing untrusted images on a Confluence Data Center host carries well-known risks (parser CVEs, decompression bombs, filename option injection, JVM OOM, and cache-based authorization bypass). This plugin enforces the following mandatory security boundaries:

1. **Pure-Java Zero-Decode Gate (`ImageHeaderInspector`)**
   - Strictly validates magic bytes (`JPEG`, `PNG`, static `WebP`) before launching any native subprocess.
   - Rejects/bypasses `SVG`, `PDF`, `TIFF`, `HEIF`, `EPS`, `GIF`, `APNG`, and animated `WebP`.
   - Parses image headers only (never `ImageIO.read` full-frame decoding) and blocks pixel bombs (`> 12000 px` per edge or `> 40 MP` total pixels) and oversized payloads (`> 50 MB`).
2. **Process-Isolated `libvips` Execution (`VipsImageProcessor`)**
   - Avoids in-process JNI WebP decoders so native parser faults cannot crash the Confluence JVM.
   - Invokes only a whitelisted absolute binary path (`/usr/bin/vips` or `/usr/local/bin/vips`) via `ProcessBuilder` with no shell.
   - Writes inputs/outputs into isolated `0700` UUID-named directories (`in.<ext>` / `out.<ext>`), completely blocking shell injection and `libvips` `[option]` filename injection.
   - Runs with a scrubbed environment (`VIPS_BLOCK_UNTRUSTED=1`, `VIPS_CONCURRENCY=1`, `VIPS_DISC_THRESHOLD=10m`, `MALLOC_ARENA_MAX=2`), bounded `Semaphore` concurrency, hard timeouts with process-tree termination, `nice -n 15`, `choom -n +500` (so Linux OOM Killer never targets the Confluence JVM), and `prlimit`.
   - Strips EXIF / GPS / XMP / IPTC metadata on output, keeping only safe ICC color profiles.
3. **Strict Authorization & Anti-Poisoning (`ImagePreviewServlet`)**
   - Every preview request checks `PermissionManager.hasPermission(user, VIEW, attachment)` and container page `VIEW` permission — never skipped on cache hits.
   - Accepts only numeric `attachmentId` and quantized width buckets (`320 / 640 / 960 / 1280 / 1920`), preventing SSRF and cache-explosion DoS.
   - Responds with `Cache-Control: private, max-age=86400, immutable`, `Vary: Accept`, `X-Content-Type-Options: nosniff`, and `Content-Security-Policy: default-src 'none'; sandbox`.
4. **Upload Filter & Frontend Hardening**
   - Unauthenticated upload requests are passed straight through without buffering or invoking `libvips`.
   - HTML rewriting uses Jsoup (never regex concatenation) and excludes editors, REST APIs, and Scroll PDF/Word exports.
   - Frontend "Load Original" validates same-origin `/download/(attachments|thumbnails)/\d+/` URLs to prevent DOM XSS or open redirects.

## Operational Recommendations

- **Keep `libvips` patched** via your OS package manager (`apt-get upgrade` / `dnf upgrade`) so upstream `libwebp` / `libpng` / `libjpeg` security fixes take effect immediately.
- **Nginx / CDN**: Never enable shared `proxy_cache` on `/plugins/servlet/img-opt/preview`.
- **Confluence 9.x UPM Uploads**: After installing or upgrading the `.jar`, you may remove `-Dupm.plugin.upload.enabled=true` from `setenv.sh` to restore Confluence 9's default upload-disabled baseline.

## Reporting a Vulnerability

Please open a private security advisory on GitHub Security Advisories for this repository instead of filing a public issue with exploit details.
