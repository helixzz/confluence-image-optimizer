(function () {
    'use strict';

    if (window.__imgOptUploadInit) return;
    window.__imgOptUploadInit = true;

    var STORAGE_KEY = 'imgopt_upload_compress';
    var COOKIE_NAME = 'imgopt_upload_compress';

    function isZhLocale() {
        var meta = document.querySelector('meta[name="ajs-user-locale"]');
        var loc = (meta && meta.getAttribute('content'))
            || document.documentElement.lang
            || navigator.language
            || 'en';
        return /^zh/i.test(loc);
    }

    var I18N = isZhLocale() ? {
        toggleOn: '自动压缩图片：开',
        toggleOff: '自动压缩图片：关（保留原图）',
        toggleTitle: '控制上传/粘贴图片时是否在服务器端自动压缩（保持原尺寸）',
        attachLabel: '上传时服务器端自动压缩图片（保持原尺寸、默认开启；取消勾选以保留原图）'
    } : {
        toggleOn: 'Auto-Compress Images: ON',
        toggleOff: 'Auto-Compress Images: OFF (Original)',
        toggleTitle: 'Toggle server-side dimension-preserving image compression for uploads & pastes',
        attachLabel: 'Auto-compress uploaded images on the server (preserves dimensions; uncheck to keep original)'
    };

    function getContextPath() {
        if (window.AJS && typeof AJS.contextPath === 'function') {
            return AJS.contextPath() || '';
        }
        var meta = document.querySelector('meta[name="ajs-context-path"]');
        return meta ? (meta.getAttribute('content') || '') : '';
    }

    function isCompressionEnabled() {
        try {
            var stored = window.sessionStorage.getItem(STORAGE_KEY);
            if (stored === '0' || stored === 'false') return false;
        } catch (e) {}
        return true;
    }

    function setCompressionEnabled(enabled) {
        var val = enabled ? '1' : '0';
        try {
            window.sessionStorage.setItem(STORAGE_KEY, val);
        } catch (e) {}
        var path = getContextPath() || '/';
        document.cookie = COOKIE_NAME + '=' + val + '; path=' + path + '; SameSite=Lax';
        syncAllToggles(enabled);
    }

    function syncAllToggles(enabled) {
        var boxes = document.querySelectorAll('input[data-imgopt-upload-toggle="1"]');
        Array.prototype.forEach.call(boxes, function (cb) {
            cb.checked = enabled;
            var host = cb.closest('.imgopt-upload-toggle');
            if (host) {
                host.classList.toggle('is-off', !enabled);
                var labelSpan = host.querySelector('.imgopt-toggle-text');
                if (labelSpan) {
                    labelSpan.textContent = enabled ? I18N.toggleOn : I18N.toggleOff;
                }
            }
        });
        var hiddenFields = document.querySelectorAll('input[name="imgOptCompress"][type="hidden"]');
        Array.prototype.forEach.call(hiddenFields, function (hf) {
            hf.value = enabled ? 'true' : 'false';
        });
    }

    function isUploadUrl(url) {
        if (!url || typeof url !== 'string') return false;
        return url.indexOf('/plugins/drag-and-drop/upload.action') !== -1
            || url.indexOf('/pages/doattachfile.action') !== -1
            || url.indexOf('/pages/plugins/attachments/doattachfile.action') !== -1
            || (url.indexOf('/rest/api/content/') !== -1 && url.indexOf('/child/attachment') !== -1);
    }

    function patchXhrForUploadHeader() {
        if (window.__imgOptXhrPatched) return;
        window.__imgOptXhrPatched = true;
        var origOpen = XMLHttpRequest.prototype.open;
        var origSend = XMLHttpRequest.prototype.send;
        XMLHttpRequest.prototype.open = function (method, url) {
            this.__imgOptUploadTarget = (typeof method === 'string' && method.toUpperCase() === 'POST' && isUploadUrl(url));
            return origOpen.apply(this, arguments);
        };
        XMLHttpRequest.prototype.send = function () {
            if (this.__imgOptUploadTarget) {
                try {
                    this.setRequestHeader('X-ImgOpt-Compress', isCompressionEnabled() ? 'true' : 'false');
                } catch (e) {}
            }
            return origSend.apply(this, arguments);
        };
    }

    function createToolbarToggle() {
        var enabled = isCompressionEnabled();
        var label = document.createElement('label');
        label.className = 'imgopt-upload-toggle' + (enabled ? '' : ' is-off');
        label.id = 'imgopt-editor-upload-toggle';
        label.title = I18N.toggleTitle;

        var cb = document.createElement('input');
        cb.type = 'checkbox';
        cb.checked = enabled;
        cb.setAttribute('data-imgopt-upload-toggle', '1');
        cb.addEventListener('change', function () {
            setCompressionEnabled(cb.checked);
        });

        var span = document.createElement('span');
        span.className = 'imgopt-toggle-text';
        span.textContent = enabled ? I18N.toggleOn : I18N.toggleOff;

        label.appendChild(cb);
        label.appendChild(span);
        return label;
    }

    function injectIntoEditor() {
        if (document.getElementById('imgopt-editor-upload-toggle')) return;
        var toolbar = document.querySelector('#rte-toolbar .aui-toolbar2-secondary')
            || document.querySelector('#rte-toolbar .aui-toolbar2-primary')
            || document.querySelector('#rte-savebar .toolbar-group-edit-actions')
            || document.querySelector('#savebar-container .toolbar-split-left');
        if (toolbar) {
            toolbar.appendChild(createToolbarToggle());
        }
    }

    function injectIntoAttachmentsForm() {
        var form = document.querySelector('form#upload-attachments');
        if (!form || form.querySelector('.imgopt-attach-form-row')) return;

        var enabled = isCompressionEnabled();
        var row = document.createElement('div');
        row.className = 'imgopt-attach-form-row';

        var hidden = document.createElement('input');
        hidden.type = 'hidden';
        hidden.name = 'imgOptCompress';
        hidden.value = enabled ? 'true' : 'false';

        var label = document.createElement('label');
        var cb = document.createElement('input');
        cb.type = 'checkbox';
        cb.checked = enabled;
        cb.setAttribute('data-imgopt-upload-toggle', '1');
        cb.addEventListener('change', function () {
            setCompressionEnabled(cb.checked);
        });

        var text = document.createElement('span');
        text.textContent = I18N.attachLabel;

        label.appendChild(cb);
        label.appendChild(text);
        row.appendChild(hidden);
        row.appendChild(label);

        var submitBtn = form.querySelector('input[type="submit"], button[type="submit"]');
        if (submitBtn && submitBtn.parentNode) {
            submitBtn.parentNode.insertBefore(row, submitBtn);
        } else {
            form.appendChild(row);
        }
    }

    function initWithClientConfig() {
        var url = getContextPath() + '/rest/img-opt/1.0/client-config';
        fetch(url, { credentials: 'same-origin', headers: { 'Accept': 'application/json' } })
            .then(function (r) { return r.ok ? r.json() : null; })
            .then(function (cfg) {
                if (!cfg || !cfg.uploadCompressionEnabled || !cfg.allowUserBypassUpload) {
                    return;
                }
                setCompressionEnabled(isCompressionEnabled());
                patchXhrForUploadHeader();
                injectIntoEditor();
                injectIntoAttachmentsForm();

                if (typeof MutationObserver !== 'undefined') {
                    var observer = new MutationObserver(function () {
                        injectIntoEditor();
                        injectIntoAttachmentsForm();
                    });
                    observer.observe(document.body, { childList: true, subtree: true });
                    setTimeout(function () { observer.disconnect(); }, 20000);
                }
            })
            .catch(function () {});
    }

    if (document.readyState === 'loading') {
        document.addEventListener('DOMContentLoaded', initWithClientConfig);
    } else {
        initWithClientConfig();
    }
})();
