(function () {
  'use strict';

  var L = function (level, msg) {
    if (window.__kaliLog) window.__kaliLog(level, msg);
  };
  var rootEl = document.getElementById('t');
  var bootEl = document.getElementById('boot');
  var term = null, fit = null;
  var lastCols = 0, lastRows = 0, writes = 0, writeBytes = 0, sends = 0, fits = 0;
  var ready = false;

  function fail(stage, e) {
    var detail = e && (e.stack || e.message) ? (e.stack || e.message) : String(e);
    var msg = stage + ': ' + detail;
    if (window.__kaliFail) window.__kaliFail(msg);
    else L('E', msg);
  }

  try {
    L('I', 'term.js start: Terminal=' + typeof Terminal + ' FitAddon=' + typeof FitAddon +
      ' kali=' + (typeof window.kali) + ' dpr=' + window.devicePixelRatio +
      ' container=' + (rootEl ? rootEl.clientWidth + 'x' + rootEl.clientHeight : 'missing') +
      ' ua=' + navigator.userAgent);

    if (typeof Terminal !== 'function') throw new Error('xterm.js did not expose global Terminal');
    if (typeof window.FitAddon !== 'object' || !window.FitAddon || typeof window.FitAddon.FitAddon !== 'function') {
      throw new Error('addon-fit did not expose FitAddon.FitAddon');
    }
    if (!rootEl) throw new Error('#t container missing');

    term = new Terminal({
      cursorBlink: true,
      fontSize: 14,
      fontFamily: 'monospace',
      scrollback: 2000,
      theme: {
        background: '#0b0f14',
        foreground: '#e6edf3',
        cursor: '#3ba55c',
        selectionBackground: '#2c4a6e'
      }
    });
    fit = new window.FitAddon.FitAddon();
    term.loadAddon(fit);
    term.open(rootEl);
    if (bootEl) bootEl.style.display = 'none';
    L('I', 'term.open ok: cols=' + term.cols + ' rows=' + term.rows +
      ' container=' + rootEl.clientWidth + 'x' + rootEl.clientHeight);
  } catch (e) {
    fail('init', e);
    if (bootEl) bootEl.style.display = 'none';
    return;
  }

  function toB64(bytes) {
    var s = '';
    for (var i = 0; i < bytes.length; i++) s += String.fromCharCode(bytes[i]);
    return btoa(s);
  }

  function fromB64(b64) {
    var bin = atob(b64);
    var out = new Uint8Array(bin.length);
    for (var i = 0; i < bin.length; i++) out[i] = bin.charCodeAt(i);
    return out;
  }

  // Called from Kotlin: terminal output (base64 of raw pty bytes).
  window.kaliWrite = function (b64) {
    try {
      var bytes = fromB64(b64);
      if (writes === 0) L('I', 'first pty output reached xterm: ' + bytes.length + ' bytes');
      writes++;
      writeBytes += bytes.length;
      term.write(bytes);
    } catch (e) {
      L('E', 'kaliWrite: ' + (e && e.stack ? e.stack : e));
    }
  };

  // Called from Kotlin on touch to give the terminal keyboard focus.
  window.kaliFocus = function () {
    try {
      term.focus();
      var a = document.activeElement;
      return a ? (a.tagName + (a.className ? '.' + String(a.className).split(' ')[0] : '')) : 'none';
    } catch (e) {
      return 'err:' + e;
    }
  };

  window.__kaliState = function () {
    return 'ready=' + ready + ' writes=' + writes + '/' + writeBytes + 'B sends=' + sends +
      ' cols=' + term.cols + ' rows=' + term.rows + ' container=' + rootEl.clientWidth + 'x' + rootEl.clientHeight +
      ' active=' + (document.activeElement ? document.activeElement.tagName : 'none');
  };

  function doFit(reason) {
    try {
      fit.fit();
    } catch (e) {
      L('E', 'fit(' + reason + '): ' + (e && e.stack ? e.stack : e));
      return;
    }
    fits++;
    if ((term.cols !== lastCols || term.rows !== lastRows) && window.kali) {
      lastCols = term.cols;
      lastRows = term.rows;
      L('I', 'fit(' + reason + ') #' + fits + ': cols=' + term.cols + ' rows=' + term.rows +
        ' container=' + rootEl.clientWidth + 'x' + rootEl.clientHeight);
      window.kali.resize(term.cols, term.rows);
    }
  }

  term.onData(function (data) {
    sends++;
    if (sends <= 3) L('I', 'onData#' + sends + ': ' + JSON.stringify(data));
    var bytes = new TextEncoder().encode(data);
    if (window.kali) window.kali.send(toB64(bytes));
  });

  // Touch gives the terminal focus (WebView needs a user gesture for the IME).
  rootEl.addEventListener('touchstart', function () {
    try { term.focus(); } catch (e) {}
  }, { passive: true });
  rootEl.addEventListener('mousedown', function () {
    try { term.focus(); } catch (e) {}
  });

  window.addEventListener('resize', function () {
    setTimeout(function () { doFit('resize'); }, 80);
  });
  window.addEventListener('orientationchange', function () {
    setTimeout(function () { doFit('orientation'); }, 200);
  });
  if (window.visualViewport) {
    window.visualViewport.addEventListener('resize', function () {
      setTimeout(function () { doFit('visualViewport'); }, 80);
    });
  }
  if (typeof ResizeObserver === 'function') {
    var ro = new ResizeObserver(function () {
      setTimeout(function () { doFit('observer'); }, 60);
    });
    ro.observe(rootEl);
  }

  // The session must not start before the terminal has a real size: starting
  // with rows=1 is what produced a "black" screen on the first device test.
  var bootTries = 0;
  function bootWhenSized() {
    var w = rootEl.clientWidth, h = rootEl.clientHeight;
    if (h < 40 || w < 40) {
      bootTries++;
      if (bootTries === 1 || bootTries % 20 === 0) {
        L('I', 'waiting for layout: container=' + w + 'x' + h + ' try=' + bootTries);
      }
      if (bootTries > 120) {
        fail('boot', new Error('container never got a usable size (last ' + w + 'x' + h + ')'));
        return;
      }
      setTimeout(bootWhenSized, 50);
      return;
    }
    try {
      doFit('initial');
      term.focus();
      if (term.rows < 3) {
        // Extremely short viewport: wait for the IME/animation to settle.
        if (bootTries < 120) {
          bootTries++;
          setTimeout(bootWhenSized, 50);
          return;
        }
      }
      ready = true;
      var a = document.activeElement;
      L('I', 'boot done: cols=' + term.cols + ' rows=' + term.rows +
        ' container=' + w + 'x' + h +
        ' kali=' + (typeof window.kali) + ' active=' + (a ? a.tagName : 'none'));
      if (window.kali && window.kali.ready) window.kali.ready();
      else fail('boot', new Error('window.kali bridge is missing'));
    } catch (e) {
      fail('boot', e);
    }
  }

  // Give the WebView a moment to lay out before the first fit.
  setTimeout(bootWhenSized, 100);
})();
