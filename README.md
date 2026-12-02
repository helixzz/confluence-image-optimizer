<div align="center">

# Confluence Image Optimizer

**High-performance, defense-in-depth image compression & lazy adaptive preview plugin for Confluence Data Center 9.x**

[![License](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)
[![Confluence DC](https://img.shields.io/badge/Confluence_DC-9.5.x_(Platform_7)-0052CC.svg)](https://www.atlassian.com/software/confluence)
[![Java](https://img.shields.io/badge/Java-17%20%7C%2021-orange.svg)](https://adoptium.net/)
[![Engine](https://img.shields.io/badge/Engine-libvips_8.x-00875A.svg)](https://www.libvips.org/)

English | [简体中文](README.zh-CN.md)

</div>

---

## Why This Plugin?

Image-heavy Confluence Data Center pages (e.g., 50–100+ embedded high-megapixel photos or clipboard-pasted PNGs) suffer from severe performance degradation:
- Confluence renders every `<ac:image>` with **no `loading="lazy"`** and points `src` directly to full-resolution `/download/attachments/...` originals.
- A single `5712 × 4284` (24.5 MP) photo decodes to **~98 MB of RGBA bitmap RAM** in the browser — even when displayed at `width="333"`. Opening a 100-image page can easily download **90+ MB** and spike browser CPU & memory into gigabytes.
- Built-in Confluence thumbnails are small, blurry, or silently fail on ultra-high-resolution images.

**Confluence Image Optimizer** solves both the **upload side** and the **viewing side** — with zero database modification and zero vendor lock-in.

---

## Real-World Benchmark

<p align="center">
  <img src="docs/images/benchmark.svg" alt="Real-World Benchmark" width="100%">
</p>

| Scenario | Before | After | Savings |
| :--- | ---: | ---: | ---: |
| 10-image heavy page sample (24.5 MP originals) | `13.29 MB` | `1.00 MB` (WebP) | **-92.5%** |
| Single 24.5 MP photo inline preview (`640w` WebP) | `2.20 MB` | `75.7 KB` | **-96.6%** |
| Single 24.5 MP photo lightbox preview (`1080p` WebP) | `2.20 MB` | `631 KB` | **-72.0%** |
| Clipboard-pasted RGB PNG upload (same dimensions) | `3,056 KB` | `120.6 KB` (JPEG) | **-96.1%** |
| Transparent RGBA PNG upload (alpha preserved) | `213.0 KB` | `2.7 KB` (PNG) | **-98.7%** |

---

## Key Features & UI Showcase

<p align="center">
  <img src="docs/images/ui-showcase.svg" alt="UI and Admin Controls Showcase" width="100%">
</p>

### 1. Server-Side Upload Compression (Original Dimensions Preserved)
- **Covers all upload channels**: Editor paste / drag-and-drop (`/plugins/drag-and-drop/upload.action`), Attachments form (`/pages/doattachfile.action`), and REST API (`/rest/api/content/{id}/child/attachment`).
- **Default-ON toggle in the UI**: Injects an `Auto-Compress Images: ON / OFF` toggle into the editor toolbar and attachment upload form (checked by default; uncheck anytime to upload the untouched original). Admins can also enforce compression globally.
- **Dimension-preserving smart re-encoding**:
  - **`COMPATIBLE` mode (default)**: Opaque PNGs → high-quality progressive JPEG (`optimize_coding`, `interlace`, `keep=icc`); PNGs with real transparency → lossless optimized PNG; JPEGs → auto-rotated optimized JPEG. **100% compatible with Scroll PDF Exporter & Scroll Word Exporter.**
  - **`WEBP` mode (optional)**: Re-encodes static PNG/JPEG/WebP uploads to WebP for maximum storage reduction.
- **Safety net**: Only replaces the upload if size drops by at least the configured threshold (default `5%`). GIFs, APNGs, animated WebPs, SVGs, oversized files, or any processing failure transparently fall back to the original upload (**Fail-Open**).

### 2. Lazy Loading, Adaptive Previews & 1080p Lightbox
- **Zero-DB-mutation HTML rewrite**: Uses Jsoup on regular view-page responses (`GET text/html`) to add `loading="lazy" decoding="async"` and swap `src` to quantized 2× Retina width buckets (`320 / 640 / 960 / 1280 / 1920`). Automatically skips the editor, REST APIs, print views, and Scroll PDF/Word exports.
- **On-demand WebP preview & disk LRU cache**: `/plugins/servlet/img-opt/preview` serves WebP to modern browsers (with automatic JPEG fallback), backed by a SHA-256 sharded disk cache with atomic writes and bounded LRU eviction.
- **Custom 1080p Lightbox with explicit "Load Original"**:
  - Intercepts image clicks in the capture phase to prevent Confluence's default viewer from pre-fetching originals.
  - Opens a crisp **1080p WebP preview** immediately, with toolbar buttons for **Load Original (showing exact file size)**, **1:1 Zoom**, **Download Original**, and keyboard navigation (`←` / `→` / `ESC`).
  - Inline hover badge on each image + subtle top banner to **Load All Originals** on demand.
- **Auto-localized UI**: Automatically adapts to English or Simplified Chinese based on user/browser locale, with full Confluence 9.x Light & Dark theme compatibility.

### 3. Bulk Optimization for Existing Attachments (New in `v1.1.0`)
- **Dry-Run preview first**: Scan the entire instance or a single space read-only to report exact eligible images, protected diagrams, and byte savings before touching storage.
- **Zero broken links**: Preserves original attachment filenames and only updates the compressed payload and `MEDIA_TYPE` silently (`DefaultSaveContext.SUPPRESS_NOTIFICATIONS`).
- **Automatic Draw.io / Excalidraw / Gliffy protection**: Skips companion preview PNGs (sibling `.drawio`, `.excalidraw`, `.gliffy`, extensionless diagram source) and scans PNG `tEXt`/`zTXt`/`iTXt` chunks for embedded diagram XML/JSON (`mxfile`, `mxGraphModel`, `excalidraw`, `plantuml`).
- **Backup, read-back verification & old-version pruning**: Optionally writes originals + SHA-256 `manifest.jsonl` to `<localHome>/image-optimizer/backups/<runId>/`, verifies dimensions/size after saving, and only then prunes replaced previous versions to reclaim real disk space.
- **Admin UI + REST v2**: Monitor live progress or cancel safely at `/plugins/servlet/img-opt/admin` or `/rest/img-opt/1.0/bulk/*` (`@SystemAdminOnly`).

---

## Architecture & Security

<p align="center">
  <img src="docs/images/architecture.svg" alt="Dual-Pipeline Architecture" width="100%">
</p>

Built specifically for **Confluence Data Center 9.x (Platform 7)** using modern Spring Java Config, REST v2 (`@SystemAdminOnly` / `@LicensedOnly`), and multi-node SAL `PluginSettingsFactory`.

Why **sandboxed `libvips` subprocess** instead of in-JVM `ImageIO` / WebP JNI?
- Decoding a single 24.5 MP image inside the Confluence JVM heap allocates ~98–400 MB and triggers Full GC / OOM storms; JNI-based `libwebp` wrappers can segfault and crash the entire Confluence JVM.
- `libvips` streams pixels out-of-process with ~30–150 MB RSS, releases memory immediately on exit, and receives OS security patches via `apt`/`dnf`.

Security highlights (see [SECURITY.md](SECURITY.md) for the full threat model):
- **Pure-Java Zero-Decode Gate**: Strict magic-byte whitelist (`JPEG`, `PNG`, static `WebP`), header-only dimension & pixel-bomb cap (`≤ 12000 px`, `≤ 40 MP`, `≤ 50 MB`), automatic skip of `SVG`, `PDF`, `GIF`, `APNG`, and animated WebP.
- **Subprocess Hardening**: No shell, whitelisted binary path, UUID-only `0700` temp directories (blocks `libvips` `[option]` filename injection), `VIPS_BLOCK_UNTRUSTED=1`, `VIPS_CONCURRENCY=1`, `VIPS_DISC_THRESHOLD=10m`, global `Semaphore`, timeout process-tree kill, `nice -n 15`, `choom -n +500` (protects Confluence JVM from Linux OOM Killer), and `prlimit`.
- **Per-Request Authorization**: Every preview request validates `PermissionManager.hasPermission(user, VIEW, attachment & container)` even on cache hits; responses enforce `Cache-Control: private, max-age=86400, immutable`, `Vary: Accept`, `X-Content-Type-Options: nosniff`, and `Content-Security-Policy: default-src 'none'; sandbox`.
- **Privacy**: Strips EXIF / GPS / XMP / IPTC metadata while preserving safe ICC color profiles.

---

## Installation

### Step 1: Install `libvips` on your Confluence Data Center node(s)

**Ubuntu / Debian:**
```bash
sudo apt-get update && sudo apt-get install -y libvips-tools
vips --version
```

**RHEL / Rocky / AlmaLinux (with EPEL):**
```bash
sudo dnf install -y epel-release
sudo dnf install -y vips-tools
vips --version
```

*(Recommended: verify `choom`, `prlimit`, and `nice` are present in `/usr/bin` — they ship by default in `util-linux` / `coreutils` on modern Linux.)*

### Step 2: Install the Plugin JAR

1. Download `confluence-image-optimizer-*.jar` from [GitHub Releases](https://github.com/helixzz/confluence-image-optimizer/releases) (or build from source below).
2. **Confluence 9.x note**: Confluence 9 disables UPM file uploads by default. Temporarily add the following to `<confluence-install>/bin/setenv.sh` and restart Confluence:
   ```bash
   CATALINA_OPTS="-Dupm.plugin.upload.enabled=true ${CATALINA_OPTS}"
   ```
   *(You can remove this flag after installation to restore the default security baseline.)*
3. Go to **Administration → Manage apps → Upload app** and upload the `.jar`.
4. Open **Administration → General Configuration → Image Optimizer** (`/plugins/servlet/img-opt/admin`) and confirm `libvips`, `choom`, `prlimit`, and `nice` show green status badges.

---

## Configuration Reference

All settings are persisted via SAL `PluginSettingsFactory` (shared across Data Center cluster nodes) and editable in `/plugins/servlet/img-opt/admin` or via REST v2 (`/rest/img-opt/1.0/config`, `@SystemAdminOnly`):

| Setting | Default | Description |
| :--- | :---: | :--- |
| `uploadCompressionEnabled` | `true` | Enable server-side upload compression |
| `allowUserBypassUpload` | `true` | Show default-ON toggle so users may uncheck to keep originals |
| `uploadFormatMode` | `COMPATIBLE` | `COMPATIBLE` (JPEG/PNG for PDF/Word safety) or `WEBP` (max compression) |
| `uploadJpegQuality` | `82` | JPEG quality (`50–95`) |
| `uploadWebpQuality` | `80` | WebP quality (`50–95`) |
| `uploadMinSavingsPercent` | `5` | Minimum savings required to replace the uploaded file |
| `previewEnabled` | `true` | Enable view-page lazy loading and adaptive previews |
| `previewQuality` | `80` | Preview WebP/JPEG quality (`50–95`) |
| `previewMaxInlineWidth` | `1280` | Max inline preview width bucket (`320 / 640 / 960 / 1280 / 1920`) |
| `previewLightboxWidth` | `1920` | Default lightbox preview width bucket (`1920` = 1080p) |
| `maxConcurrency` | `2` | Max concurrent `libvips` subprocesses (`1–4`) |
| `processTimeoutSeconds` | `15` | Per-image hard timeout before force-killing process tree |
| `cacheMaxBytes` | `1024 MB` | Disk LRU cache quota under `<localHome>/image-optimizer/preview-cache` |

> **Tip**: Append `?imgopt=original` to any canonical page URL to temporarily view the page without HTML rewriting.

---

## Building from Source

Requires **JDK 17 or 21** and **Apache Maven 3.9+**:

```bash
git clone https://github.com/helixzz/confluence-image-optimizer.git
cd confluence-image-optimizer
mvn clean test package
```

The P2 plugin artifact will be generated at:
```text
target/confluence-image-optimizer-1.1.0.jar
```

---

## Compatibility

- **Confluence Data Center**: `9.5.x` (built against Confluence `9.5.2` / Platform `7.3.16`; compatible with Confluence 9.x running on Java 17 or 21).
- **Confluence 10.x (Platform 8 / Jakarta)**: Not yet targeted (Confluence 9.x still uses `javax.servlet.*` / `javax.ws.rs.*` packages).
- **Exporters**: Verified non-intrusive for editors and compatible with Scroll PDF Exporter & Scroll Word Exporter.

---

## License

Licensed under the [Apache License 2.0](LICENSE).
