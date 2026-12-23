/**
 * snapstreak_engine.js – Self-contained Android WebView engine for SnapStreak.
 *
 * Includes:
 *   1. Desktop stealth & permissions shim
 *   2. SJSU Meteorology Live Virtual Webcam hook (setInterval-driven for locked-screen runs)
 *   3. 6-Step AI Expected Steps state machine with per-step verification (3x retry) + self-healing
 *   4. Custom Macro replayer & tap recorder
 *   5. Strict recipient safety guard (unchecks My AI, stories, spotlight, groups)
 *   6. Full from-scratch retry (maxFullRetries = 1) on run failure
 */
(function () {
  if (window.__SNAPSTREAK_ANDROID_ENGINE_LOADED__) return;
  window.__SNAPSTREAK_ANDROID_ENGINE_LOADED__ = true;

  // ── 0. Bridge & Logging Helpers ────────────────────────────────────────────
  function bridge() {
    return window.AndroidBridge || null;
  }

  function log(level, message) {
    const b = bridge();
    if (b && typeof b.onLog === 'function') {
      try { b.onLog(String(level || 'INFO'), String(message || '')); } catch (e) {}
    }
    try {
      console.log(`[SnapStreak][${level}] ${message}`);
    } catch (e) {}
  }

  function reportStep(step, total, label) {
    const b = bridge();
    if (b && typeof b.onStepUpdate === 'function') {
      try { b.onStepUpdate(Number(step) || 0, Number(total) || 6, String(label || '')); } catch (e) {}
    }
  }

  function reportComplete(success, resultObj) {
    const b = bridge();
    if (b && typeof b.onRunComplete === 'function') {
      try { b.onRunComplete(!!success, JSON.stringify(resultObj || {})); } catch (e) {}
    }
  }

  function sleep(ms) {
    return new Promise((resolve) => setTimeout(resolve, Math.max(0, ms)));
  }

  let stopRequested = false;
  let running = false;

  function checkStopped() {
    if (stopRequested) {
      throw new Error('STOPPED_BY_USER');
    }
  }

  // ── 1. Desktop Stealth & Permissions Shim ──────────────────────────────────
  try {
    Object.defineProperty(navigator, 'webdriver', { get: () => undefined, configurable: true });
  } catch (e) {}
  try {
    Object.defineProperty(navigator, 'platform', { get: () => 'Win32', configurable: true });
    Object.defineProperty(navigator, 'maxTouchPoints', { get: () => 0, configurable: true });
    Object.defineProperty(navigator, 'hardwareConcurrency', { get: () => 8, configurable: true });
    Object.defineProperty(navigator, 'deviceMemory', { get: () => 8, configurable: true });
    Object.defineProperty(navigator, 'languages', { get: () => ['en-US', 'en'], configurable: true });
  } catch (e) {}
  try {
    const desktopBrands = [
      { brand: 'Google Chrome', version: '131' },
      { brand: 'Chromium', version: '131' },
      { brand: 'Not_A Brand', version: '24' },
    ];
    const fullVersionList = [
      { brand: 'Google Chrome', version: '131.0.6778.200' },
      { brand: 'Chromium', version: '131.0.6778.200' },
      { brand: 'Not_A Brand', version: '24.0.0.0' },
    ];
    const fakeUaData = {
      brands: desktopBrands,
      mobile: false,
      platform: 'Windows',
      getHighEntropyValues: async (hints) => {
        const all = {
          architecture: 'x86',
          bitness: '64',
          brands: desktopBrands,
          fullVersionList,
          mobile: false,
          model: '',
          platform: 'Windows',
          platformVersion: '15.0.0',
          uaFullVersion: '131.0.6778.200',
          wow64: false,
        };
        if (!Array.isArray(hints)) return all;
        const out = { brands: desktopBrands, mobile: false, platform: 'Windows' };
        for (const h of hints) {
          if (h in all) out[h] = all[h];
        }
        return out;
      },
      toJSON: () => ({ brands: desktopBrands, mobile: false, platform: 'Windows' }),
    };
    Object.defineProperty(navigator, 'userAgentData', { get: () => fakeUaData, configurable: true });
  } catch (e) {}
  try {
    if (!window.chrome) window.chrome = {};
    if (!window.chrome.runtime) window.chrome.runtime = {};
  } catch (e) {}

  // Force desktop viewport ONLY on Snapchat Web app (/web or web.snapchat.com), keeping accounts.snapchat.com phone-friendly
  function applyDesktopViewportOnWebApp() {
    try {
      const host = (window.location.hostname || '').toLowerCase();
      const path = (window.location.pathname || '').toLowerCase();
      const isWebApp = host === 'web.snapchat.com' || (host === 'www.snapchat.com' && path.startsWith('/web'));
      if (!isWebApp) return;
      const head = document.head || document.getElementsByTagName('head')[0];
      if (!head) return;
      let meta = document.querySelector('meta[name="viewport"]');
      if (!meta) {
        meta = document.createElement('meta');
        meta.name = 'viewport';
        head.appendChild(meta);
      }
      meta.setAttribute('content', 'width=1280, initial-scale=0.35, minimum-scale=0.25, maximum-scale=3.0, user-scalable=yes');
    } catch (e) {}
  }
  applyDesktopViewportOnWebApp();
  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', applyDesktopViewportOnWebApp);
  }

  if (navigator.permissions && navigator.permissions.query) {
    const origQuery = navigator.permissions.query.bind(navigator.permissions);
    navigator.permissions.query = async function (desc) {
      if (desc && (desc.name === 'camera' || desc.name === 'microphone' || desc.name === 'notifications')) {
        return {
          state: 'granted',
          onchange: null,
          addEventListener: () => {},
          removeEventListener: () => {},
        };
      }
      return origQuery(desc);
    };
  }

  // ── 2. SJSU Meteorology Live Virtual Webcam Hook (Locked-Screen Safe) ──────
  const VIRTUAL_CAM_ID = 'snapstreak-sjsu-webcam-id';
  const VIRTUAL_CAM_LABEL = 'SJSU Meteorology Live Webcam (1080p)';
  const SJSU_WEBCAM_URL = 'https://www.met.sjsu.edu/cam_directory/webcam1/latest.jpg';

  let activeCanvas = null;
  let activeStream = null;
  let renderInterval = null;
  let bgLoaded = false;
  let lastFrameSource = 'initializing';

  const bgImg = new Image();
  bgImg.onload = () => {
    if (bgImg.naturalWidth > 0) {
      bgLoaded = true;
    }
  };

  function applyDataUrl(dataUrl, sourceName) {
    if (!dataUrl || typeof dataUrl !== 'string' || !dataUrl.startsWith('data:image/')) return false;
    window.__SNAPSTREAK_SJSU_DATA_URL__ = dataUrl;
    lastFrameSource = sourceName || 'data_url';
    bgImg.removeAttribute('crossOrigin');
    bgImg.src = dataUrl;
    return true;
  }

  window.addEventListener('SNAPSTREAK_WEBCAM_FRAME', (evt) => {
    const dataUrl = evt && evt.detail && evt.detail.dataUrl;
    if (dataUrl) applyDataUrl(dataUrl, 'injected_event');
  });

  function refreshWebcamFrame(forceRefresh) {
    try {
      const b = bridge();
      if (b && typeof b.getWebcamDataUrl === 'function') {
        const dataUrl = b.getWebcamDataUrl(!!forceRefresh);
        if (dataUrl && applyDataUrl(dataUrl, 'android_bridge')) {
          return true;
        }
      }
    } catch (e) {}
    if (window.__SNAPSTREAK_SJSU_DATA_URL__ && typeof window.__SNAPSTREAK_SJSU_DATA_URL__ === 'string') {
      return applyDataUrl(window.__SNAPSTREAK_SJSU_DATA_URL__, 'window_data_url');
    }
    return false;
  }

  refreshWebcamFrame(false);
  setInterval(() => refreshWebcamFrame(false), 30000);

  window.__SNAPSTREAK_REFRESH_WEBCAM__ = refreshWebcamFrame;
  window.__SNAPSTREAK_WEBCAM_URL__ = SJSU_WEBCAM_URL;
  window.__SNAPSTREAK_WEBCAM_STATUS__ = () => ({
    loaded: bgLoaded,
    source: lastFrameSource,
    width: bgImg.naturalWidth || 1280,
    height: bgImg.naturalHeight || 720,
  });

  function drawFrame(ctx, w, h) {
    if (bgLoaded && bgImg.complete && bgImg.naturalWidth > 0) {
      ctx.fillStyle = '#07090e';
      ctx.fillRect(0, 0, w, h);

      const iw = bgImg.naturalWidth;
      const ih = bgImg.naturalHeight;
      const scale = Math.max(w / iw, h / ih);
      const sw = iw * scale;
      const sh = ih * scale;
      const ox = (w - sw) / 2;
      const oy = (h - sh) / 2;

      ctx.drawImage(bgImg, ox, oy, sw, sh);

      // Subtle keepalive pixel so WebRTC keeps emitting frames while locked
      const pulse = (Date.now() % 1000) / 1000;
      ctx.fillStyle = `rgba(255, 252, 0, ${0.01 + pulse * 0.02})`;
      ctx.fillRect(w - 2, h - 2, 2, 2);
      return;
    }

    const grad = ctx.createLinearGradient(0, 0, w, h);
    grad.addColorStop(0, '#0f172a');
    grad.addColorStop(0.5, '#1e293b');
    grad.addColorStop(1, '#0f172a');
    ctx.fillStyle = grad;
    ctx.fillRect(0, 0, w, h);

    ctx.fillStyle = '#fffc00';
    ctx.font = 'bold 34px system-ui, -apple-system, sans-serif';
    ctx.textAlign = 'center';
    ctx.textBaseline = 'middle';
    ctx.fillText('SJSU Meteorology Live Webcam', w / 2, h / 2 - 20);

    ctx.fillStyle = '#94a3b8';
    ctx.font = '20px system-ui, -apple-system, sans-serif';
    ctx.fillText(new Date().toLocaleString(), w / 2, h / 2 + 28);
  }

  function decorateVideoTrack(videoTrack, w, h) {
    if (!videoTrack) return;
    try {
      Object.defineProperty(videoTrack, 'label', {
        get: () => VIRTUAL_CAM_LABEL,
        configurable: true,
      });
    } catch (e) {}

    const origGetSettings = videoTrack.getSettings ? videoTrack.getSettings.bind(videoTrack) : () => ({});
    videoTrack.getSettings = function () {
      return Object.assign({}, origGetSettings(), {
        width: w,
        height: h,
        frameRate: 20,
        facingMode: 'user',
        deviceId: VIRTUAL_CAM_ID,
        groupId: 'snapstreak-sjsu-group',
      });
    };

    const origGetCapabilities = videoTrack.getCapabilities ? videoTrack.getCapabilities.bind(videoTrack) : () => ({});
    videoTrack.getCapabilities = function () {
      return Object.assign({}, origGetCapabilities(), {
        width: { min: 640, max: 1920 },
        height: { min: 480, max: 1080 },
        frameRate: { min: 15, max: 60 },
        facingMode: ['user', 'environment'],
        deviceId: VIRTUAL_CAM_ID,
      });
    };

    videoTrack.stop = function () {};
  }

  function getOrCreateVirtualStream(width = 1280, height = 720) {
    try {
      if (activeStream && activeStream.active) {
        const tracks = activeStream.getVideoTracks();
        if (tracks.length > 0 && tracks[0].readyState === 'live') {
          const out = activeStream.clone ? activeStream.clone() : activeStream;
          decorateVideoTrack(
            out.getVideoTracks()[0],
            activeCanvas ? activeCanvas.width : width,
            activeCanvas ? activeCanvas.height : height
          );
          return out;
        }
      }

      if (!activeCanvas) {
        activeCanvas = document.createElement('canvas');
        activeCanvas.width = width;
        activeCanvas.height = height;
      }

      const ctx = activeCanvas.getContext('2d', { alpha: false });
      drawFrame(ctx, activeCanvas.width, activeCanvas.height);

      // setInterval keeps rendering even when the phone screen is off / locked
      if (renderInterval) clearInterval(renderInterval);
      renderInterval = setInterval(() => {
        try {
          drawFrame(ctx, activeCanvas.width, activeCanvas.height);
        } catch (e) {}
      }, 50);

      activeStream = activeCanvas.captureStream(20);
      decorateVideoTrack(activeStream.getVideoTracks()[0], activeCanvas.width, activeCanvas.height);

      const out = activeStream.clone ? activeStream.clone() : activeStream;
      decorateVideoTrack(out.getVideoTracks()[0], activeCanvas.width, activeCanvas.height);
      return out;
    } catch (err) {
      return null;
    }
  }

  if (!navigator.mediaDevices) {
    try { navigator.mediaDevices = {}; } catch (e) {}
  }

  if (navigator.mediaDevices) {
    const origGetUserMedia = navigator.mediaDevices.getUserMedia
      ? navigator.mediaDevices.getUserMedia.bind(navigator.mediaDevices)
      : null;

    const customGetUserMedia = async function (constraints) {
      if (constraints && constraints.video) {
        let w = 1280;
        let h = 720;
        if (typeof constraints.video === 'object') {
          if (constraints.video.width) {
            w = constraints.video.width.ideal || constraints.video.width.exact || constraints.video.width || 1280;
          }
          if (constraints.video.height) {
            h = constraints.video.height.ideal || constraints.video.height.exact || constraints.video.height || 720;
          }
        }
        const stream = getOrCreateVirtualStream(
          Math.min(1920, Math.max(640, Number(w) || 1280)),
          Math.min(1080, Math.max(480, Number(h) || 720))
        );
        if (stream) return stream;
      }
      if (origGetUserMedia) return origGetUserMedia(constraints);
      throw new DOMException('Requested device not found', 'NotFoundError');
    };

    try {
      navigator.mediaDevices.getUserMedia = customGetUserMedia;
      if (typeof MediaDevices !== 'undefined' && MediaDevices.prototype) {
        MediaDevices.prototype.getUserMedia = customGetUserMedia;
      }
    } catch (e) {}

    const origEnumerate = navigator.mediaDevices.enumerateDevices
      ? navigator.mediaDevices.enumerateDevices.bind(navigator.mediaDevices)
      : null;

    const customEnumerateDevices = async function () {
      let devices = [];
      if (origEnumerate) {
        try { devices = await origEnumerate(); } catch (e) {}
      }
      const virtualCam = {
        deviceId: VIRTUAL_CAM_ID,
        kind: 'videoinput',
        label: VIRTUAL_CAM_LABEL,
        groupId: 'snapstreak-sjsu-group',
        toJSON() {
          return {
            deviceId: this.deviceId,
            kind: this.kind,
            label: this.label,
            groupId: this.groupId,
          };
        },
      };
      return [virtualCam, ...devices.filter((d) => d.deviceId !== VIRTUAL_CAM_ID)];
    };

    try {
      navigator.mediaDevices.enumerateDevices = customEnumerateDevices;
      if (typeof MediaDevices !== 'undefined' && MediaDevices.prototype) {
        MediaDevices.prototype.enumerateDevices = customEnumerateDevices;
      }
    } catch (e) {}
  }

  // ── 3. DOM & Safety Helpers ────────────────────────────────────────────────
  const FORBIDDEN_TARGETS = [
    'my ai',
    'team snapchat',
    'my story',
    'our story',
    'spotlight',
    'new group',
  ];

  function isHudNode(el) {
    return !!(el && el.closest && el.closest('#snapstreak-hud-host, #snapstreak-shadow-host'));
  }

  function isVisible(el) {
    if (!el || isHudNode(el)) return false;
    try {
      const style = window.getComputedStyle(el);
      if (style.display === 'none' || style.visibility === 'hidden' || parseFloat(style.opacity) === 0) {
        return false;
      }
      const r = el.getBoundingClientRect();
      return r.width > 4 && r.height > 4;
    } catch (e) {
      return false;
    }
  }

  function centerOf(el) {
    const r = el.getBoundingClientRect();
    return {
      x: Math.round(r.left + r.width / 2),
      y: Math.round(r.top + r.height / 2),
      w: Math.round(r.width),
      h: Math.round(r.height),
    };
  }

  function getAllButtons() {
    return Array.from(document.querySelectorAll('button, div[role="button"], span[role="button"], [role="submit"]')).filter(isVisible);
  }

  function simulateClick(el) {
    if (!el) return false;
    try {
      const r = el.getBoundingClientRect();
      const cx = r.left + r.width / 2;
      const cy = r.top + r.height / 2;
      const opts = { bubbles: true, cancelable: true, view: window, clientX: cx, clientY: cy };
      try { el.dispatchEvent(new PointerEvent('pointerdown', opts)); } catch (e) {}
      el.dispatchEvent(new MouseEvent('mousedown', opts));
      try { el.dispatchEvent(new PointerEvent('pointerup', opts)); } catch (e) {}
      el.dispatchEvent(new MouseEvent('mouseup', opts));
      if (typeof el.click === 'function') el.click();
      return true;
    } catch (e) {
      return false;
    }
  }

  function simulateClickAt(x, y) {
    const el = document.elementFromPoint(x, y);
    if (!el || isHudNode(el)) return false;
    return simulateClick(el);
  }

  function dispatchKey(key) {
    const target = document.activeElement || document.body || document;
    const opts = { key, code: key, bubbles: true, cancelable: true };
    try { target.dispatchEvent(new KeyboardEvent('keydown', opts)); } catch (e) {}
    try { target.dispatchEvent(new KeyboardEvent('keyup', opts)); } catch (e) {}
  }

  function setInputValue(input, text) {
    if (!input) return false;
    try {
      input.focus();
      const proto = window.HTMLInputElement && window.HTMLInputElement.prototype;
      const setter = proto ? Object.getOwnPropertyDescriptor(proto, 'value')?.set : null;
      if (setter) {
        setter.call(input, text);
      } else {
        input.value = text;
      }
      input.dispatchEvent(new Event('input', { bubbles: true }));
      input.dispatchEvent(new Event('change', { bubbles: true }));
      return true;
    } catch (e) {
      return false;
    }
  }

  function normalizeName(s) {
    return String(s || '').toLowerCase().replace(/[^a-z0-9]/g, '');
  }

  function isStrictFriendMatch(candidate, targetFriend) {
    const cRaw = String(candidate || '').trim().toLowerCase();
    const tRaw = String(targetFriend || '').trim().toLowerCase();
    if (!cRaw || !tRaw) return false;
    if (FORBIDDEN_TARGETS.some((f) => cRaw.includes(f))) return false;
    if (cRaw === tRaw) return true;
    const cNorm = normalizeName(cRaw);
    const tNorm = normalizeName(tRaw);
    return tNorm.length >= 3 && (cNorm === tNorm || cNorm.includes(tNorm));
  }

  // ── 4. Screen State Detector (mirrors automation.py) ───────────────────────
  function getSidebarCutoff() {
    return window.innerWidth >= 700 ? 280 : 0;
  }

  function detectScreenState() {
    const vw = window.innerWidth || 1280;
    const vh = window.innerHeight || 800;
    const minLeft = getSidebarCutoff();
    const allBtns = getAllButtons();

    // 1. Login form
    const loginInput = document.querySelector('input[name="accountIdentifier"], input[autocomplete="username"], input[type="password"]');
    if (loginInput && isVisible(loginInput)) {
      return { state: 'LOGIN_REQUIRED' };
    }

    // 2. Blocking modal
    const modal = Array.from(document.querySelectorAll('[role="dialog"], [aria-modal="true"]')).find((el) => {
      if (!isVisible(el)) return false;
      const t = (el.innerText || '').toLowerCase();
      return t.includes('turn on notifications') || t.includes('allow') || t.includes('accept cookies') || t.includes('got it');
    });
    if (modal) {
      return { state: 'BLOCKED_MODAL' };
    }

    // 3. Send-To Drawer
    const searchInputs = Array.from(document.querySelectorAll('input[placeholder*="Search" i], input[aria-label*="Search" i]')).filter(isVisible);
    const drawerSearch = searchInputs.find((inp) => inp.getBoundingClientRect().left >= minLeft);

    let finalSendBtn = null;
    let sendToBtn = null;
    let downloadBtn = null;

    for (const b of allBtns) {
      const r = b.getBoundingClientRect();
      if (r.left < minLeft) continue;
      const txt = (b.innerText || b.textContent || '').trim().toLowerCase();
      const aria = (b.getAttribute('aria-label') || b.getAttribute('title') || '').trim().toLowerCase();

      if (txt === 'send to' || aria === 'send to' || txt.startsWith('send to')) {
        sendToBtn = b;
      } else if (txt === 'download' || aria === 'download') {
        downloadBtn = b;
      } else if (
        r.top > vh * 0.68 &&
        (txt === 'send' || aria === 'send' || aria === 'send snap' || txt === 'send snap')
      ) {
        finalSendBtn = b;
      }
    }

    const checkedEls = Array.from(document.querySelectorAll('[aria-checked="true"], input[type="checkbox"]:checked')).filter((el) => {
      if (!isVisible(el)) return false;
      return el.getBoundingClientRect().left >= minLeft;
    });

    if (drawerSearch || finalSendBtn || checkedEls.length > 0) {
      const hasSendToHeader = Array.from(document.querySelectorAll('div, span, h1, h2, h3')).some((el) => {
        if (!isVisible(el)) return false;
        const r = el.getBoundingClientRect();
        if (r.left < minLeft || r.top > 320) return false;
        const t = (el.innerText || '').trim().toLowerCase();
        return t === 'send to' || t === 'send to...' || t === 'shortcuts' || t === 'recents' || t === 'best friends';
      });
      if (drawerSearch || hasSendToHeader || checkedEls.length > 0 || (finalSendBtn && !sendToBtn)) {
        return {
          state: 'SEND_TO_DRAWER',
          selected_count: checkedEls.length,
          search_coords: drawerSearch ? centerOf(drawerSearch) : null,
          final_send_coords: finalSendBtn ? centerOf(finalSendBtn) : null,
        };
      }
    }

    // 4. Photo Captured Preview
    if (sendToBtn || (downloadBtn && !drawerSearch)) {
      return {
        state: 'PHOTO_CAPTURED',
        send_to_coords: sendToBtn ? centerOf(sendToBtn) : { x: Math.round(vw * 0.62), y: Math.round(vh * 0.92) },
        download_coords: downloadBtn ? centerOf(downloadBtn) : null,
      };
    }

    // 4b. Starter Step: "Click the Camera to send Snaps"
    const clickCameraTextEl = Array.from(document.querySelectorAll('h1, h2, h3, div, span, p')).find((el) => {
      if (!isVisible(el)) return false;
      const r = el.getBoundingClientRect();
      if (r.left < minLeft - 40) return false;
      const t = (el.innerText || el.textContent || '').trim().toLowerCase();
      return t.includes('click the camera') || (t.includes('send snaps') && t.includes('camera'));
    });

    if (clickCameraTextEl) {
      const tr = clickCameraTextEl.getBoundingClientRect();
      const cx = Math.round(tr.left + tr.width / 2);
      let circleBtn = null;
      const parentCard = clickCameraTextEl.closest('div[class*="card" i], div[class*="container" i], div') || clickCameraTextEl.parentElement;
      if (parentCard) {
        const btns = parentCard.querySelectorAll('button, div[role="button"], svg');
        for (const b of btns) {
          if (isVisible(b)) { circleBtn = b; break; }
        }
      }
      const camCoords = circleBtn ? centerOf(circleBtn) : { x: cx, y: Math.max(120, Math.round(tr.top - 90)), w: 80, h: 80 };
      return {
        state: 'CLICK_CAMERA_PROMPT',
        camera_open_coords: camCoords,
        prompt_text: (clickCameraTextEl.innerText || clickCameraTextEl.textContent || '').trim(),
      };
    }

    // 5. Camera Viewfinder Ready
    const videos = Array.from(document.querySelectorAll('video')).filter((v) => {
      if (!isVisible(v)) return false;
      const r = v.getBoundingClientRect();
      return r.left >= minLeft - 40 && r.width > 160 && r.height > 180;
    });

    const tooltipEl = Array.from(document.querySelectorAll('div, span')).find((el) => {
      if (!isVisible(el)) return false;
      const t = (el.innerText || '').trim().toLowerCase();
      return t.includes('click to take a picture');
    });

    const cameraRect = videos.length > 0
      ? videos[0].getBoundingClientRect()
      : { left: minLeft + 80, right: vw - 80, top: 80, bottom: vh - 20, width: Math.max(300, vw - minLeft - 160), height: vh - 100 };
    const camCenterX = (cameraRect.left + cameraRect.right) / 2;

    const shutterCandidates = [];
    for (const b of allBtns) {
      const r = b.getBoundingClientRect();
      if (r.left < minLeft) continue;
      const aria = ((b.getAttribute('aria-label') || '') + ' ' + (b.getAttribute('title') || '')).toLowerCase();
      const txt = (b.innerText || '').trim().toLowerCase();
      if (aria.includes('lens') || aria.includes('filter') || aria.includes('close') || aria.includes('more') || txt === '✕') {
        continue;
      }
      if (aria.includes('take a picture') || aria.includes('capture') || aria.includes('shutter') || aria.includes('take snap')) {
        shutterCandidates.push({ el: b, score: 1000, pos: centerOf(b) });
        continue;
      }
      const isRoundish = r.width >= 44 && r.width <= 115 && r.height >= 44 && r.height <= 115 && Math.abs(r.width - r.height) <= 16;
      const cx = r.left + r.width / 2;
      const cy = r.top + r.height / 2;
      const dist = Math.abs(cx - camCenterX);
      if (isRoundish && cy > vh * 0.55 && cy < vh * 0.98 && dist < 110) {
        shutterCandidates.push({ el: b, score: 500 - dist, pos: centerOf(b) });
      }
    }

    shutterCandidates.sort((a, b) => b.score - a.score);
    let shutterBtn = null;
    if (shutterCandidates.length > 0) {
      shutterBtn = shutterCandidates[0].pos;
    } else if (tooltipEl) {
      const tr = tooltipEl.getBoundingClientRect();
      shutterBtn = { x: Math.round(tr.left + tr.width / 2), y: Math.round(tr.bottom + 42), w: 68, h: 68 };
    } else if (videos.length > 0) {
      shutterBtn = { x: Math.round(camCenterX), y: Math.round(cameraRect.bottom - 65), w: 68, h: 68 };
    }

    if (videos.length > 0 || shutterBtn) {
      return {
        state: 'CAMERA_READY',
        shutter_coords: shutterBtn || { x: Math.round(camCenterX), y: Math.round(vh * 0.88) },
        video_active: videos.length > 0,
      };
    }

    // 6. Open chat conversation
    const chatInput = Array.from(document.querySelectorAll('input[placeholder*="Send a chat" i], textarea[placeholder*="Send a chat" i], [contenteditable="true"]')).find((el) => {
      if (!isVisible(el)) return false;
      return el.getBoundingClientRect().left >= minLeft;
    });
    if (chatInput) return { state: 'CHAT_OPEN' };

    return { state: 'HOME_NO_CAMERA' };
  }

  async function waitForStates(expectedStates, timeoutMs = 2500) {
    const start = Date.now();
    let last = detectScreenState();
    while (Date.now() - start < timeoutMs) {
      checkStopped();
      last = detectScreenState();
      if (expectedStates.includes(last.state)) {
        return { matched: true, stateInfo: last };
      }
      await sleep(220);
    }
    return { matched: expectedStates.includes(last.state), stateInfo: last };
  }

  // ── 5. Action Helpers ──────────────────────────────────────────────────────
  function dismissBlockers() {
    const dismissLabels = ['got it', 'not now', 'maybe later', 'skip', 'close', 'accept', 'allow', 'ok', 'dismiss'];
    let clicked = 0;
    for (const b of getAllButtons()) {
      const dialog = b.closest('[role="dialog"], [aria-modal="true"]');
      if (!dialog) continue;
      const t = (b.innerText || b.getAttribute('aria-label') || '').trim().toLowerCase();
      if (dismissLabels.some((lbl) => t === lbl || t.includes(lbl))) {
        if (simulateClick(b)) clicked++;
      }
    }
    return clicked;
  }

  function clickStarterCamera(stateInfo) {
    const explicit = document.querySelector('#starter-cam-btn, #starter-card, [data-testid*="open-camera" i]');
    if (explicit && isVisible(explicit)) {
      return simulateClick(explicit);
    }
    const textEl = Array.from(document.querySelectorAll('h1, h2, h3, div, span, p')).find((el) => {
      if (!isVisible(el)) return false;
      const t = (el.innerText || el.textContent || '').trim().toLowerCase();
      return t.includes('click the camera') || (t.includes('send snaps') && t.includes('camera'));
    });
    if (textEl) {
      const card = textEl.closest('button, div[role="button"], div[class*="card" i], div') || textEl.parentElement;
      if (card) {
        const innerBtn = card.querySelector('button, div[role="button"]');
        if (innerBtn && isVisible(innerBtn)) return simulateClick(innerBtn);
        return simulateClick(card);
      }
    }
    if (stateInfo && stateInfo.camera_open_coords) {
      return simulateClickAt(stateInfo.camera_open_coords.x, stateInfo.camera_open_coords.y);
    }
    return false;
  }

  function clickShutter(stateInfo, useDomFallback) {
    const minLeft = getSidebarCutoff();
    const btns = getAllButtons();
    for (const b of btns) {
      const r = b.getBoundingClientRect();
      if (r.left < minLeft) continue;
      const aria = ((b.getAttribute('aria-label') || '') + ' ' + (b.getAttribute('title') || '')).toLowerCase();
      if (b.id === 'shutter-btn' || aria.includes('take a picture') || aria.includes('capture') || aria.includes('shutter') || aria.includes('take snap')) {
        return simulateClick(b);
      }
    }
    if (!useDomFallback && stateInfo && stateInfo.shutter_coords) {
      return simulateClickAt(stateInfo.shutter_coords.x, stateInfo.shutter_coords.y);
    }
    if (stateInfo && stateInfo.shutter_coords) {
      return simulateClickAt(stateInfo.shutter_coords.x, stateInfo.shutter_coords.y);
    }
    return false;
  }

  function clickSendTo(stateInfo) {
    const minLeft = getSidebarCutoff();
    for (const b of getAllButtons()) {
      const r = b.getBoundingClientRect();
      if (r.left < minLeft) continue;
      const txt = (b.innerText || b.textContent || '').trim().toLowerCase();
      const aria = (b.getAttribute('aria-label') || '').trim().toLowerCase();
      if (txt === 'send to' || aria === 'send to' || txt.startsWith('send to')) {
        return simulateClick(b);
      }
    }
    if (stateInfo && stateInfo.send_to_coords) {
      return simulateClickAt(stateInfo.send_to_coords.x, stateInfo.send_to_coords.y);
    }
    return false;
  }

  function clickFinalSend(stateInfo) {
    const minLeft = getSidebarCutoff();
    const vh = window.innerHeight || 800;
    for (const b of getAllButtons()) {
      const r = b.getBoundingClientRect();
      if (r.left < minLeft) continue;
      const txt = (b.innerText || b.textContent || '').trim().toLowerCase();
      const aria = (b.getAttribute('aria-label') || '').trim().toLowerCase();
      if (b.id === 'final-send-btn' || (r.top > vh * 0.65 && (txt === 'send' || aria === 'send' || txt === 'send snap' || aria === 'send snap'))) {
        return simulateClick(b);
      }
    }
    if (stateInfo && stateInfo.final_send_coords) {
      return simulateClickAt(stateInfo.final_send_coords.x, stateInfo.final_send_coords.y);
    }
    return false;
  }

  function getDrawerRows() {
    const minLeft = getSidebarCutoff();
    const candidates = Array.from(document.querySelectorAll('li, [role="listitem"], [role="option"], [role="row"], .row-item'));
    return candidates.filter((el) => {
      if (!isVisible(el)) return false;
      const r = el.getBoundingClientRect();
      return r.left >= minLeft && r.height >= 28 && r.height <= 115;
    });
  }

  function isRowChecked(row) {
    if (!row) return false;
    if (row.getAttribute('aria-checked') === 'true' || row.getAttribute('aria-selected') === 'true') return true;
    if (row.querySelector('[aria-checked="true"], input[type="checkbox"]:checked')) return true;
    const svgs = row.querySelectorAll('svg');
    for (const svg of svgs) {
      const sr = svg.getBoundingClientRect();
      if (sr.left > row.getBoundingClientRect().left + 100) {
        const style = window.getComputedStyle(svg);
        const fill = (svg.getAttribute('fill') || style.fill || '').toLowerCase();
        const color = (style.color || '').toLowerCase();
        if (fill.includes('11, 173, 255') || fill.includes('0badff') || color.includes('11, 173, 255')) {
          return true;
        }
      }
    }
    return false;
  }

  function auditAndSanitizeSelections(allowedFriends) {
    const validSelected = [];
    const unselectedForbidden = [];
    for (const row of getDrawerRows()) {
      const rawText = (row.dataset && row.dataset.name) || (row.innerText || row.textContent || '').trim().split('\n')[0].trim();
      const lower = rawText.toLowerCase();
      if (!isRowChecked(row)) continue;

      const isForbidden = FORBIDDEN_TARGETS.some((f) => lower.includes(f));
      const isAllowed = !allowedFriends || !allowedFriends.length || allowedFriends.some((f) => isStrictFriendMatch(rawText, f));

      if (isForbidden || !isAllowed) {
        simulateClick(row);
        unselectedForbidden.push(rawText || 'Forbidden Target');
      } else {
        validSelected.push(rawText || 'Recipient');
      }
    }
    for (const bad of unselectedForbidden) {
      log('WARN', `🛡️ Safety Guard: Unchecked unauthorized/forbidden recipient '${bad}'!`);
    }
    return { validSelected, unselectedForbidden };
  }

  async function selectFriendsInDrawer(friends, selectionMethod, shortcutName) {
    const selected = [];
    const minLeft = getSidebarCutoff();

    if (selectionMethod === 'shortcut') {
      const targetLower = String(shortcutName || 'streaks').trim().toLowerCase();
      const ignored = ['all', 'recents', 'groups', 'best friends', 'contacts', 'following', 'friends'];
      const pill = getAllButtons().find((p) => {
        const r = p.getBoundingClientRect();
        if (r.left < minLeft || r.top < 60 || r.top > 360 || r.height > 54) return false;
        const t = (p.innerText || p.textContent || '').trim();
        const lower = t.toLowerCase();
        if (!t || FORBIDDEN_TARGETS.some((f) => lower.includes(f)) || ignored.includes(lower)) return false;
        return lower === targetLower || lower.includes(targetLower);
      });
      if (pill) {
        simulateClick(pill);
        log('INFO', `✨ Clicked shortcut pill '${(pill.innerText || '').trim()}'`);
        await sleep(500);
        const selectAllBtn = getAllButtons().find((b) => (b.innerText || '').trim().toLowerCase() === 'select all');
        if (selectAllBtn) {
          simulateClick(selectAllBtn);
          await sleep(400);
          const audit = auditAndSanitizeSelections(friends);
          if (audit.validSelected.length > 0) return audit.validSelected;
        }
      }
    }

    for (const friend of friends) {
      checkStopped();
      const clean = String(friend || '').trim();
      if (!clean) continue;
      if (FORBIDDEN_TARGETS.some((f) => clean.toLowerCase().includes(f))) {
        log('WARN', `🛡️ Skipping forbidden target '${clean}'`);
        continue;
      }

      // Direct row scan
      let matchedRow = getDrawerRows().find((row) => {
        const label = (row.dataset && row.dataset.name) || (row.innerText || '').split('\n')[0].trim();
        return isStrictFriendMatch(label, clean);
      });

      if (matchedRow) {
        if (!isRowChecked(matchedRow)) {
          simulateClick(matchedRow);
        }
        const label = (matchedRow.dataset && matchedRow.dataset.name) || (matchedRow.innerText || '').split('\n')[0].trim();
        selected.push(label || clean);
        log('INFO', `✓ Selected '${clean}' directly in Send-To drawer.`);
        await sleep(250);
        continue;
      }

      // Search fallback
      const searchInput = Array.from(document.querySelectorAll('input[placeholder*="Search" i], input[aria-label*="Search" i], input[type="search"], input[type="text"]')).find((inp) => {
        if (!isVisible(inp)) return false;
        return inp.getBoundingClientRect().left >= minLeft;
      });
      if (searchInput) {
        const query = clean.replace(/[^a-zA-Z0-9_.-]+/g, '') || clean;
        setInputValue(searchInput, query);
        await sleep(500);
        matchedRow = getDrawerRows().find((row) => {
          const label = (row.dataset && row.dataset.name) || (row.innerText || '').split('\n')[0].trim();
          return isStrictFriendMatch(label, clean);
        });
        if (matchedRow) {
          if (!isRowChecked(matchedRow)) simulateClick(matchedRow);
          const label = (matchedRow.dataset && matchedRow.dataset.name) || (matchedRow.innerText || '').split('\n')[0].trim();
          selected.push(label || clean);
          log('INFO', `✓ Found & selected '${clean}' via drawer search.`);
        } else {
          log('WARN', `⚠ Could not find recipient '${clean}' in Send-To drawer.`);
        }
        setInputValue(searchInput, '');
        await sleep(200);
      }
    }

    return selected;
  }

  // ── 6. AI Expected Steps (6 Verified Steps, 3x Retry Each) ─────────────────
  async function runAiExpectedSteps(cfg) {
    const friends = Array.isArray(cfg.friends) && cfg.friends.length ? cfg.friends : ['*//Eric\\*', 'Dylan'];
    const selectionMethod = cfg.selectionMethod || 'direct';
    const shortcutName = cfg.shortcutName || 'Streaks';
    const delayMs = Math.max(400, Math.min(8000, Number(cfg.stepDelaySeconds || 1.5) * 1000));
    const previewOnly = !!cfg.previewOnly;
    const maxRetries = Math.max(1, Number(cfg.maxStepRetries || 3));

    // Step 1: Prepare & inject SJSU webcam
    reportStep(1, 6, 'Preparing & SJSU Webcam');
    log('INFO', '🧠 [AI Expected Steps 1/6] Preparing Snapchat Web & refreshing SJSU webcam...');
    let stateInfo = {};
    let state = 'UNKNOWN';
    for (let attempt = 1; attempt <= maxRetries; attempt++) {
      checkStopped();
      refreshWebcamFrame(false);
      dismissBlockers();
      stateInfo = detectScreenState();
      state = stateInfo.state;

      if (state === 'LOGIN_REQUIRED') {
        const msg = 'Snapchat is on the Login screen. Sign in once in the Snapchat Web tab.';
        log('ERROR', `❌ ${msg}`);
        return { ok: false, loginRequired: true, error: msg, friends: {} };
      }
      if (state === 'CHAT_OPEN') {
        log('INFO', `↩ [Step 1/6 Attempt ${attempt}/${maxRetries}] Closing open chat panel...`);
        dispatchKey('Escape');
        await sleep(450);
        stateInfo = detectScreenState();
        state = stateInfo.state;
      }
      if (!['BLOCKED_MODAL', 'CHAT_OPEN'].includes(state)) {
        log('INFO', `✅ [Step 1/6 Verified] Initial screen ready (state=${state}).`);
        break;
      }
      await sleep(350);
    }

    await sleep(Math.round(delayMs * 0.25));

    // Step 2: Starter Step — Click Camera to send Snaps
    reportStep(2, 6, 'Starter Step: Open Camera');
    stateInfo = detectScreenState();
    state = stateInfo.state;
    if (!['PHOTO_CAPTURED', 'SEND_TO_DRAWER'].includes(state)) {
      log('INFO', '🧠 [AI Expected Steps 2/6] Starter Step: Verifying camera viewfinder...');
      for (let attempt = 1; attempt <= maxRetries; attempt++) {
        checkStopped();
        stateInfo = detectScreenState();
        state = stateInfo.state;
        if (['CAMERA_READY', 'PHOTO_CAPTURED', 'SEND_TO_DRAWER'].includes(state)) {
          log('INFO', `✅ [Step 2/6 Verified] Camera viewfinder active (state=${state}).`);
          break;
        }
        log('INFO', `📸 [Step 2/6 Attempt ${attempt}/${maxRetries}] Clicking Starter Camera prompt...`);
        clickStarterCamera(stateInfo);
        await sleep(350);
        refreshWebcamFrame(false);
        const w = await waitForStates(['CAMERA_READY', 'PHOTO_CAPTURED', 'SEND_TO_DRAWER'], Math.max(1500, delayMs));
        stateInfo = w.stateInfo;
        state = stateInfo.state;
        if (w.matched) {
          log('INFO', `✅ [Step 2/6 Verified] Camera viewfinder ready on attempt ${attempt}/${maxRetries}!`);
          break;
        }
        log('WARN', `⚠️ [Step 2/6 Attempt ${attempt}/${maxRetries}] Viewfinder not ready (state=${state}), retrying...`);
      }
    }

    // Step 3: Capture Snap (Shutter)
    reportStep(3, 6, 'Capturing SJSU Snap');
    stateInfo = detectScreenState();
    state = stateInfo.state;
    if (!['PHOTO_CAPTURED', 'SEND_TO_DRAWER'].includes(state)) {
      for (let attempt = 1; attempt <= maxRetries; attempt++) {
        checkStopped();
        stateInfo = detectScreenState();
        state = stateInfo.state;
        if (['PHOTO_CAPTURED', 'SEND_TO_DRAWER'].includes(state)) break;

        if (['CLICK_CAMERA_PROMPT', 'HOME_NO_CAMERA', 'CHAT_OPEN'].includes(state)) {
          log('INFO', `🔄 [Step 3/6 Self-Heal] State slipped to ${state}; re-clicking Starter Camera...`);
          clickStarterCamera(stateInfo);
          await waitForStates(['CAMERA_READY'], 1800);
          stateInfo = detectScreenState();
        }

        log('INFO', `🧠 [Step 3/6 Attempt ${attempt}/${maxRetries}] Clicking center Shutter button...`);
        clickShutter(stateInfo, attempt >= 2);
        const w = await waitForStates(['PHOTO_CAPTURED', 'SEND_TO_DRAWER'], Math.max(1000, delayMs));
        stateInfo = w.stateInfo;
        state = stateInfo.state;
        if (w.matched) {
          log('INFO', `✅ [Step 3/6 Verified] Snap captured (state=${state}) on attempt ${attempt}/${maxRetries}!`);
          break;
        }
        log('WARN', `⚠️ [Step 3/6 Attempt ${attempt}/${maxRetries}] Photo preview not detected (state=${state}), retrying...`);
      }
    }
    if (!['PHOTO_CAPTURED', 'SEND_TO_DRAWER'].includes(state)) {
      const msg = `Step 3/6 failed after ${maxRetries} attempts: Shutter did not reach PHOTO_CAPTURED (state=${state}).`;
      log('ERROR', `❌ ${msg}`);
      return { ok: false, error: msg };
    }

    // Step 4: Click "Send To"
    reportStep(4, 6, "Opening 'Send To'");
    if (state !== 'SEND_TO_DRAWER') {
      for (let attempt = 1; attempt <= maxRetries; attempt++) {
        checkStopped();
        stateInfo = detectScreenState();
        state = stateInfo.state;
        if (state === 'SEND_TO_DRAWER') break;

        if (['CAMERA_READY', 'CLICK_CAMERA_PROMPT'].includes(state)) {
          log('INFO', `🔄 [Step 4/6 Self-Heal] State slipped to ${state}; recapturing snap...`);
          if (state === 'CLICK_CAMERA_PROMPT') {
            clickStarterCamera(stateInfo);
            await waitForStates(['CAMERA_READY'], 1500);
          }
          clickShutter(detectScreenState(), true);
          await waitForStates(['PHOTO_CAPTURED'], 1500);
          stateInfo = detectScreenState();
        }

        log('INFO', `🧠 [Step 4/6 Attempt ${attempt}/${maxRetries}] Clicking 'Send To' button...`);
        clickSendTo(stateInfo);
        const w = await waitForStates(['SEND_TO_DRAWER'], Math.max(1000, delayMs));
        stateInfo = w.stateInfo;
        state = stateInfo.state;
        if (w.matched) {
          log('INFO', `✅ [Step 4/6 Verified] 'Send To' drawer opened on attempt ${attempt}/${maxRetries}!`);
          break;
        }
        log('WARN', `⚠️ [Step 4/6 Attempt ${attempt}/${maxRetries}] 'Send To' drawer not open yet (state=${state}), retrying...`);
      }
    }
    if (state !== 'SEND_TO_DRAWER') {
      const msg = `Step 4/6 failed after ${maxRetries} attempts: Send-To drawer did not open (state=${state}).`;
      log('ERROR', `❌ ${msg}`);
      return { ok: false, error: msg };
    }

    // Step 5: Select Recipients + Safety Guard Audit
    reportStep(5, 6, 'Selecting Friends & Audit');
    let finalSelected = [];
    for (let attempt = 1; attempt <= maxRetries; attempt++) {
      checkStopped();
      log('INFO', `🧠 [Step 5/6 Attempt ${attempt}/${maxRetries}] Selecting recipients (${friends.join(', ')})...`);
      await selectFriendsInDrawer(friends, selectionMethod, shortcutName);
      await sleep(300);
      const audit = auditAndSanitizeSelections(friends);
      finalSelected = audit.validSelected;

      const missing = friends.filter((f) => !finalSelected.some((sel) => isStrictFriendMatch(sel, f)));
      if (finalSelected.length > 0 && (missing.length === 0 || selectionMethod === 'shortcut')) {
        log('INFO', `✅ [Step 5/6 Verified] Selected & audited: ${finalSelected.join(', ')}`);
        break;
      }
      log('WARN', `⚠️ [Step 5/6 Attempt ${attempt}/${maxRetries}] Missing recipients: ${missing.join(', ')}`);
    }
    if (!finalSelected.length) {
      const msg = `Step 5/6 failed after ${maxRetries} attempts: No valid streak recipients selected.`;
      log('ERROR', `❌ ${msg}`);
      return { ok: false, error: msg };
    }

    // Step 6: Preview pause or Final Send
    if (previewOnly) {
      reportStep(6, 6, 'Preview Ready (Paused)');
      log('INFO', `🧪 [Preview Ready] Paused before final Send. Verified recipients: ${finalSelected.join(', ')}`);
      return { ok: true, previewReady: true, sentTo: finalSelected };
    }

    reportStep(6, 6, 'Sending & Verifying');
    let sendVerified = false;
    for (let attempt = 1; attempt <= maxRetries; attempt++) {
      checkStopped();
      auditAndSanitizeSelections(friends);
      log('INFO', `🧠 [Step 6/6 Attempt ${attempt}/${maxRetries}] Clicking final 'Send' button...`);
      clickFinalSend(detectScreenState());
      const w = await waitForStates(['CAMERA_READY', 'CLICK_CAMERA_PROMPT', 'HOME_NO_CAMERA', 'CHAT_OPEN'], Math.max(1000, delayMs));
      const stAfter = w.stateInfo.state;
      if (w.matched || stAfter !== 'SEND_TO_DRAWER') {
        log('INFO', `✅ [Step 6/6 Verified] Send-To drawer closed (state=${stAfter}) on attempt ${attempt}/${maxRetries}!`);
        sendVerified = true;
        break;
      }
      log('WARN', `⚠️ [Step 6/6 Attempt ${attempt}/${maxRetries}] Send-To drawer still open, retrying Send...`);
    }
    if (!sendVerified) {
      const msg = `Step 6/6 failed after ${maxRetries} attempts: Send-To drawer remained open.`;
      log('ERROR', `❌ ${msg}`);
      return { ok: false, error: msg };
    }

    log('INFO', `🎉 Streak snap sent & verified to: ${finalSelected.join(', ')}!`);
    return { ok: true, sentTo: finalSelected };
  }

  // ── 7. Custom Macro Replayer ───────────────────────────────────────────────
  async function replayMacro(cfg) {
    const friends = Array.isArray(cfg.friends) && cfg.friends.length ? cfg.friends : ['*//Eric\\*', 'Dylan'];
    const steps = Array.isArray(cfg.macroSteps) ? cfg.macroSteps : [];
    const delayMs = Math.max(400, Math.min(8000, Number(cfg.stepDelaySeconds || 1.5) * 1000));
    const previewOnly = !!cfg.previewOnly;
    const maxRetries = Math.max(1, Number(cfg.maxStepRetries || 3));

    if (!steps.length) {
      log('WARN', 'No macro steps found; falling back to AI Expected Steps.');
      return runAiExpectedSteps(cfg);
    }

    log('INFO', `🎬 [Macro Mode] Replaying ${steps.length} step(s)...`);
    for (let i = 0; i < steps.length; i++) {
      checkStopped();
      const step = steps[i] || {};
      const idx = i + 1;
      const stype = step.type || 'click';
      const action = step.action || '';
      const label = step.label || action || stype;
      reportStep(idx, steps.length, `Macro: ${label}`);
      log('INFO', `▶ Macro Step ${idx}/${steps.length}: ${label}`);

      if (previewOnly && (action === 'final_send' || label.toLowerCase().includes('final send'))) {
        log('INFO', '🧪 [Preview Mode] Paused before final Send macro step.');
        return { ok: true, previewReady: true };
      }

      if (stype === 'expected_action') {
        if (action === 'open_camera') {
          let ok = false;
          for (let a = 1; a <= maxRetries; a++) {
            const st = detectScreenState();
            if (['CAMERA_READY', 'PHOTO_CAPTURED', 'SEND_TO_DRAWER'].includes(st.state)) { ok = true; break; }
            clickStarterCamera(st);
            refreshWebcamFrame(false);
            const w = await waitForStates(['CAMERA_READY', 'PHOTO_CAPTURED', 'SEND_TO_DRAWER'], Math.max(1200, delayMs));
            if (w.matched) { ok = true; break; }
          }
          if (!ok) return { ok: false, error: `Macro Step ${idx} (open_camera) failed.` };
        } else if (action === 'capture_snap') {
          let ok = false;
          for (let a = 1; a <= maxRetries; a++) {
            let st = detectScreenState();
            if (['PHOTO_CAPTURED', 'SEND_TO_DRAWER'].includes(st.state)) { ok = true; break; }
            if (st.state === 'CLICK_CAMERA_PROMPT') { clickStarterCamera(st); await waitForStates(['CAMERA_READY'], 1500); st = detectScreenState(); }
            clickShutter(st, a >= 2);
            const w = await waitForStates(['PHOTO_CAPTURED', 'SEND_TO_DRAWER'], Math.max(1000, delayMs));
            if (w.matched) { ok = true; break; }
          }
          if (!ok) return { ok: false, error: `Macro Step ${idx} (capture_snap) failed.` };
        } else if (action === 'click_send_to') {
          let ok = false;
          for (let a = 1; a <= maxRetries; a++) {
            const st = detectScreenState();
            if (st.state === 'SEND_TO_DRAWER') { ok = true; break; }
            clickSendTo(st);
            const w = await waitForStates(['SEND_TO_DRAWER'], Math.max(1000, delayMs));
            if (w.matched) { ok = true; break; }
          }
          if (!ok) return { ok: false, error: `Macro Step ${idx} (click_send_to) failed.` };
        } else if (action === 'select_recipients') {
          let ok = false;
          for (let a = 1; a <= maxRetries; a++) {
            await selectFriendsInDrawer(friends, cfg.selectionMethod || 'direct', cfg.shortcutName || 'Streaks');
            const audit = auditAndSanitizeSelections(friends);
            if (audit.validSelected.length > 0) { ok = true; break; }
          }
          if (!ok) return { ok: false, error: `Macro Step ${idx} (select_recipients) failed.` };
        } else if (action === 'final_send') {
          let ok = false;
          for (let a = 1; a <= maxRetries; a++) {
            auditAndSanitizeSelections(friends);
            clickFinalSend(detectScreenState());
            const w = await waitForStates(['CAMERA_READY', 'CLICK_CAMERA_PROMPT', 'HOME_NO_CAMERA', 'CHAT_OPEN'], Math.max(1000, delayMs));
            if (w.matched || w.stateInfo.state !== 'SEND_TO_DRAWER') { ok = true; break; }
          }
          if (!ok) return { ok: false, error: `Macro Step ${idx} (final_send) failed.` };
        }
      } else if (stype === 'click') {
        const lblLower = `${step.label || ''} ${step.text || ''} ${step.selector || ''}`.toLowerCase();
        for (let a = 1; a <= maxRetries; a++) {
          let clicked = false;
          if (step.selector) {
            try {
              const el = document.querySelector(step.selector);
              if (el && isVisible(el)) clicked = simulateClick(el);
            } catch (e) {}
          }
          if (!clicked && (step.text || step.ariaLabel)) {
            const target = String(step.text || step.ariaLabel).trim().toLowerCase();
            const match = getAllButtons().find((b) => {
              const bt = (b.innerText || b.textContent || '').trim().toLowerCase();
              const ba = (b.getAttribute('aria-label') || '').trim().toLowerCase();
              return bt === target || ba === target;
            });
            if (match) clicked = simulateClick(match);
          }
          if (!clicked && step.x && step.y) {
            clicked = simulateClickAt(Number(step.x), Number(step.y));
          }
          await sleep(350);
          const afterSt = detectScreenState().state;
          if (lblLower.includes('shutter') && !['PHOTO_CAPTURED', 'SEND_TO_DRAWER'].includes(afterSt)) {
            if (a < maxRetries) continue;
            return { ok: false, error: `Macro Step ${idx} (${label}) did not reach PHOTO_CAPTURED.` };
          }
          if (lblLower.includes('send to') && afterSt !== 'SEND_TO_DRAWER') {
            if (a < maxRetries) continue;
            return { ok: false, error: `Macro Step ${idx} (${label}) did not open Send-To drawer.` };
          }
          break;
        }
      } else if (stype === 'type' && step.text) {
        const active = document.activeElement;
        if (active && active.tagName === 'INPUT') setInputValue(active, String(step.text));
      } else if (stype === 'key' && step.key) {
        dispatchKey(String(step.key));
      } else if (stype === 'wait') {
        await sleep(Math.min(10000, Math.max(200, Number(step.delay_ms || 1000))));
        continue;
      }

      await sleep(Math.round(delayMs * 0.5));
    }

    log('INFO', '🎉 Macro replay & verification completed!');
    return { ok: true, mode: 'macro' };
  }

  // ── 8. Reset From Scratch + Full Auto-Streak Runner ────────────────────────
  async function resetToScratch() {
    log('INFO', '🔄 [Reset] Cleaning Snapchat Web state to retry from scratch...');
    dispatchKey('Escape');
    await sleep(200);
    dispatchKey('Escape');
    await sleep(200);

    if (typeof window.__snapstreak_reset === 'function') {
      window.__snapstreak_reset();
      await sleep(300);
      refreshWebcamFrame(true);
      return;
    }

    const closeSelectors = [
      'button[aria-label*="Discard" i]',
      'button[aria-label*="Close" i]',
      'button[aria-label*="Cancel" i]',
      'button[aria-label*="Back" i]',
      '[data-testid="close-button"]',
    ];
    for (const sel of closeSelectors) {
      for (const b of document.querySelectorAll(sel)) {
        if (isVisible(b)) simulateClick(b);
      }
    }
    await sleep(500);
    refreshWebcamFrame(true);
  }

  async function runAutoStreak(configJson) {
    if (running) {
      log('WARN', 'Auto-streak is already running.');
      return;
    }
    running = true;
    stopRequested = false;

    let cfg = {};
    try {
      cfg = typeof configJson === 'string' ? JSON.parse(configJson) : (configJson || {});
    } catch (e) {
      cfg = {};
    }

    const mode = cfg.streakMode || 'ai_steps';
    const maxFullRetries = cfg.previewOnly ? 0 : Math.max(0, Number(cfg.maxFullRetries ?? 1));
    const totalRuns = 1 + maxFullRetries;
    let lastRes = { ok: false, error: 'unknown' };

    try {
      for (let runIdx = 1; runIdx <= totalRuns; runIdx++) {
        checkStopped();
        if (runIdx > 1) {
          log('WARN', `🔄 [FROM-SCRATCH RETRY ${runIdx - 1}/${totalRuns - 1}] Auto-streak failed — resetting and retrying from Step 1...`);
          await resetToScratch();
        }

        lastRes = mode === 'macro'
          ? await replayMacro(cfg)
          : await runAiExpectedSteps(cfg);

        if (lastRes && lastRes.ok) {
          if (runIdx > 1) {
            log('INFO', `✅ [FROM-SCRATCH RETRY SUCCEEDED] Auto-streak succeeded on retry #${runIdx - 1}!`);
          }
          reportComplete(true, lastRes);
          return lastRes;
        }

        if (stopRequested || (lastRes && lastRes.loginRequired)) {
          break;
        }
        log('WARN', `⚠️ Auto-streak run ${runIdx}/${totalRuns} failed: ${(lastRes && lastRes.error) || 'unknown error'}`);
      }

      reportComplete(false, lastRes);
      return lastRes;
    } catch (err) {
      const msg = err && err.message ? err.message : String(err);
      if (msg.includes('STOPPED_BY_USER')) {
        log('WARN', '⏹️ Auto-streak stopped by user.');
        lastRes = { ok: false, stopped: true, error: 'stopped' };
      } else {
        log('ERROR', `❌ Auto-streak error: ${msg}`);
        lastRes = { ok: false, error: msg };
      }
      reportComplete(false, lastRes);
      return lastRes;
    } finally {
      running = false;
      reportStep(0, 6, 'Idle');
    }
  }

  // ── 9. Macro Tap Recorder ──────────────────────────────────────────────────
  let recording = false;
  function buildQuickSelector(el) {
    if (!el || !el.tagName) return '';
    if (el.id) return `#${el.id}`;
    const aria = el.getAttribute && el.getAttribute('aria-label');
    if (aria) return `${el.tagName.toLowerCase()}[aria-label="${aria.replace(/"/g, '\\"')}"]`;
    const dt = el.getAttribute && el.getAttribute('data-testid');
    if (dt) return `[data-testid="${dt}"]`;
    return el.tagName.toLowerCase();
  }

  document.addEventListener('click', (evt) => {
    if (!recording) return;
    const target = evt.target && evt.target.closest
      ? (evt.target.closest('button, [role="button"], [role="listitem"], input') || evt.target)
      : evt.target;
    if (!target || isHudNode(target)) return;
    const text = (target.innerText || target.textContent || '').trim().slice(0, 60);
    const ariaLabel = (target.getAttribute && target.getAttribute('aria-label')) || '';
    const selector = buildQuickSelector(target);
    const step = {
      type: 'click',
      x: Math.round(evt.clientX || 0),
      y: Math.round(evt.clientY || 0),
      selector,
      text,
      ariaLabel,
      label: text || ariaLabel || selector || 'Tap',
    };
    const b = bridge();
    if (b && typeof b.onMacroStepRecorded === 'function') {
      try { b.onMacroStepRecorded(JSON.stringify(step)); } catch (e) {}
    }
  }, true);

  window.SnapStreakAndroid = {
    runAutoStreak,
    stop: () => { stopRequested = true; },
    detectScreenState,
    refreshWebcam: () => refreshWebcamFrame(true),
    setMacroRecording: (enabled) => {
      recording = !!enabled;
      log('INFO', recording ? '🔴 Macro recorder ON — tap buttons on Snapchat Web.' : '⏹ Macro recorder stopped.');
    },
    isRunning: () => running,
  };
})();
