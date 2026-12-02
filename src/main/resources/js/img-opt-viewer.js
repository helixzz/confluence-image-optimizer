(function () {
    'use strict';

    if (window.__imgOptViewerInit) return;
    window.__imgOptViewerInit = true;

    function isZhLocale() {
        var meta = document.querySelector('meta[name="ajs-user-locale"]');
        var loc = (meta && meta.getAttribute('content'))
            || document.documentElement.lang
            || navigator.language
            || 'en';
        return /^zh/i.test(loc);
    }

    var I18N = isZhLocale() ? {
        bannerText: function (n) { return '已开启图片懒加载与低流量预览（' + n + ' 张图），点击图片默认查看 1080p 预览'; },
        loadAllBtn: '本页全部加载原图',
        loadingAll: '正在加载全部原图...',
        loadedAll: '已切换全部原图',
        loadOriginal: '加载原图',
        loadOriginalSize: function (s) { return '加载原图 (' + s + ')'; },
        loadingOriginal: '加载原图中...',
        loadedOriginal: '已加载原图',
        loadedOriginalDim: function (w, h) { return '已加载原图 (' + w + '×' + h + ')'; },
        retryOriginal: '重试加载原图',
        inlineBadgeTitle: '在页面内直接切换为原始高分辨率图片',
        previewPill: '1080p 预览',
        originalPill: '原图',
        loading: '加载中...',
        loadFailed: '图片加载失败',
        zoom1to1: '1:1 缩放',
        fitScreen: '适应屏幕',
        downloadOriginal: '下载原图',
        closeEsc: '关闭 (ESC)',
        prevTitle: '上一张 (←)',
        nextTitle: '下一张 (→)',
        imageFallback: '图片'
    } : {
        bannerText: function (n) { return 'Lazy loading & low-bandwidth previews active (' + n + ' images) · Click any image for 1080p preview'; },
        loadAllBtn: 'Load All Originals',
        loadingAll: 'Loading all originals...',
        loadedAll: 'All Originals Loaded',
        loadOriginal: 'Load Original',
        loadOriginalSize: function (s) { return 'Load Original (' + s + ')'; },
        loadingOriginal: 'Loading original...',
        loadedOriginal: 'Original Loaded',
        loadedOriginalDim: function (w, h) { return 'Original (' + w + '×' + h + ')'; },
        retryOriginal: 'Retry Original',
        inlineBadgeTitle: 'Switch this inline image to its full-resolution original',
        previewPill: '1080p Preview',
        originalPill: 'Original',
        loading: 'Loading...',
        loadFailed: 'Failed to load image',
        zoom1to1: '1:1 Zoom',
        fitScreen: 'Fit Screen',
        downloadOriginal: 'Download Original',
        closeEsc: 'Close (ESC)',
        prevTitle: 'Previous (←)',
        nextTitle: 'Next (→)',
        imageFallback: 'Image'
    };

    function getContextPath() {
        if (window.AJS && typeof AJS.contextPath === 'function') {
            return AJS.contextPath() || '';
        }
        var meta = document.querySelector('meta[name="ajs-context-path"]');
        return meta ? (meta.getAttribute('content') || '') : '';
    }

    /**
     * Strict same-origin attachment path whitelist (prevents XSS / open redirect from DOM attributes).
     */
    function sanitizeOriginalUrl(rawUrl) {
        if (!rawUrl || typeof rawUrl !== 'string') return null;
        var ctx = getContextPath();
        var trimmed = rawUrl.trim();
        var pathPart = trimmed;

        if (trimmed.indexOf('http://') === 0 || trimmed.indexOf('https://') === 0) {
            try {
                var parsed = new URL(trimmed);
                if (parsed.origin !== window.location.origin) {
                    return null;
                }
                pathPart = parsed.pathname + parsed.search;
            } catch (e) {
                return null;
            }
        }

        var prefix = ctx ? ctx : '';
        if (prefix && pathPart.indexOf(prefix) === 0) {
            pathPart = pathPart.slice(prefix.length);
        }
        if (!/^\/download\/(?:attachments|thumbnails)\/\d+\/[^<>"']+$/i.test(pathPart)) {
            return null;
        }
        return prefix + pathPart;
    }

    function buildLightboxPreviewUrl(img) {
        var attId = img.getAttribute('data-linked-resource-id');
        if (!attId || !/^\d{1,18}$/.test(attId)) return null;
        var ver = img.getAttribute('data-linked-resource-version') || '1';
        if (!/^\d{1,18}$/.test(ver)) ver = '1';
        return getContextPath()
            + '/plugins/servlet/img-opt/preview?attachmentId=' + encodeURIComponent(attId)
            + '&v=' + encodeURIComponent(ver)
            + '&mode=1080p';
    }

    function getOriginalUrl(img) {
        var candidate = img.getAttribute('data-imgopt-orig-src')
            || img.getAttribute('data-image-src')
            || img.getAttribute('src');
        return sanitizeOriginalUrl(candidate);
    }

    function formatBytes(bytes) {
        var n = Number(bytes);
        if (!isFinite(n) || n <= 0) return '';
        if (n < 1024) return n + ' B';
        if (n < 1024 * 1024) return (n / 1024).toFixed(1) + ' KB';
        return (n / (1024 * 1024)).toFixed(2) + ' MB';
    }

    function getGalleryImages() {
        var list = document.querySelectorAll(
            '#main-content img.confluence-embedded-image[data-linked-resource-type="attachment"], ' +
            '.wiki-content img.confluence-embedded-image[data-linked-resource-type="attachment"]'
        );
        return Array.prototype.filter.call(list, function (img) {
            return !!img.getAttribute('data-linked-resource-id') && !!getOriginalUrl(img);
        });
    }

    function loadInlineOriginal(img, badgeBtn) {
        var origUrl = getOriginalUrl(img);
        if (!origUrl || img.getAttribute('data-imgopt-original-loaded') === '1') return;

        if (badgeBtn) {
            badgeBtn.disabled = true;
            badgeBtn.textContent = I18N.loadingOriginal;
        }
        var loader = new Image();
        loader.onload = function () {
            img.src = origUrl;
            img.setAttribute('data-imgopt-original-loaded', '1');
            if (badgeBtn) {
                badgeBtn.textContent = I18N.loadedOriginalDim(loader.naturalWidth, loader.naturalHeight);
                badgeBtn.classList.add('imgopt-loaded');
                badgeBtn.disabled = true;
            }
        };
        loader.onerror = function () {
            if (badgeBtn) {
                badgeBtn.disabled = false;
                badgeBtn.textContent = I18N.retryOriginal;
            }
        };
        loader.src = origUrl;
    }

    function enhanceInlineImages() {
        var rewrittenImgs = document.querySelectorAll(
            '#main-content img[data-imgopt-rewritten="1"], .wiki-content img[data-imgopt-rewritten="1"]'
        );
        if (!rewrittenImgs.length) return;

        var contentRoot = document.querySelector('#main-content') || document.querySelector('.wiki-content');
        if (contentRoot && !document.getElementById('imgopt-page-banner')) {
            var banner = document.createElement('div');
            banner.id = 'imgopt-page-banner';
            banner.className = 'imgopt-page-banner';

            var infoSpan = document.createElement('span');
            infoSpan.textContent = I18N.bannerText(rewrittenImgs.length);

            var loadAllBtn = document.createElement('button');
            loadAllBtn.type = 'button';
            loadAllBtn.textContent = I18N.loadAllBtn;
            loadAllBtn.addEventListener('click', function () {
                loadAllBtn.disabled = true;
                loadAllBtn.textContent = I18N.loadingAll;
                var idx = 0;
                function step() {
                    if (idx >= rewrittenImgs.length) {
                        loadAllBtn.textContent = I18N.loadedAll;
                        return;
                    }
                    var im = rewrittenImgs[idx++];
                    var badge = im.parentElement ? im.parentElement.querySelector('.imgopt-inline-badge') : null;
                    loadInlineOriginal(im, badge);
                    setTimeout(step, 40);
                }
                step();
            });

            banner.appendChild(infoSpan);
            banner.appendChild(loadAllBtn);
            contentRoot.insertBefore(banner, contentRoot.firstChild);
        }

        Array.prototype.forEach.call(rewrittenImgs, function (img) {
            if (img.getAttribute('data-imgopt-badge-bound') === '1') return;
            img.setAttribute('data-imgopt-badge-bound', '1');

            var wrapper = img.closest('.confluence-embedded-file-wrapper') || img.parentElement;
            if (!wrapper) return;
            wrapper.classList.add('imgopt-inline-host');

            var badge = document.createElement('button');
            badge.type = 'button';
            badge.className = 'imgopt-inline-badge';
            badge.textContent = I18N.loadOriginal;
            badge.title = I18N.inlineBadgeTitle;
            badge.addEventListener('click', function (e) {
                e.preventDefault();
                e.stopPropagation();
                loadInlineOriginal(img, badge);
            });
            wrapper.appendChild(badge);
        });
    }

    var lightboxState = null;

    function closeLightbox() {
        if (!lightboxState) return;
        document.removeEventListener('keydown', lightboxState.onKeyDown, true);
        if (lightboxState.overlay && lightboxState.overlay.parentNode) {
            lightboxState.overlay.parentNode.removeChild(lightboxState.overlay);
        }
        document.body.style.overflow = lightboxState.prevOverflow || '';
        lightboxState = null;
    }

    function openLightbox(images, startIndex) {
        closeLightbox();

        var overlay = document.createElement('div');
        overlay.className = 'imgopt-lightbox';
        overlay.setAttribute('role', 'dialog');
        overlay.setAttribute('aria-modal', 'true');

        var bar = document.createElement('div');
        bar.className = 'imgopt-lb-bar';

        var titleWrap = document.createElement('div');
        titleWrap.className = 'imgopt-lb-title';
        var nameEl = document.createElement('span');
        nameEl.className = 'imgopt-lb-name';
        var pillEl = document.createElement('span');
        pillEl.className = 'imgopt-lb-pill';
        var metaEl = document.createElement('span');
        metaEl.className = 'imgopt-lb-meta';
        titleWrap.appendChild(nameEl);
        titleWrap.appendChild(pillEl);
        titleWrap.appendChild(metaEl);

        var actions = document.createElement('div');
        actions.className = 'imgopt-lb-actions';

        var loadOrigBtn = document.createElement('button');
        loadOrigBtn.type = 'button';
        loadOrigBtn.className = 'imgopt-lb-btn primary';
        loadOrigBtn.textContent = I18N.loadOriginal;

        var zoomBtn = document.createElement('button');
        zoomBtn.type = 'button';
        zoomBtn.className = 'imgopt-lb-btn';
        zoomBtn.textContent = I18N.zoom1to1;

        var dlLink = document.createElement('a');
        dlLink.className = 'imgopt-lb-btn';
        dlLink.textContent = I18N.downloadOriginal;
        dlLink.setAttribute('download', '');
        dlLink.setAttribute('rel', 'noopener noreferrer');

        var closeBtn = document.createElement('button');
        closeBtn.type = 'button';
        closeBtn.className = 'imgopt-lb-btn';
        closeBtn.textContent = I18N.closeEsc;

        actions.appendChild(loadOrigBtn);
        actions.appendChild(zoomBtn);
        actions.appendChild(dlLink);
        actions.appendChild(closeBtn);
        bar.appendChild(titleWrap);
        bar.appendChild(actions);

        var stage = document.createElement('div');
        stage.className = 'imgopt-lb-stage';
        var imgEl = document.createElement('img');
        imgEl.className = 'imgopt-lb-img';
        stage.appendChild(imgEl);

        var prevBtn = document.createElement('button');
        prevBtn.type = 'button';
        prevBtn.className = 'imgopt-lb-nav imgopt-lb-prev';
        prevBtn.textContent = '‹';
        prevBtn.title = I18N.prevTitle;

        var nextBtn = document.createElement('button');
        nextBtn.type = 'button';
        nextBtn.className = 'imgopt-lb-nav imgopt-lb-next';
        nextBtn.textContent = '›';
        nextBtn.title = I18N.nextTitle;

        overlay.appendChild(bar);
        overlay.appendChild(stage);
        if (images.length > 1) {
            overlay.appendChild(prevBtn);
            overlay.appendChild(nextBtn);
        }

        var currentIndex = startIndex;
        var showingOriginal = false;
        var renderToken = 0;

        function toggleZoom() {
            var zoomed = imgEl.classList.toggle('zoomed');
            zoomBtn.textContent = zoomed ? I18N.fitScreen : I18N.zoom1to1;
        }

        function showIndex(idx) {
            currentIndex = (idx + images.length) % images.length;
            showingOriginal = false;
            renderToken++;
            var myToken = renderToken;

            var targetImg = images[currentIndex];
            var origUrl = getOriginalUrl(targetImg);
            var previewUrl = buildLightboxPreviewUrl(targetImg) || origUrl;
            var fileName = targetImg.getAttribute('data-linked-resource-default-alias')
                || targetImg.getAttribute('aria-label')
                || targetImg.getAttribute('alt')
                || I18N.imageFallback;

            nameEl.textContent = fileName + (images.length > 1 ? ' (' + (currentIndex + 1) + '/' + images.length + ')' : '');
            pillEl.textContent = I18N.previewPill;
            pillEl.classList.remove('is-original');
            metaEl.textContent = I18N.loading;

            imgEl.classList.remove('zoomed');
            imgEl.classList.add('loading');
            zoomBtn.textContent = I18N.zoom1to1;

            loadOrigBtn.disabled = false;
            loadOrigBtn.textContent = I18N.loadOriginal;
            dlLink.href = origUrl || '#';
            dlLink.setAttribute('download', fileName);

            imgEl.onload = function () {
                if (myToken !== renderToken) return;
                imgEl.classList.remove('loading');
                metaEl.textContent = imgEl.naturalWidth + ' × ' + imgEl.naturalHeight;
            };
            imgEl.onerror = function () {
                if (myToken !== renderToken) return;
                imgEl.classList.remove('loading');
                if (!showingOriginal && origUrl && imgEl.src !== origUrl) {
                    showingOriginal = true;
                    imgEl.src = origUrl;
                } else {
                    metaEl.textContent = I18N.loadFailed;
                }
            };

            if (targetImg.getAttribute('data-imgopt-original-loaded') === '1' && origUrl) {
                showingOriginal = true;
                pillEl.textContent = I18N.originalPill;
                pillEl.classList.add('is-original');
                loadOrigBtn.disabled = true;
                loadOrigBtn.textContent = I18N.loadedOriginal;
                imgEl.src = origUrl;
            } else {
                imgEl.src = previewUrl;
                if (previewUrl && previewUrl.indexOf('/plugins/servlet/img-opt/preview') !== -1) {
                    fetch(previewUrl, { method: 'HEAD', credentials: 'same-origin' })
                        .then(function (r) {
                            if (myToken !== renderToken || showingOriginal) return;
                            var origSz = r.headers.get('X-ImgOpt-Original-Size');
                            var human = formatBytes(origSz);
                            if (human) {
                                loadOrigBtn.textContent = I18N.loadOriginalSize(human);
                            }
                        })
                        .catch(function () {});
                }
            }
        }

        loadOrigBtn.addEventListener('click', function () {
            if (showingOriginal) return;
            var targetImg = images[currentIndex];
            var origUrl = getOriginalUrl(targetImg);
            if (!origUrl) return;
            showingOriginal = true;
            var myToken = ++renderToken;
            loadOrigBtn.disabled = true;
            loadOrigBtn.textContent = I18N.loadingOriginal;
            imgEl.classList.add('loading');

            var loader = new Image();
            loader.onload = function () {
                if (myToken !== renderToken) return;
                imgEl.src = origUrl;
                imgEl.classList.remove('loading');
                pillEl.textContent = I18N.originalPill;
                pillEl.classList.add('is-original');
                metaEl.textContent = loader.naturalWidth + ' × ' + loader.naturalHeight;
                loadOrigBtn.textContent = I18N.loadedOriginal;
            };
            loader.onerror = function () {
                if (myToken !== renderToken) return;
                showingOriginal = false;
                imgEl.classList.remove('loading');
                loadOrigBtn.disabled = false;
                loadOrigBtn.textContent = I18N.retryOriginal;
            };
            loader.src = origUrl;
        });

        zoomBtn.addEventListener('click', toggleZoom);
        imgEl.addEventListener('click', toggleZoom);
        closeBtn.addEventListener('click', closeLightbox);
        prevBtn.addEventListener('click', function () { showIndex(currentIndex - 1); });
        nextBtn.addEventListener('click', function () { showIndex(currentIndex + 1); });
        stage.addEventListener('click', function (e) {
            if (e.target === stage) closeLightbox();
        });

        function onKeyDown(e) {
            if (e.key === 'Escape') {
                e.preventDefault();
                closeLightbox();
            } else if (e.key === 'ArrowLeft' && images.length > 1) {
                e.preventDefault();
                showIndex(currentIndex - 1);
            } else if (e.key === 'ArrowRight' && images.length > 1) {
                e.preventDefault();
                showIndex(currentIndex + 1);
            }
        }

        var prevOverflow = document.body.style.overflow;
        document.body.style.overflow = 'hidden';
        document.body.appendChild(overlay);
        document.addEventListener('keydown', onKeyDown, true);

        lightboxState = { overlay: overlay, onKeyDown: onKeyDown, prevOverflow: prevOverflow };
        showIndex(startIndex);
    }

    document.addEventListener('click', function (event) {
        if (event.defaultPrevented || event.button !== 0 || event.metaKey || event.ctrlKey || event.shiftKey) {
            return;
        }
        var target = event.target;
        if (!target || typeof target.closest !== 'function') return;
        if (target.closest('.imgopt-inline-badge, .imgopt-lightbox')) return;

        var img = target.closest('img.confluence-embedded-image[data-linked-resource-type="attachment"]');
        if (!img) return;
        if (!img.closest('#main-content, .wiki-content')) return;
        if (img.closest('#wysiwyg, .mce-content-body, .editor-container')) return;

        var ct = (img.getAttribute('data-linked-resource-content-type') || '').toLowerCase();
        if (ct && ct !== 'image/jpeg' && ct !== 'image/jpg' && ct !== 'image/png' && ct !== 'image/webp') {
            return;
        }

        var link = img.closest('a[href]');
        if (link && !link.classList.contains('confluence-embedded-file')) {
            return;
        }

        var origUrl = getOriginalUrl(img);
        if (!origUrl) return;

        event.preventDefault();
        event.stopPropagation();
        event.stopImmediatePropagation();

        var gallery = getGalleryImages();
        var startIdx = gallery.indexOf(img);
        if (startIdx < 0) {
            gallery = [img];
            startIdx = 0;
        }
        openLightbox(gallery, startIdx);
    }, true);

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', enhanceInlineImages);
    } else {
        enhanceInlineImages();
    }
})();
