(function () {
  'use strict';

  var term = new Terminal({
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

  var fit = new FitAddon.FitAddon();
  term.loadAddon(fit);
  term.open(document.getElementById('t'));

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

  // Called from Kotlin: terminal output (base64 of raw bytes).
  window.kaliWrite = function (b64) {
    term.write(fromB64(b64));
  };

  var lastCols = 0, lastRows = 0;

  function doFit() {
    try {
      fit.fit();
    } catch (e) {
      return;
    }
    if ((term.cols !== lastCols || term.rows !== lastRows) && window.kali) {
      lastCols = term.cols;
      lastRows = term.rows;
      window.kali.resize(term.cols, term.rows);
    }
  }

  term.onData(function (data) {
    var bytes = new TextEncoder().encode(data);
    if (window.kali) window.kali.send(toB64(bytes));
  });

  window.addEventListener('resize', function () {
    setTimeout(doFit, 60);
  });

  // Give the WebView a moment to lay out before the first fit.
  setTimeout(function () {
    doFit();
    term.focus();
    if (window.kali) window.kali.ready();
  }, 80);
})();
