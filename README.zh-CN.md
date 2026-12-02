<div align="center">

# Confluence Image Optimizer

**面向 Confluence Data Center 9.x 的高性能、安全沙箱化图片压缩与懒加载自适应预览插件**

[![License](https://img.shields.io/badge/License-Apache_2.0-blue.svg)](LICENSE)
[![Confluence DC](https://img.shields.io/badge/Confluence_DC-9.5.x_(Platform_7)-0052CC.svg)](https://www.atlassian.com/software/confluence)
[![Java](https://img.shields.io/badge/Java-17%20%7C%2021-orange.svg)](https://adoptium.net/)
[![Engine](https://img.shields.io/badge/Engine-libvips_8.x-00875A.svg)](https://www.libvips.org/)

[English](README.md) | 简体中文

</div>

---

## 解决什么痛点？

在 Confluence Data Center 中，图片较多的页面（例如包含数十上百张高像素照片或剪贴板粘贴 PNG）常常加载极慢、浏览器卡顿：
- Confluence 默认渲染 `<ac:image>` 时**不带 `loading="lazy"`**，且直接把 `src` 指向 `/download/attachments/...` 原始大图；
- 一张 `5712 × 4284`（2450 万像素）的照片，哪怕页面里只按 `width="333"` 显示，浏览器解码成 RGBA 位图也会占用 **~98 MB 内存**；打开百图页面会瞬间消耗 **90+ MB 带宽**与数 GB 内存；
- Confluence 自带缩略图不仅分辨率偏低、画质糊，对超高像素图片还经常直接生成失败。

**Confluence Image Optimizer** 从「**上传压缩**」与「**查看懒加载 + 低分辨率预览**」双管齐下，**零数据库修改、卸载即无损还原**。

---

## 真实环境压测数据

<p align="center">
  <img src="docs/images/benchmark.svg" alt="真实环境压测数据" width="100%">
</p>

| 测试场景 | 优化前 | 优化后 | 体积节省 |
| :--- | ---: | ---: | ---: |
| 多图页面 10 张 24.5MP 原图抽样总流量 | `13.29 MB` | `1.00 MB`（WebP） | **-92.5%** |
| 单张 24.5MP 大图正文内嵌预览（`640w` WebP） | `2.20 MB` | `75.7 KB` | **-96.6%** |
| 单张 24.5MP 大图灯箱预览（`1080p` WebP） | `2.20 MB` | `631 KB` | **-72.0%** |
| 编辑器粘贴 RGB PNG 上传（保持原尺寸） | `3,056 KB` | `120.6 KB`（JPEG） | **-96.1%** |
| 含真实透明通道 RGBA PNG 上传（保留透明） | `213.0 KB` | `2.7 KB`（PNG） | **-98.7%** |

---

## 功能与界面展示

<p align="center">
  <img src="docs/images/ui-showcase.svg" alt="交互与管理后台展示" width="100%">
</p>

### 1. 上传时服务器端自动压缩（保持原尺寸）
- **覆盖全部上传入口**：编辑器剪贴板粘贴 / 拖拽上传（`/plugins/drag-and-drop/upload.action`）、附件管理页表单（`/pages/doattachfile.action`）及 REST API（`/rest/api/content/{id}/child/attachment`）。
- **默认开启的可选开关**：在编辑器工具栏与附件上传页注入「自动压缩图片：开 / 关」开关（默认开启，用户可随时取消勾选以保留原图）；管理员也可在后台强制全局开启。
- **不缩分辨率的智能重编码**：
  - **`COMPATIBLE` 模式（默认推荐）**：无真实透明像素的 PNG 自动转为高质量渐进式 JPEG（`optimize_coding + interlace + keep=icc`）；含透明像素的 PNG 保留格式并无损优化；JPEG 自动矫正 EXIF 方向并重编码。**100% 兼容 Scroll PDF Exporter / Scroll Word Exporter。**
  - **`WEBP` 模式（可选极限瘦身）**：将静态 PNG/JPEG/WebP 统一重编码为 WebP。
- **体积保护与 Fail-Open**：仅当压缩后节省体积达到阈值（默认 `≥ 5%`）才替换原图；GIF、APNG、动态 WebP、SVG、超大文件或任何异常均透明透传原图，绝不导致上传失败。

### 2. 查看页懒加载 + 自适应预览 + 1080p 灯箱
- **服务端 Jsoup 安全改写（零数据库侵入）**：仅针对普通页面浏览的 `GET text/html` 响应，给正文内嵌图片加上 `loading="lazy" decoding="async"`，并按展示尺寸 2× Retina 量化到白名单档位（`320 / 640 / 960 / 1280 / 1920`）。自动跳过编辑器、REST API、打印与 Scroll PDF/Word 导出。
- **按需 WebP 预览与磁盘 LRU 缓存**：`/plugins/servlet/img-opt/preview` 按浏览器 `Accept` 优先输出 WebP（自动回退 JPEG），使用 SHA-256 两级分片缓存、原子写入与有界 LRU 清理。
- **自定义 1080p 灯箱与显式「加载原图」**：
  - 在事件捕获阶段拦截点击，防止 Confluence 默认预览器偷偷拉取原图；
  - 点击即秒开 **1080p WebP 预览**，顶栏提供 **「加载原图（含原图大小）」**、**「1:1 缩放」**、**「下载原图」** 与键盘翻页（`←` / `→` / `ESC`）；
  - 页面内每张图悬浮右上角提供单图「加载原图」角标，页面顶部提供一键「本页全部加载原图」。
- **中英双语 & 暗色主题自适应**：根据用户/浏览器语言自动切换简体中文与英文界面，适配 Confluence 9.x 浅色与暗色主题。

### 3. 存量历史大图批量优化（`v1.1.0` 新增）
- **先 Dry-Run 模拟扫描**：支持全站或指定单个空间 100% 只读预估，先看精确可优化张数、保护图表数与预计节省空间再决定写入。
- **保持原文件名，零页面断链**：仅静默更新压缩后的二进制内容与 `MEDIA_TYPE`（`DefaultSaveContext.SUPPRESS_NOTIFICATIONS`），不改动页面正文与历史版本。
- **Draw.io / Excalidraw / Gliffy 双重自动保护**：同时检测同页伴生文件与 PNG `tEXt`/`zTXt`/`iTXt` 数据块中的内嵌源码关键字（`mxfile`、`mxGraphModel`、`excalidraw`、`plantuml`），绝不误伤可编辑图表。
- **离线备份 + 写后校验 + 旧版本清理**：修改前自动把原图与 SHA-256 `manifest.jsonl` 备份至 `<localHome>/image-optimizer/backups/<runId>/`，保存后读回校验字节与像素尺寸一致，再静默清理被替换的旧版本以释放真实磁盘空间。
- **实时进度条与随时取消**：可在管理页面 `/plugins/servlet/img-opt/admin` 或 REST v2 接口 `/rest/img-opt/1.0/bulk/*` 一键启停与追踪进度。

---

## 架构与安全设计

<p align="center">
  <img src="docs/images/architecture.svg" alt="双管线架构与安全边界" width="100%">
</p>

基于 **Confluence Data Center 9.x（Platform 7）** 现代规范构建（Spring Java Config + REST v2 `@SystemAdminOnly` + Data Center 多节点共享 SAL `PluginSettingsFactory`）。

安全加固要点（详见 [SECURITY.md](SECURITY.md)）：
- **纯 Java 零解码前置门禁**：起子进程前严格校验魔数白名单（仅 JPEG / PNG / 静态 WebP）并仅解析文件头校验尺寸（单边 `≤ 12000 px`、总像素 `≤ 40 MP`、文件 `≤ 50 MB`），自动跳过 SVG / PDF / GIF / APNG / 动图 WebP，绝不把 24.5MP 整图解码进 JVM 堆；
- **进程隔离的 `libvips` 子进程**：避免 WebP JNI 崩溃波及 Confluence JVM；无 shell 绝对路径调用、纯 UUID `0700` 临时目录（彻底封堵 `libvips` `[option]` 文件名注入）、`VIPS_BLOCK_UNTRUSTED=1`、`VIPS_CONCURRENCY=1`、`VIPS_DISC_THRESHOLD=10m`、全局并发 `Semaphore`、超时强杀进程树、`nice -n 15`、`choom -n +500`（防止 OOM Killer 误杀 Confluence JVM）与 `prlimit`；
- **每次必鉴权与防缓存投毒**：预览接口每次请求均校验附件与宿主页面的 `PermissionManager.VIEW` 权限（缓存命中也不跳过）；响应头强制 `Cache-Control: private, max-age=86400, immutable`、`Vary: Accept`、`X-Content-Type-Options: nosniff`、`Content-Security-Policy: default-src 'none'; sandbox`；
- **隐私脱敏**：输出图片自动剥离 EXIF / GPS / XMP / IPTC 元数据，仅保留安全 ICC 色彩配置。

---

## 安装指南

### 第一步：在 Confluence 服务器节点安装 `libvips`

**Ubuntu / Debian：**
```bash
sudo apt-get update && sudo apt-get install -y libvips-tools
vips --version
```

**RHEL / Rocky / AlmaLinux（需 EPEL）：**
```bash
sudo dnf install -y epel-release
sudo dnf install -y vips-tools
vips --version
```

### 第二步：安装插件 `.jar`

1. 前往 [GitHub Releases](https://github.com/helixzz/confluence-image-optimizer/releases) 下载 `confluence-image-optimizer-*.jar`（或按下方说明从源码构建）。
2. **Confluence 9.x 注意事项**：Confluence 9 默认关闭 UPM 文件上传。请先在 `<confluence-install>/bin/setenv.sh` 中临时加入以下参数并重启一次 Confluence：
   ```bash
   CATALINA_OPTS="-Dupm.plugin.upload.enabled=true ${CATALINA_OPTS}"
   ```
   *（安装完毕后可移除该参数恢复默认安全基线。）*
3. 进入 **管理 → 管理应用 → 上传应用**，上传 `.jar` 文件。
4. 进入 **一般配置 → Image Optimizer**（`/plugins/servlet/img-opt/admin`），确认 `libvips`、`choom`、`prlimit`、`nice` 状态均为绿色。

> **小技巧**：在任意规范页面 URL 后追加 `?imgopt=original` 可临时按未改写原图模式查看当前页面。

---

## 从源码构建

需要 **JDK 17 或 21** 与 **Apache Maven 3.9+**：

```bash
git clone https://github.com/helixzz/confluence-image-optimizer.git
cd confluence-image-optimizer
mvn clean test package
```

编译产物位于 `target/confluence-image-optimizer-1.1.0.jar`。

---

## 开源协议

基于 [Apache License 2.0](LICENSE) 开源。
