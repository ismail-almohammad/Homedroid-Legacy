'use strict';

(function () {
  var MAX_FILES = 32;
  var WEBRTC_MAX_BYTES = 64 * 1024 * 1024;
  var WEBRTC_CHUNK = 64 * 1024;
  var WEBRTC_HIGH_WATER = 1024 * 1024;
  var WEBRTC_LOW_WATER = 256 * 1024;
  var POLL_IDLE_MS = 1800;
  var POLL_FAST_MS = 250;
  var POLL_BG_MS = 15000;
  var RENDER_THROTTLE_MS = 150;
  var NAME_KEY = 'smarthome_drop_device_name';
  var CAN_WEBRTC = typeof RTCPeerConnection === 'function';

  var selfPeer = null;
  var peers = [];
  var selectedPeerIds = new Set();
  var stagedFiles = [];
  var pollTimer = null;
  var stopped = false;
  var toastTimer = null;

  var outgoingState = new Map();
  var incomingState = new Map();
  var receivedTexts = [];
  var seenTextIds = new Set();
  var dismissedTransferIds = new Set();
  var latestIncoming = [];
  var latestOutgoing = [];
  var lastPeersSig = '';
  var lastIncomingSig = '';
  var lastOutgoingSig = '';
  var lastProgressPaint = 0;

  function byId(id) { return document.getElementById(id); }

  function formatBytes(n) {
    if (!Number.isFinite(n) || n <= 0) return '0 B';
    var u = ['B', 'KB', 'MB', 'GB', 'TB'];
    var i = 0;
    var v = n;
    while (v >= 1024 && i < u.length - 1) { v /= 1024; i++; }
    return (i === 0 ? Math.round(v) : v.toFixed(v >= 100 ? 0 : v >= 10 ? 1 : 2)) + ' ' + u[i];
  }

  function formatEta(remainBytes, bps) {
    if (!bps || bps < 1024 || remainBytes <= 0) return '';
    var s = Math.ceil(remainBytes / bps);
    if (s < 60) return s + ' s';
    var m = Math.floor(s / 60);
    var rem = s % 60;
    return m + ':' + (rem < 10 ? '0' + rem : rem) + ' min';
  }

  function detectDevice() {
    var ua = navigator.userAgent || '';
    var kind = 'browser';
    var label = 'Gerät';
    if (/iPad/i.test(ua) || (/Macintosh/i.test(ua) && navigator.maxTouchPoints > 1)) {
      kind = 'tablet'; label = 'iPad';
    } else if (/iPhone/i.test(ua)) {
      kind = 'phone'; label = 'iPhone';
    } else if (/Android/i.test(ua)) {
      if (/Mobile/i.test(ua)) { kind = 'phone'; label = 'Android-Handy'; }
      else { kind = 'tablet'; label = 'Android-Tablet'; }
    } else if (/Windows/i.test(ua)) {
      kind = 'computer'; label = 'Windows-PC';
    } else if (/Macintosh/i.test(ua)) {
      kind = 'computer'; label = 'Mac';
    } else if (/Linux|CrOS/i.test(ua)) {
      kind = 'computer'; label = 'Linux-PC';
    }
    var saved = '';
    try { saved = (localStorage.getItem(NAME_KEY) || '').trim(); } catch (_) {}
    return { kind: kind, name: saved || label };
  }

  function readBlobBuffer(blob) {
    if (typeof blob.arrayBuffer === 'function') return blob.arrayBuffer();
    return new Promise(function (resolve, reject) {
      var fr = new FileReader();
      fr.onload = function () { resolve(fr.result); };
      fr.onerror = function () { reject(fr.error || new Error('Datei konnte nicht gelesen werden')); };
      fr.readAsArrayBuffer(blob);
    });
  }

  function showToast(msg, bad) {
    var el = byId('toast');
    el.textContent = msg;
    el.className = bad ? 'toast bad' : 'toast';
    el.hidden = false;
    clearTimeout(toastTimer);
    toastTimer = setTimeout(function () { el.hidden = true; }, 3000);
  }

  function copyText(str) {
    if (navigator.clipboard && typeof navigator.clipboard.writeText === 'function' && window.isSecureContext) {
      return navigator.clipboard.writeText(str).then(function () { return true; }).catch(function () { return fallbackCopy(str); });
    }
    return Promise.resolve(fallbackCopy(str));
  }

  function fallbackCopy(str) {
    var ta = document.createElement('textarea');
    ta.value = str;
    ta.setAttribute('readonly', '');
    ta.style.position = 'fixed';
    ta.style.top = '-9999px';
    document.body.appendChild(ta);
    ta.select();
    ta.setSelectionRange(0, str.length);
    var ok = false;
    try { ok = document.execCommand('copy'); } catch (_) { ok = false; }
    document.body.removeChild(ta);
    return ok;
  }

  function api(action, body, opts) {
    var init = {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-Homedroid-Request': '1' },
      body: JSON.stringify(body || {}),
    };
    if (opts && opts.keepalive) init.keepalive = true;
    return fetch('/api/drop/' + action, init).then(function (res) {
      return res.json().catch(function () { return {}; }).then(function (data) {
        if (!res.ok) {
          var err = new Error(data.error || ('HTTP ' + res.status));
          err.status = res.status;
          throw err;
        }
        return data;
      });
    });
  }

  function ensureJoined() {
    if (selfPeer) return Promise.resolve(selfPeer);
    return api('join', detectDevice()).then(function (joined) {
      selfPeer = joined;
      byId('selfName').textContent = joined.name;
      return joined;
    });
  }

  function authedApi(action, buildBody) {
    return ensureJoined().then(function (me) {
      return api(action, buildBody(me)).catch(function (err) {
        if (err && err.status === 404 && String(err.message || '').indexOf('abgelaufen') >= 0) {
          selfPeer = null;
          return ensureJoined().then(function (fresh) {
            return api(action, buildBody(fresh));
          });
        }
        throw err;
      });
    });
  }

  function deviceSvg(kind) {
    if (kind === 'phone') return '<svg class="ic" viewBox="0 0 24 24"><rect x="6" y="2" width="12" height="20" rx="2"/><line x1="12" y1="18" x2="12.01" y2="18"/></svg>';
    if (kind === 'tablet') return '<svg class="ic" viewBox="0 0 24 24"><rect x="4" y="3" width="16" height="18" rx="2"/><line x1="12" y1="17" x2="12.01" y2="17"/></svg>';
    return '<svg class="ic" viewBox="0 0 24 24"><rect x="2" y="4" width="20" height="13" rx="2"/><path d="M8 21h8"/><path d="M12 17v4"/></svg>';
  }

  function sanitizeHostOnlySdp(sdp) {
    return sdp.split(/\r?\n/).filter(function (line) {
      if (line.indexOf('a=candidate:') === 0) {
        var parts = line.split(' ');
        return parts[6] === 'typ' && parts[7] === 'host';
      }
      return true;
    }).join('\r\n');
  }

  function gatherLocalSdp(pc, desc, maxMs) {
    return pc.setLocalDescription(desc).then(function () {
      if (pc.iceGatheringState === 'complete') return sanitizeHostOnlySdp(pc.localDescription.sdp);
      return new Promise(function (resolve) {
        var finished = false;
        var fastTimer = null;
        function done() {
          if (finished) return;
          finished = true;
          clearTimeout(timer);
          clearTimeout(fastTimer);
          pc.removeEventListener('icegatheringstatechange', onChange);
          pc.removeEventListener('icecandidate', onCand);
          resolve(sanitizeHostOnlySdp(pc.localDescription.sdp));
        }
        function onChange() { if (pc.iceGatheringState === 'complete') done(); }
        function onCand(ev) {
          if (!ev.candidate) { done(); return; }
          if (!fastTimer && ev.candidate.candidate && ev.candidate.candidate.indexOf(' typ host') >= 0) {
            fastTimer = setTimeout(done, 250);
          }
        }
        var timer = setTimeout(done, maxMs || 1500);
        pc.addEventListener('icegatheringstatechange', onChange);
        pc.addEventListener('icecandidate', onCand);
      });
    });
  }

  function triggerDownload(url, name) {
    var a = document.createElement('a');
    a.href = url;
    if (name) a.download = name;
    a.rel = 'noopener';
    a.style.display = 'none';
    document.body.appendChild(a);
    a.click();
    setTimeout(function () { document.body.removeChild(a); }, 1000);
  }

  function streamUrl(t, idx) {
    return '/api/drop/stream?id=' + encodeURIComponent(t.id) +
      '&idx=' + encodeURIComponent(String(idx)) +
      '&secret=' + encodeURIComponent(t.secret);
  }

  function cleanupPeerConn(st) {
    if (!st) return;
    if (st.fallbackTimer) { clearTimeout(st.fallbackTimer); st.fallbackTimer = null; }
    if (st.dc) { try { st.dc.close(); } catch (_) {} st.dc = null; }
    if (st.pc) { try { st.pc.close(); } catch (_) {} st.pc = null; }
  }

  function updateSmoothedSpeed(st, totalBytesNow) {
    var nowMs = performance.now();
    if (!st.lastSampleAt) {
      st.lastSampleAt = st.startAt || nowMs;
      st.lastSampleBytes = 0;
    }
    var dt = (nowMs - st.lastSampleAt) / 1000;
    if (dt >= 0.35) {
      var inst = Math.max(0, totalBytesNow - st.lastSampleBytes) / dt;
      st.speed = st.speed ? (st.speed * 0.65 + inst * 0.35) : inst;
      st.lastSampleAt = nowMs;
      st.lastSampleBytes = totalBytesNow;
    } else if (!st.speed) {
      var elapsed = Math.max(0.1, (nowMs - (st.startAt || nowMs)) / 1000);
      st.speed = totalBytesNow / elapsed;
    }
  }

  function paintProgressThrottled(isOutgoing) {
    var nowMs = performance.now();
    if (nowMs - lastProgressPaint < RENDER_THROTTLE_MS) return;
    lastProgressPaint = nowMs;
    if (isOutgoing) renderOutgoing(latestOutgoing);
    else renderIncoming(latestIncoming);
  }

  // --- Sender engine ---

  function driveOutgoing(t) {
    var st = outgoingState.get(t.id);
    if (!st) return;
    st.latest = t;
    if (t.state === 'declined' || t.state === 'cancelled' || t.state === 'done') {
      cleanupPeerConn(st);
      if (st.xhr && t.state !== 'done') { try { st.xhr.abort(); } catch (_) {} st.xhr = null; }
      return;
    }
    if (t.state !== 'accepted' && t.state !== 'transferring') return;

    if (t.mode === 'stream' && st.startedMode !== 'stream') {
      cleanupPeerConn(st);
      st.startedMode = 'stream';
      runStreamSender(t, st);
      return;
    }
    if (t.mode === 'webrtc') {
      if (!st.startedMode) {
        st.startedMode = 'webrtc';
        runWebrtcSender(t, st);
      } else if (st.startedMode === 'webrtc' && st.pc && t.remoteSdp && !st.remoteApplied) {
        st.remoteApplied = true;
        st.pc.setRemoteDescription({ type: 'answer', sdp: t.remoteSdp }).catch(function () {
          switchSenderToStream(t, st);
        });
      }
    }
  }

  function switchSenderToStream(t, st) {
    if (st.startedMode === 'stream' || st.doneLocal) return;
    cleanupPeerConn(st);
    api('fallback', { peer: selfPeer.peer, token: selfPeer.token, id: t.id }).then(function (res) {
      if (res.transfer) driveOutgoing(res.transfer);
    }).catch(function () {
      st.startedMode = 'stream';
      runStreamSender(t, st);
    });
  }

  function runWebrtcSender(t, st) {
    try {
      var pc = new RTCPeerConnection({ iceServers: [] });
      st.pc = pc;
      var dc = pc.createDataChannel('smarthome-drop', { ordered: true });
      dc.binaryType = 'arraybuffer';
      dc.bufferedAmountLowThreshold = WEBRTC_LOW_WATER;
      st.dc = dc;

      st.fallbackTimer = setTimeout(function () {
        if (!st.dcOpened && st.startedMode === 'webrtc') switchSenderToStream(t, st);
      }, 2500);

      function checkFail() {
        var s1 = pc.connectionState;
        var s2 = pc.iceConnectionState;
        if ((s1 === 'failed' || s1 === 'disconnected' || s2 === 'failed' || s2 === 'disconnected') && !st.dcOpened) {
          switchSenderToStream(t, st);
        }
      }
      pc.onconnectionstatechange = checkFail;
      pc.oniceconnectionstatechange = checkFail;

      dc.onopen = function () {
        st.dcOpened = true;
        clearTimeout(st.fallbackTimer);
        st.fallbackTimer = null;
        st.startAt = performance.now();
        sendFilesOverDc(t, st, dc);
      };
      dc.onerror = function () { if (!st.dcOpened) switchSenderToStream(t, st); };

      pc.createOffer().then(function (offer) {
        return gatherLocalSdp(pc, offer, 1500);
      }).then(function (sdp) {
        if (st.startedMode !== 'webrtc') return;
        return api('signal', { peer: selfPeer.peer, token: selfPeer.token, id: t.id, type: 'offer', sdp: sdp });
      }).catch(function () {
        switchSenderToStream(t, st);
      });
    } catch (_) {
      switchSenderToStream(t, st);
    }
  }

  function sendFilesOverDc(t, st, dc) {
    var ackResolve;
    var ackPromise = new Promise(function (resolve) { ackResolve = resolve; });
    dc.onmessage = function (ev) {
      if (typeof ev.data === 'string') {
        try {
          var m = JSON.parse(ev.data);
          if (m.t === 'ack' && ackResolve) ackResolve(true);
        } catch (_) {}
      }
    };
    dc.onclose = function () { if (ackResolve) ackResolve(false); };

    function waitDrain() {
      if (dc.bufferedAmount <= WEBRTC_HIGH_WATER) return Promise.resolve();
      return new Promise(function (resolve) {
        function onLow() {
          dc.removeEventListener('bufferedamountlow', onLow);
          clearTimeout(fb);
          resolve();
        }
        dc.addEventListener('bufferedamountlow', onLow);
        var fb = setTimeout(function () {
          dc.removeEventListener('bufferedamountlow', onLow);
          resolve();
        }, 120);
      });
    }

    var idx = 0;
    var sentTotal = 0;

    function nextFile() {
      if (idx >= st.files.length) {
        dc.send(JSON.stringify({ t: 'done' }));
        return ackPromise.then(function (ok) {
          if (ok) {
            st.doneLocal = true;
            st.bytes = t.totalBytes;
            return api('complete', { peer: selfPeer.peer, token: selfPeer.token, id: t.id }).catch(function () {});
          }
        }).then(function () {
          cleanupPeerConn(st);
          renderOutgoing(latestOutgoing);
        }, function () {
          cleanupPeerConn(st);
          renderOutgoing(latestOutgoing);
        });
      }
      var file = st.files[idx];
      var fileIdx = idx++;
      dc.send(JSON.stringify({ t: 'file', i: fileIdx, name: file.name, size: file.size, mime: file.type || 'application/octet-stream' }));
      var offset = 0;
      function sendSlice() {
        if (dc.readyState !== 'open') return Promise.reject(new Error('Verbindung getrennt'));
        if (offset >= file.size) {
          dc.send(JSON.stringify({ t: 'eof', i: fileIdx }));
          return nextFile();
        }
        return waitDrain().then(function () {
          var end = Math.min(offset + WEBRTC_CHUNK, file.size);
          return readBlobBuffer(file.slice(offset, end)).then(function (buf) {
            if (dc.readyState !== 'open') throw new Error('Verbindung getrennt');
            dc.send(buf);
            offset = end;
            sentTotal += buf.byteLength;
            st.bytes = sentTotal;
            updateSmoothedSpeed(st, sentTotal);
            paintProgressThrottled(true);
            return sendSlice();
          });
        });
      }
      return sendSlice();
    }

    nextFile().catch(function (err) {
      st.error = err.message || 'Übertragung unterbrochen';
      cleanupPeerConn(st);
      renderOutgoing(latestOutgoing);
    });
  }

  function runStreamSender(t, st) {
    st.startAt = performance.now();
    var baseBytes = 0;
    var idx = 0;

    function uploadFileAt(fileIdx, attempt) {
      var file = st.files[fileIdx];
      var xhr = new XMLHttpRequest();
      st.xhr = xhr;
      xhr.open('PUT', streamUrl(t, fileIdx), true);
      xhr.setRequestHeader('X-Homedroid-Request', '1');
      xhr.setRequestHeader('Content-Type', file.type || 'application/octet-stream');
      xhr.upload.onprogress = function (ev) {
        if (!ev.lengthComputable) return;
        st.bytes = baseBytes + ev.loaded;
        updateSmoothedSpeed(st, st.bytes);
        paintProgressThrottled(true);
      };
      xhr.onload = function () {
        if (xhr.status >= 200 && xhr.status < 300) {
          baseBytes += file.size;
          st.bytes = baseBytes;
          renderOutgoing(latestOutgoing);
          idx++;
          if (idx < st.files.length) uploadFileAt(idx, 0);
          else {
            st.doneLocal = true;
            st.xhr = null;
            renderOutgoing(latestOutgoing);
          }
        } else if (xhr.status === 408 && attempt < 1 && st.latest && st.latest.state !== 'cancelled') {
          // Retry once if recipient needed a moment to confirm a large mobile download
          setTimeout(function () { uploadFileAt(fileIdx, attempt + 1); }, 800);
        } else {
          var msg = 'Übertragung fehlgeschlagen (' + xhr.status + ')';
          try { var d = JSON.parse(xhr.responseText); if (d.error) msg = d.error; } catch (_) {}
          st.error = msg;
          st.xhr = null;
          renderOutgoing(latestOutgoing);
        }
      };
      xhr.onerror = function () {
        st.error = 'Verbindung unterbrochen';
        st.xhr = null;
        renderOutgoing(latestOutgoing);
      };
      xhr.send(file);
    }

    if (st.files.length) uploadFileAt(0, 0);
  }

  // --- Receiver engine ---

  function driveIncoming(t) {
    var st = incomingState.get(t.id);
    if (!st) return;
    st.latest = t;
    if (t.state === 'cancelled' || t.state === 'declined') {
      cleanupPeerConn(st);
      return;
    }
    if (t.state !== 'accepted' && t.state !== 'transferring') return;

    if (t.mode === 'stream') {
      if (st.startedMode !== 'stream') {
        cleanupPeerConn(st);
        st.startedMode = 'stream';
        runStreamReceiver(t, st);
      } else if (st.nativeMode && st.nativeTriggered) {
        var nextIdx = t.completedFiles || 0;
        if (nextIdx < t.files.length && !st.nativeTriggered.has(nextIdx)) {
          st.nativeTriggered.add(nextIdx);
          triggerDownload(streamUrl(t, nextIdx), t.files[nextIdx].name);
        }
      }
      return;
    }
    if (t.mode === 'webrtc') {
      if (!st.startedMode) {
        st.startedMode = 'webrtc';
        st.fallbackTimer = setTimeout(function () {
          if (!st.dcOpened && st.startedMode === 'webrtc') switchReceiverToStream(t, st);
        }, 3000);
      }
      if (st.startedMode === 'webrtc' && t.remoteSdp && !st.remoteApplied) {
        st.remoteApplied = true;
        acceptWebrtcOffer(t, st, t.remoteSdp);
      }
    }
  }

  function switchReceiverToStream(t, st) {
    if (st.startedMode === 'stream' || st.doneLocal) return;
    cleanupPeerConn(st);
    api('fallback', { peer: selfPeer.peer, token: selfPeer.token, id: t.id }).then(function (res) {
      if (res.transfer) driveIncoming(res.transfer);
    }).catch(function () {
      st.startedMode = 'stream';
      runStreamReceiver(t, st);
    });
  }

  function acceptWebrtcOffer(t, st, offerSdp) {
    try {
      var pc = new RTCPeerConnection({ iceServers: [] });
      st.pc = pc;
      function checkFail() {
        var s1 = pc.connectionState;
        var s2 = pc.iceConnectionState;
        if ((s1 === 'failed' || s1 === 'disconnected' || s2 === 'failed' || s2 === 'disconnected') && !st.dcOpened) {
          switchReceiverToStream(t, st);
        }
      }
      pc.onconnectionstatechange = checkFail;
      pc.oniceconnectionstatechange = checkFail;

      pc.ondatachannel = function (ev) {
        var dc = ev.channel;
        dc.binaryType = 'arraybuffer';
        st.dc = dc;
        st.dcOpened = true;
        clearTimeout(st.fallbackTimer);
        st.fallbackTimer = null;
        st.startAt = performance.now();
        st.downloads = [];
        var cur = null;
        var parts = [];
        var recTotal = 0;

        dc.onmessage = function (m) {
          if (typeof m.data === 'string') {
            var msg;
            try { msg = JSON.parse(m.data); } catch (_) { return; }
            if (msg.t === 'file') {
              cur = msg;
              parts = [];
            } else if (msg.t === 'eof' && cur) {
              var blob = new Blob(parts, { type: cur.mime || 'application/octet-stream' });
              var url = URL.createObjectURL(blob);
              st.downloads.push({ name: cur.name, url: url, size: blob.size });
              triggerDownload(url, cur.name);
              parts = [];
              cur = null;
              renderIncoming(latestIncoming);
            } else if (msg.t === 'done') {
              st.doneLocal = true;
              st.bytes = t.totalBytes;
              try { dc.send(JSON.stringify({ t: 'ack' })); } catch (_) {}
              showToast('Dateien empfangen');
              setTimeout(function () { cleanupPeerConn(st); }, 400);
              renderIncoming(latestIncoming);
            }
          } else if (m.data instanceof ArrayBuffer && cur) {
            parts.push(m.data);
            recTotal += m.data.byteLength;
            st.bytes = recTotal;
            updateSmoothedSpeed(st, recTotal);
            paintProgressThrottled(false);
          }
        };
      };

      pc.setRemoteDescription({ type: 'offer', sdp: offerSdp }).then(function () {
        return pc.createAnswer();
      }).then(function (answer) {
        return gatherLocalSdp(pc, answer, 1500);
      }).then(function (sdp) {
        if (st.startedMode !== 'webrtc') return;
        return api('signal', { peer: selfPeer.peer, token: selfPeer.token, id: t.id, type: 'answer', sdp: sdp });
      }).catch(function () {
        switchReceiverToStream(t, st);
      });
    } catch (_) {
      switchReceiverToStream(t, st);
    }
  }

  function runStreamReceiver(t, st) {
    st.startAt = performance.now();
    st.downloads = st.downloads || [];
    st.nativeTriggered = st.nativeTriggered || new Set();
    var idx = 0;
    var baseBytes = 0;

    if (t.files.some(function (f) { return f.size > WEBRTC_MAX_BYTES; })) {
      st.nativeMode = true;
      if (!st.nativeTriggered.has(0)) {
        st.nativeTriggered.add(0);
        triggerDownload(streamUrl(t, 0), t.files[0].name);
      }
      renderIncoming(latestIncoming);
      return;
    }

    function downloadNext() {
      if (idx >= t.files.length) {
        st.doneLocal = true;
        st.bytes = t.totalBytes;
        showToast('Dateien empfangen');
        renderIncoming(latestIncoming);
        return;
      }
      var file = t.files[idx];
      var fileIdx = idx++;
      fetch(streamUrl(t, fileIdx)).then(function (res) {
        if (!res.ok) throw new Error('Download fehlgeschlagen (' + res.status + ')');
        if (res.body && typeof res.body.getReader === 'function') {
          var reader = res.body.getReader();
          var chunks = [];
          var fileRead = 0;
          function pump() {
            return reader.read().then(function (step) {
              if (step.done) return new Blob(chunks, { type: file.mime || 'application/octet-stream' });
              chunks.push(step.value);
              fileRead += step.value.byteLength;
              st.bytes = baseBytes + fileRead;
              updateSmoothedSpeed(st, st.bytes);
              paintProgressThrottled(false);
              return pump();
            });
          }
          return pump();
        }
        return res.blob();
      }).then(function (blob) {
        baseBytes += file.size;
        st.bytes = baseBytes;
        var objUrl = URL.createObjectURL(blob);
        st.downloads.push({ name: file.name, url: objUrl, size: blob.size });
        triggerDownload(objUrl, file.name);
        renderIncoming(latestIncoming);
        downloadNext();
      }).catch(function (err) {
        st.error = err.message || 'Download abgebrochen';
        renderIncoming(latestIncoming);
      });
    }
    downloadNext();
  }

  // --- UI rendering ---

  function selectedPeers() {
    return peers.filter(function (p) { return selectedPeerIds.has(p.id); });
  }

  function renderPeers() {
    var grid = byId('peerGrid');
    var empty = byId('peerEmpty');
    var allBtn = byId('selectAllBtn');
    byId('peerCount').textContent = peers.length === 1 ? '1 Gerät' : (peers.length + ' Geräte');

    var validIds = new Set(peers.map(function (p) { return p.id; }));
    selectedPeerIds.forEach(function (id) { if (!validIds.has(id)) selectedPeerIds.delete(id); });
    if (peers.length === 1) selectedPeerIds.add(peers[0].id);

    allBtn.hidden = peers.length < 2;
    if (peers.length >= 2) {
      allBtn.textContent = selectedPeerIds.size === peers.length ? 'Auswahl aufheben' : 'Alle auswählen';
    }

    var sig = JSON.stringify(peers) + '|' + Array.from(selectedPeerIds).sort().join(',');
    if (sig !== lastPeersSig) {
      lastPeersSig = sig;
      grid.innerHTML = '';
      empty.hidden = peers.length > 0;
      peers.forEach(function (p) {
        var sel = selectedPeerIds.has(p.id);
        var btn = document.createElement('button');
        btn.type = 'button';
        btn.className = 'peer' + (sel ? ' sel' : '');
        btn.setAttribute('aria-pressed', String(sel));
        btn.innerHTML = '<span class="pico" aria-hidden="true">' + deviceSvg(p.kind) + '</span>' +
          '<span class="pmeta"><div class="pname"></div><div class="psub"></div></span>' +
          '<span class="pchk" aria-hidden="true">' + (sel ? '✓' : '') + '</span>';
        btn.querySelector('.pname').textContent = p.name;
        btn.querySelector('.psub').textContent = p.ip || 'Lokal';
        btn.onclick = function () {
          if (selectedPeerIds.has(p.id)) {
            if (peers.length > 1) selectedPeerIds.delete(p.id);
          } else {
            selectedPeerIds.add(p.id);
          }
          lastPeersSig = '';
          renderPeers();
          renderSendCard();
        };
        btn.addEventListener('dragover', function (e) { e.preventDefault(); btn.classList.add('over'); });
        btn.addEventListener('dragleave', function () { btn.classList.remove('over'); });
        btn.addEventListener('drop', function (e) {
          e.preventDefault();
          btn.classList.remove('over');
          selectedPeerIds.clear();
          selectedPeerIds.add(p.id);
          lastPeersSig = '';
          addStagedFiles(e.dataTransfer && e.dataTransfer.files);
          renderPeers();
          renderSendCard();
        });
        grid.appendChild(btn);
      });
    }
    renderSendCard();
  }

  function renderSendCard() {
    var card = byId('sendCard');
    var targets = selectedPeers();
    card.hidden = targets.length === 0;
    if (targets.length === 0) return;
    byId('sendHeading').textContent = targets.length === 1
      ? ('Senden an ' + targets[0].name)
      : ('Senden an ' + targets.length + ' Geräte');
    renderStagedFiles();
  }

  function addStagedFiles(fileList) {
    if (!fileList || !fileList.length) return;
    for (var i = 0; i < fileList.length; i++) {
      if (stagedFiles.length >= MAX_FILES) {
        showToast('Maximal ' + MAX_FILES + ' Dateien gleichzeitig', true);
        break;
      }
      stagedFiles.push(fileList[i]);
    }
    setTab('files');
    renderStagedFiles();
  }

  function renderStagedFiles() {
    var box = byId('selectedFiles');
    box.innerHTML = '';
    var total = 0;
    stagedFiles.forEach(function (f, idx) {
      total += f.size;
      var chip = document.createElement('div');
      chip.className = 'chip';
      var nameEl = document.createElement('span');
      nameEl.className = 'cname';
      nameEl.textContent = f.name;
      var sizeEl = document.createElement('span');
      sizeEl.className = 'csize';
      sizeEl.textContent = formatBytes(f.size);
      var rm = document.createElement('button');
      rm.type = 'button';
      rm.className = 'btn sm';
      rm.textContent = '×';
      rm.setAttribute('aria-label', 'Entfernen');
      rm.onclick = function () { stagedFiles.splice(idx, 1); renderStagedFiles(); };
      chip.appendChild(nameEl);
      chip.appendChild(sizeEl);
      chip.appendChild(rm);
      box.appendChild(chip);
    });
    byId('selectedSummary').textContent = stagedFiles.length
      ? (stagedFiles.length === 1 ? '1 Datei, ' : stagedFiles.length + ' Dateien, ') + formatBytes(total)
      : 'Keine Dateien gewählt';
    byId('clearFilesBtn').hidden = stagedFiles.length === 0;
    byId('sendFilesBtn').disabled = stagedFiles.length === 0 || selectedPeerIds.size === 0;
  }

  function modeLabel(mode) {
    if (mode === 'webrtc') return { cls: 'xstate ok', text: 'Direktverbindung' };
    if (mode === 'stream') return { cls: 'xstate', text: 'Übertragung läuft' };
    return { cls: 'xstate', text: 'Wird vorbereitet…' };
  }

  function progressLine(bytes, total, speed) {
    var pct = total > 0 ? Math.min(100, Math.round((bytes / total) * 100)) : 100;
    var parts = [pct + ' %', formatBytes(bytes) + ' von ' + formatBytes(total)];
    if (speed > 0) {
      parts.push(formatBytes(speed) + '/s');
      var eta = formatEta(total - bytes, speed);
      if (eta) parts.push('noch ' + eta);
    }
    return parts.join(', ');
  }

  function renderIncoming(serverList) {
    latestIncoming = serverList || [];
    var card = byId('incomingCard');
    var list = byId('incomingList');

    var byIdMap = new Map();
    latestIncoming.forEach(function (t) {
      if (!dismissedTransferIds.has(t.id)) byIdMap.set(t.id, t);
    });
    incomingState.forEach(function (st, id) {
      if (!byIdMap.has(id) && !dismissedTransferIds.has(id) && st.latest && (st.doneLocal || (st.downloads && st.downloads.length))) {
        byIdMap.set(id, st.latest);
      }
    });

    var totalItems = byIdMap.size + receivedTexts.length;
    var sigParts = receivedTexts.map(function (m) { return 'T:' + m.id; });
    byIdMap.forEach(function (t) {
      var st = incomingState.get(t.id);
      var bytes = st && st.bytes ? st.bytes : (t.bytesTransferred || 0);
      var pct = t.totalBytes > 0 ? Math.min(100, Math.round((bytes / t.totalBytes) * 100)) : 100;
      sigParts.push([t.id, t.state, t.mode, pct, Math.round(bytes / 65536), t.completedFiles || 0, st && st.doneLocal ? 1 : 0, st && st.error ? st.error : '', st && st.nativeMode ? 1 : 0, st && st.downloads ? st.downloads.length : 0].join(':'));
    });
    var sig = sigParts.join('|');
    if (sig === lastIncomingSig) return;
    lastIncomingSig = sig;

    card.hidden = totalItems === 0;
    byId('incomingCount').textContent = totalItems ? String(totalItems) : '';
    if (totalItems === 0) { list.innerHTML = ''; return; }
    list.innerHTML = '';

    receivedTexts.forEach(function (msg) {
      var item = document.createElement('div');
      item.className = 'xitem';
      var head = document.createElement('div');
      head.className = 'xhead';
      var title = document.createElement('span');
      title.className = 'xtitle';
      title.textContent = 'Text von ' + msg.fromName;
      head.appendChild(title);
      item.appendChild(head);

      var body = document.createElement('div');
      body.className = 'tbody';
      body.textContent = msg.text;
      item.appendChild(body);

      var acts = document.createElement('div');
      acts.className = 'row';
      var copyBtn = document.createElement('button');
      copyBtn.type = 'button';
      copyBtn.className = 'btn primary sm';
      copyBtn.textContent = 'Kopieren';
      copyBtn.onclick = function () {
        copyText(msg.text).then(function (ok) { showToast(ok ? 'Text kopiert' : 'Kopieren fehlgeschlagen', !ok); });
      };
      acts.appendChild(copyBtn);
      var trimmed = msg.text.trim();
      if (/^https?:\/\/\S+$/i.test(trimmed)) {
        var openA = document.createElement('a');
        openA.className = 'btn sm';
        openA.href = trimmed;
        openA.target = '_blank';
        openA.rel = 'noopener noreferrer';
        openA.textContent = 'Öffnen';
        acts.appendChild(openA);
      }
      var closeBtn = document.createElement('button');
      closeBtn.type = 'button';
      closeBtn.className = 'btn sm';
      closeBtn.textContent = 'Schließen';
      closeBtn.onclick = function () {
        receivedTexts = receivedTexts.filter(function (x) { return x.id !== msg.id; });
        renderIncoming(latestIncoming);
      };
      acts.appendChild(closeBtn);
      item.appendChild(acts);
      list.appendChild(item);
    });

    byIdMap.forEach(function (t) {
      var st = incomingState.get(t.id);
      var item = document.createElement('div');
      item.className = 'xitem' + (t.state === 'pending' ? ' pend' : '');

      var head = document.createElement('div');
      head.className = 'xhead';
      var title = document.createElement('span');
      title.className = 'xtitle';
      title.textContent = 'Von ' + t.fromName + ' (' + formatBytes(t.totalBytes) + ')';
      var bInfo = (t.state === 'done' || (st && st.doneLocal))
        ? { cls: 'xstate ok', text: 'Empfangen' }
        : (t.state === 'cancelled' || t.state === 'declined' || (st && st.error))
          ? { cls: 'xstate bad', text: (st && st.error) ? st.error : 'Abgebrochen' }
          : (t.state === 'pending')
            ? { cls: 'xstate warn', text: 'Anfrage' }
            : modeLabel(t.mode);
      var stEl = document.createElement('span');
      stEl.className = bInfo.cls;
      stEl.textContent = bInfo.text;
      head.appendChild(title);
      head.appendChild(stEl);
      item.appendChild(head);

      var ul = document.createElement('ul');
      ul.className = 'xfiles';
      t.files.forEach(function (f) {
        var li = document.createElement('li');
        li.textContent = f.name + ' (' + formatBytes(f.size) + ')';
        ul.appendChild(li);
      });
      item.appendChild(ul);

      if (t.state === 'pending') {
        var row = document.createElement('div');
        row.className = 'row';
        var acc = document.createElement('button');
        acc.type = 'button';
        acc.className = 'btn ok';
        acc.textContent = 'Annehmen';
        acc.onclick = function () { acceptTransfer(t); };
        var dec = document.createElement('button');
        dec.type = 'button';
        dec.className = 'btn danger';
        dec.textContent = 'Ablehnen';
        dec.onclick = function () { declineTransfer(t); };
        row.appendChild(acc);
        row.appendChild(dec);
        item.appendChild(row);
      } else if ((t.state === 'accepted' || t.state === 'transferring') && !(st && st.doneLocal) && !(st && st.error)) {
        var bytes = st && st.bytes ? st.bytes : (t.bytesTransferred || 0);
        var prog = document.createElement('progress');
        prog.max = Math.max(1, t.totalBytes);
        prog.value = bytes;
        item.appendChild(prog);

        var detail = document.createElement('div');
        detail.className = 'muted';
        detail.textContent = progressLine(bytes, t.totalBytes, st ? st.speed : 0);
        item.appendChild(detail);

        var actions = document.createElement('div');
        actions.className = 'row';
        actions.style.marginTop = '8px';
        if (st && st.nativeMode) {
          t.files.forEach(function (f, i) {
            var a = document.createElement('a');
            a.className = 'btn primary sm';
            a.href = streamUrl(t, i);
            a.download = f.name;
            a.textContent = 'Speichern: ' + f.name;
            actions.appendChild(a);
          });
        }
        var cancelBtn = document.createElement('button');
        cancelBtn.type = 'button';
        cancelBtn.className = 'btn danger sm';
        cancelBtn.textContent = 'Abbrechen';
        cancelBtn.onclick = function () { cancelTransfer(t.id); };
        actions.appendChild(cancelBtn);
        item.appendChild(actions);
      } else {
        var doneRow = document.createElement('div');
        doneRow.className = 'row';
        if (st && st.downloads && st.downloads.length) {
          st.downloads.forEach(function (dl) {
            var a = document.createElement('a');
            a.className = 'btn primary sm';
            a.href = dl.url;
            a.download = dl.name;
            a.textContent = 'Speichern: ' + dl.name;
            doneRow.appendChild(a);
          });
        }
        var rm = document.createElement('button');
        rm.type = 'button';
        rm.className = 'btn sm';
        rm.textContent = 'Entfernen';
        rm.onclick = function () {
          dismissedTransferIds.add(t.id);
          if (st && st.downloads) st.downloads.forEach(function (dl) { URL.revokeObjectURL(dl.url); });
          incomingState.delete(t.id);
          renderIncoming(latestIncoming);
        };
        doneRow.appendChild(rm);
        item.appendChild(doneRow);
      }
      list.appendChild(item);
    });
  }

  function renderOutgoing(serverList) {
    latestOutgoing = serverList || [];
    var card = byId('outgoingCard');
    var list = byId('outgoingList');
    var visible = latestOutgoing.filter(function (t) { return !dismissedTransferIds.has(t.id); });
    var sig = visible.map(function (t) {
      var st = outgoingState.get(t.id);
      var bytes = st && st.bytes ? st.bytes : (t.bytesTransferred || 0);
      var pct = t.totalBytes > 0 ? Math.min(100, Math.round((bytes / t.totalBytes) * 100)) : 100;
      return [t.id, t.state, t.mode, pct, Math.round(bytes / 65536), st && st.doneLocal ? 1 : 0, st && st.error ? st.error : ''].join(':');
    }).join('|');
    if (sig === lastOutgoingSig) return;
    lastOutgoingSig = sig;

    card.hidden = visible.length === 0;
    if (visible.length === 0) { list.innerHTML = ''; return; }
    list.innerHTML = '';

    visible.forEach(function (t) {
      var st = outgoingState.get(t.id);
      var item = document.createElement('div');
      item.className = 'xitem';
      var head = document.createElement('div');
      head.className = 'xhead';
      var title = document.createElement('span');
      title.className = 'xtitle';
      title.textContent = 'An ' + t.toName + ': ' + (t.files.length === 1 ? t.files[0].name : (t.files.length + ' Dateien')) + ' (' + formatBytes(t.totalBytes) + ')';

      var bInfo;
      if (t.state === 'done' || (st && st.doneLocal)) bInfo = { cls: 'xstate ok', text: 'Übertragen' };
      else if (t.state === 'declined') bInfo = { cls: 'xstate warn', text: 'Abgelehnt' };
      else if (t.state === 'cancelled' || (st && st.error)) bInfo = { cls: 'xstate bad', text: (st && st.error) ? st.error : 'Abgebrochen' };
      else if (t.state === 'pending') bInfo = { cls: 'xstate warn', text: 'Warte auf Annahme…' };
      else bInfo = modeLabel(t.mode);

      var stEl = document.createElement('span');
      stEl.className = bInfo.cls;
      stEl.textContent = bInfo.text;
      head.appendChild(title);
      head.appendChild(stEl);
      item.appendChild(head);

      if ((t.state === 'accepted' || t.state === 'transferring') && !(st && st.doneLocal) && !(st && st.error)) {
        var bytes = st && st.bytes ? st.bytes : (t.bytesTransferred || 0);
        var prog = document.createElement('progress');
        prog.max = Math.max(1, t.totalBytes);
        prog.value = bytes;
        item.appendChild(prog);

        var detail = document.createElement('div');
        detail.className = 'muted';
        detail.textContent = progressLine(bytes, t.totalBytes, st ? st.speed : 0);
        item.appendChild(detail);
      }

      var row = document.createElement('div');
      row.className = 'row';
      row.style.marginTop = '8px';
      if (t.state === 'pending' || t.state === 'accepted' || t.state === 'transferring') {
        var cancelBtn = document.createElement('button');
        cancelBtn.type = 'button';
        cancelBtn.className = 'btn danger sm';
        cancelBtn.textContent = 'Abbrechen';
        cancelBtn.onclick = function () { cancelTransfer(t.id); };
        row.appendChild(cancelBtn);
      } else {
        var rm = document.createElement('button');
        rm.type = 'button';
        rm.className = 'btn sm';
        rm.textContent = 'Entfernen';
        rm.onclick = function () {
          dismissedTransferIds.add(t.id);
          outgoingState.delete(t.id);
          renderOutgoing(latestOutgoing);
        };
        row.appendChild(rm);
      }
      item.appendChild(row);
      list.appendChild(item);
    });
  }

  // --- User actions ---

  function acceptTransfer(t) {
    authedApi('respond', function (me) {
      return { peer: me.peer, token: me.token, id: t.id, accept: true, canWebrtc: CAN_WEBRTC };
    }).then(function (res) {
      var updated = res.transfer;
      var st = { latest: updated, bytes: 0, speed: 0 };
      incomingState.set(updated.id, st);
      driveIncoming(updated);
      renderIncoming(latestIncoming.map(function (x) { return x.id === updated.id ? updated : x; }));
      schedulePoll(POLL_FAST_MS);
    }).catch(function (err) {
      showToast(err.message || 'Annehmen fehlgeschlagen', true);
    });
  }

  function declineTransfer(t) {
    if (!selfPeer) return;
    api('respond', { peer: selfPeer.peer, token: selfPeer.token, id: t.id, accept: false, canWebrtc: false }).then(function () {
      dismissedTransferIds.add(t.id);
      renderIncoming(latestIncoming);
    }).catch(function (err) {
      showToast(err.message || 'Fehler', true);
    });
  }

  function cancelTransfer(id) {
    if (!selfPeer) return;
    var outSt = outgoingState.get(id);
    if (outSt) {
      cleanupPeerConn(outSt);
      if (outSt.xhr) { try { outSt.xhr.abort(); } catch (_) {} outSt.xhr = null; }
    }
    var inSt = incomingState.get(id);
    if (inSt) cleanupPeerConn(inSt);
    api('cancel', { peer: selfPeer.peer, token: selfPeer.token, id: id }).catch(function () {});
  }

  function sendStagedFiles() {
    var targets = selectedPeers();
    if (!targets.length || !stagedFiles.length) return;
    var filesCopy = stagedFiles.slice();
    var meta = filesCopy.map(function (f) {
      return { name: f.name, size: f.size, mime: f.type || 'application/octet-stream' };
    });
    byId('sendFilesBtn').disabled = true;

    Promise.all(targets.map(function (target) {
      return authedApi('offer', function (me) {
        return { peer: me.peer, token: me.token, to: target.id, files: meta, canWebrtc: CAN_WEBRTC };
      }).then(function (res) {
        var t = res.transfer;
        outgoingState.set(t.id, { files: filesCopy, latest: t, bytes: 0, speed: 0 });
        return t;
      });
    })).then(function (created) {
      stagedFiles = [];
      byId('fileInput').value = '';
      renderStagedFiles();
      latestOutgoing = latestOutgoing.concat(created);
      renderOutgoing(latestOutgoing);
      schedulePoll(POLL_FAST_MS);
      showToast(created.length > 1 ? ('An ' + created.length + ' Geräte gesendet') : 'Anfrage gesendet');
    }).catch(function (err) {
      showToast(err.message || 'Senden fehlgeschlagen', true);
      renderStagedFiles();
    });
  }

  function sendTextMessage() {
    var targets = selectedPeers();
    if (!targets.length) return;
    var ta = byId('textInput');
    var txt = ta.value;
    if (!txt.trim()) { showToast('Bitte zuerst einen Text eingeben', true); return; }
    byId('sendTextBtn').disabled = true;

    Promise.all(targets.map(function (target) {
      return authedApi('text', function (me) {
        return { peer: me.peer, token: me.token, to: target.id, text: txt };
      });
    })).then(function () {
      ta.value = '';
      showToast(targets.length > 1 ? ('Text an ' + targets.length + ' Geräte gesendet') : 'Text gesendet');
      byId('sendTextBtn').disabled = false;
    }).catch(function (err) {
      showToast(err.message || 'Senden fehlgeschlagen', true);
      byId('sendTextBtn').disabled = false;
    });
  }

  function setTab(tab) {
    var isFiles = tab === 'files';
    byId('tabFiles').className = isFiles ? 'active' : '';
    byId('tabText').className = isFiles ? '' : 'active';
    byId('tabFiles').setAttribute('aria-selected', String(isFiles));
    byId('tabText').setAttribute('aria-selected', String(!isFiles));
    byId('filesPane').hidden = !isFiles;
    byId('textPane').hidden = isFiles;
  }

  function setOnlineUi(online, label) {
    byId('statusDot').className = online ? 'dot' : 'dot off';
    byId('statusText').textContent = label || (online ? 'Online' : 'Verbinde neu…');
  }

  function schedulePoll(ms) {
    clearTimeout(pollTimer);
    if (stopped) return;
    pollTimer = setTimeout(tick, document.hidden ? POLL_BG_MS : ms);
  }

  function tick() {
    if (stopped) return;
    ensureJoined().then(function (me) {
      return api('poll', { peer: me.peer, token: me.token });
    }).then(function (data) {
      setOnlineUi(true, 'Online');
      peers = data.peers || [];
      renderPeers();

      if (data.texts && data.texts.length) {
        data.texts.forEach(function (m) {
          if (!seenTextIds.has(m.id)) {
            seenTextIds.add(m.id);
            receivedTexts.unshift(m);
            showToast('Neuer Text von ' + m.fromName);
          }
        });
      }

      var inc = data.incoming || [];
      inc.forEach(driveIncoming);
      renderIncoming(inc);

      var out = data.outgoing || [];
      out.forEach(driveOutgoing);
      renderOutgoing(out);

      var fast = inc.some(function (t) { return t.state === 'pending' || t.state === 'accepted' || t.state === 'transferring'; }) ||
        out.some(function (t) { return t.state === 'pending' || t.state === 'accepted' || t.state === 'transferring'; });
      schedulePoll(fast ? POLL_FAST_MS : POLL_IDLE_MS);
    }).catch(function (err) {
      if (err && err.status === 404) {
        selfPeer = null;
        schedulePoll(500);
        return;
      }
      if (err && err.status === 403) {
        setOnlineUi(false, 'Nur lokal erreichbar');
        showToast(err.message || 'Nur im lokalen Netzwerk erreichbar', true);
        return;
      }
      setOnlineUi(false, 'Verbinde neu…');
      schedulePoll(3000);
    });
  }

  function init() {
    var proto = location.protocol === 'https:' ? 'https:' : 'http:';
    var rawHost = location.hostname || '192.168.0.250';
    var host = rawHost.indexOf(':') >= 0 && rawHost.charAt(0) !== '[' ? '[' + rawHost + ']' : rawHost;
    byId('cloudNavLink').href = proto + '//' + host + ':8085/';

    byId('renameBtn').onclick = function () {
      byId('renameInput').value = selfPeer ? selfPeer.name : detectDevice().name;
      byId('renameForm').hidden = false;
      byId('renameInput').focus();
      byId('renameInput').select();
    };
    byId('renameCancel').onclick = function () { byId('renameForm').hidden = true; };
    byId('renameForm').onsubmit = function (e) {
      e.preventDefault();
      var next = byId('renameInput').value.trim();
      if (!next) return;
      try { localStorage.setItem(NAME_KEY, next); } catch (_) {}
      byId('renameForm').hidden = true;
      if (!selfPeer) { byId('selfName').textContent = next; return; }
      authedApi('rename', function (me) { return { peer: me.peer, token: me.token, name: next }; }).then(function (res) {
        selfPeer.name = res.name;
        byId('selfName').textContent = res.name;
        showToast('Name gespeichert');
      }).catch(function (err) {
        showToast(err.message || 'Umbenennen fehlgeschlagen', true);
      });
    };

    byId('selectAllBtn').onclick = function () {
      if (selectedPeerIds.size === peers.length) selectedPeerIds.clear();
      else peers.forEach(function (p) { selectedPeerIds.add(p.id); });
      lastPeersSig = '';
      renderPeers();
    };

    byId('tabFiles').onclick = function () { setTab('files'); };
    byId('tabText').onclick = function () { setTab('text'); };

    var dz = byId('dropzone');
    var fi = byId('fileInput');
    dz.onclick = function () { fi.click(); };
    dz.onkeydown = function (e) { if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); fi.click(); } };
    fi.onchange = function () { addStagedFiles(fi.files); fi.value = ''; };
    dz.addEventListener('dragover', function (e) { e.preventDefault(); dz.classList.add('over'); });
    dz.addEventListener('dragleave', function () { dz.classList.remove('over'); });
    dz.addEventListener('drop', function (e) {
      e.preventDefault();
      dz.classList.remove('over');
      addStagedFiles(e.dataTransfer && e.dataTransfer.files);
    });

    byId('clearFilesBtn').onclick = function () { stagedFiles = []; renderStagedFiles(); };
    byId('sendFilesBtn').onclick = sendStagedFiles;
    byId('sendTextBtn').onclick = sendTextMessage;

    document.addEventListener('visibilitychange', function () {
      if (stopped) return;
      if (document.hidden) schedulePoll(POLL_BG_MS);
      else tick();
    });

    window.addEventListener('pagehide', function () {
      stopped = true;
      clearTimeout(pollTimer);
      outgoingState.forEach(function (st) {
        cleanupPeerConn(st);
        if (st.xhr) { try { st.xhr.abort(); } catch (_) {} }
      });
      incomingState.forEach(cleanupPeerConn);
      if (selfPeer) {
        api('leave', { peer: selfPeer.peer, token: selfPeer.token }, { keepalive: true }).catch(function () {});
      }
    });

    tick();
  }

  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', init);
  else init();
})();
