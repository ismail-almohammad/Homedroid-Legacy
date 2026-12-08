'use strict';

(function () {
  var MAX_FILES = 32;
  var WEBRTC_MAX_BYTES = 64 * 1024 * 1024;
  var WEBRTC_CHUNK = 64 * 1024;
  var WEBRTC_HIGH_WATER = 1024 * 1024;
  var WEBRTC_LOW_WATER = 256 * 1024;
  var POLL_IDLE_MS = 1800;
  var POLL_FAST_MS = 250;
  var NAME_KEY = 'smarthome_drop_device_name';
  var CAN_WEBRTC = typeof RTCPeerConnection === 'function';

  var selfPeer = null;
  var peers = [];
  var selectedPeerId = null;
  var stagedFiles = [];
  var activeTab = 'files';
  var pollTimer = null;
  var stopped = false;
  var toastTimer = null;

  // Map<transferId, {files: File[], pc?, dc?, xhr?, fallbackTimer?, startedMode?, bytes, speed, startAt, doneLocal?, error?}>
  var outgoingState = new Map();
  // Map<transferId, {pc?, dc?, fallbackTimer?, startedMode?, bytes, speed, startAt, downloads?: [{name, url, size}], dismissed?, doneLocal?, error?, nativeTriggered?: Set}>
  var incomingState = new Map();
  // Incoming text messages retained in browser UI until user dismisses them
  var receivedTexts = [];
  var seenTextIds = new Set();
  var dismissedTransferIds = new Set();

  var lastPeersSig = '';
  var lastIncomingSig = '';
  var lastOutgoingSig = '';

  function byId(id) { return document.getElementById(id); }

  function formatBytes(n) {
    if (!Number.isFinite(n) || n <= 0) return '0 B';
    var units = ['B', 'KB', 'MB', 'GB', 'TB'];
    var i = 0;
    var v = n;
    while (v >= 1024 && i < units.length - 1) { v /= 1024; i++; }
    return (i === 0 ? Math.round(v) : v.toFixed(v >= 100 ? 0 : v >= 10 ? 1 : 2)) + ' ' + units[i];
  }

  function detectDevice() {
    var ua = navigator.userAgent || '';
    var kind = 'browser';
    var label = 'Browser';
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

  function showToast(msg, bad) {
    var el = byId('toast');
    el.textContent = msg;
    el.className = bad ? 'toast bad' : 'toast';
    el.hidden = false;
    clearTimeout(toastTimer);
    toastTimer = setTimeout(function () { el.hidden = true; }, 3200);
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
    ta.style.left = '-9999px';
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
      headers: {
        'Content-Type': 'application/json',
        'X-Homedroid-Request': '1',
      },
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

  function deviceSvg(kind) {
    if (kind === 'phone') {
      return '<svg class="icon-svg" viewBox="0 0 24 24"><rect x="6" y="2" width="12" height="20" rx="2"/><line x1="12" y1="18" x2="12.01" y2="18"/></svg>';
    }
    if (kind === 'tablet') {
      return '<svg class="icon-svg" viewBox="0 0 24 24"><rect x="4" y="3" width="16" height="18" rx="2"/><line x1="12" y1="17" x2="12.01" y2="17"/></svg>';
    }
    return '<svg class="icon-svg" viewBox="0 0 24 24"><rect x="2" y="4" width="20" height="13" rx="2"/><path d="M8 21h8"/><path d="M12 17v4"/></svg>';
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
        function onChange() {
          if (pc.iceGatheringState === 'complete') done();
        }
        function onCand(ev) {
          if (!ev.candidate) { done(); return; }
          if (!fastTimer && ev.candidate.candidate && ev.candidate.candidate.indexOf(' typ host') >= 0) {
            // Once a local LAN host candidate arrives, wait only 250ms for extra NICs instead of 1.5s!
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

  // --- Sender transfer engine (Hybrid WebRTC P2P + 64 KB Zero-RAM Stream Fallback) ---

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
        if (!st.dcOpened && st.startedMode === 'webrtc') {
          switchSenderToStream(t, st);
        }
      }, 2500);

      pc.onconnectionstatechange = function () {
        if ((pc.connectionState === 'failed' || pc.connectionState === 'disconnected') && !st.dcOpened) {
          switchSenderToStream(t, st);
        }
      };

      dc.onopen = function () {
        st.dcOpened = true;
        clearTimeout(st.fallbackTimer);
        st.fallbackTimer = null;
        st.startAt = performance.now();
        sendFilesOverDc(t, st, dc);
      };

      dc.onerror = function () {
        if (!st.dcOpened) switchSenderToStream(t, st);
      };

      pc.createOffer().then(function (offer) {
        return gatherLocalSdp(pc, offer, 1800);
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
    dc.onclose = function () {
      if (ackResolve) ackResolve(false);
    };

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
        }).finally(function () {
          cleanupPeerConn(st);
          renderOutgoing(latestOutgoing);
        });
      }
      var file = st.files[idx];
      var fileIdx = idx++;
      dc.send(JSON.stringify({ t: 'file', i: fileIdx, name: file.name, size: file.size, mime: file.type || 'application/octet-stream' }));
      var offset = 0;
      function sendSlice() {
        if (dc.readyState !== 'open') return Promise.reject(new Error('Verbindung geschlossen'));
        if (offset >= file.size) {
          dc.send(JSON.stringify({ t: 'eof', i: fileIdx }));
          return nextFile();
        }
        return waitDrain().then(function () {
          var end = Math.min(offset + WEBRTC_CHUNK, file.size);
          var slice = file.slice(offset, end);
          return slice.arrayBuffer().then(function (buf) {
            if (dc.readyState !== 'open') throw new Error('Verbindung geschlossen');
            dc.send(buf);
            offset = end;
            sentTotal += buf.byteLength;
            st.bytes = sentTotal;
            var secs = Math.max(0.1, (performance.now() - st.startAt) / 1000);
            st.speed = sentTotal / secs;
            renderOutgoing(latestOutgoing);
            return sendSlice();
          });
        });
      }
      return sendSlice();
    }

    nextFile().catch(function (err) {
      st.error = err.message || 'P2P-Fehler';
      cleanupPeerConn(st);
      renderOutgoing(latestOutgoing);
    });
  }

  function runStreamSender(t, st) {
    st.startAt = performance.now();
    var baseBytes = 0;
    var idx = 0;

    function uploadNext() {
      if (idx >= st.files.length) {
        st.doneLocal = true;
        st.bytes = t.totalBytes;
        st.xhr = null;
        renderOutgoing(latestOutgoing);
        return;
      }
      var file = st.files[idx];
      var fileIdx = idx++;
      var xhr = new XMLHttpRequest();
      st.xhr = xhr;
      xhr.open('PUT', streamUrl(t, fileIdx), true);
      xhr.setRequestHeader('X-Homedroid-Request', '1');
      xhr.setRequestHeader('Content-Type', file.type || 'application/octet-stream');
      xhr.upload.onprogress = function (ev) {
        if (!ev.lengthComputable) return;
        st.bytes = baseBytes + ev.loaded;
        var secs = Math.max(0.1, (performance.now() - st.startAt) / 1000);
        st.speed = st.bytes / secs;
        renderOutgoing(latestOutgoing);
      };
      xhr.onload = function () {
        if (xhr.status >= 200 && xhr.status < 300) {
          baseBytes += file.size;
          st.bytes = baseBytes;
          renderOutgoing(latestOutgoing);
          uploadNext();
        } else {
          var msg = 'Stream-Fehler (' + xhr.status + ')';
          try { var d = JSON.parse(xhr.responseText); if (d.error) msg = d.error; } catch (_) {}
          st.error = msg;
          st.xhr = null;
          renderOutgoing(latestOutgoing);
        }
      };
      xhr.onerror = function () {
        st.error = 'Netzwerkverbindung unterbrochen';
        st.xhr = null;
        renderOutgoing(latestOutgoing);
      };
      xhr.send(file);
    }

    uploadNext();
  }

  // --- Receiver transfer engine (Hybrid WebRTC P2P + 64 KB Zero-RAM Stream Fallback) ---

  function driveIncoming(t) {
    var st = incomingState.get(t.id);
    if (!st) return;
    st.latest = t;
    if (t.state === 'cancelled' || t.state === 'declined') {
      cleanupPeerConn(st);
      return;
    }
    if (t.state !== 'accepted' && t.state !== 'transferring') return;

    if (t.mode === 'stream' && st.startedMode !== 'stream') {
      cleanupPeerConn(st);
      st.startedMode = 'stream';
      runStreamReceiver(t, st);
      return;
    }
    if (t.mode === 'webrtc') {
      if (!st.startedMode) {
        st.startedMode = 'webrtc';
        startWebrtcReceiverTimer(t, st);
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

  function startWebrtcReceiverTimer(t, st) {
    st.fallbackTimer = setTimeout(function () {
      if (!st.dcOpened && st.startedMode === 'webrtc') {
        switchReceiverToStream(t, st);
      }
    }, 3000);
  }

  function acceptWebrtcOffer(t, st, offerSdp) {
    try {
      var pc = new RTCPeerConnection({ iceServers: [] });
      st.pc = pc;
      pc.onconnectionstatechange = function () {
        if ((pc.connectionState === 'failed' || pc.connectionState === 'disconnected') && !st.dcOpened) {
          switchReceiverToStream(t, st);
        }
      };
      pc.ondatachannel = function (ev) {
        var dc = ev.channel;
        dc.binaryType = 'arraybuffer';
        st.dc = dc;
        st.dcOpened = true;
        clearTimeout(st.fallbackTimer);
        st.fallbackTimer = null;
        st.startAt = performance.now();
        st.downloads = [];
        var currentFile = null;
        var parts = [];
        var receivedTotal = 0;

        dc.onmessage = function (m) {
          if (typeof m.data === 'string') {
            var msg;
            try { msg = JSON.parse(m.data); } catch (_) { return; }
            if (msg.t === 'file') {
              currentFile = msg;
              parts = [];
            } else if (msg.t === 'eof' && currentFile) {
              var blob = new Blob(parts, { type: currentFile.mime || 'application/octet-stream' });
              var url = URL.createObjectURL(blob);
              st.downloads.push({ name: currentFile.name, url: url, size: blob.size });
              triggerDownload(url, currentFile.name);
              parts = [];
              currentFile = null;
              renderIncoming(latestIncoming);
            } else if (msg.t === 'done') {
              st.doneLocal = true;
              st.bytes = t.totalBytes;
              try { dc.send(JSON.stringify({ t: 'ack' })); } catch (_) {}
              showToast('Empfangen (Direkt P2P)');
              setTimeout(function () { cleanupPeerConn(st); }, 400);
              renderIncoming(latestIncoming);
            }
          } else if (m.data instanceof ArrayBuffer && currentFile) {
            parts.push(m.data);
            receivedTotal += m.data.byteLength;
            st.bytes = receivedTotal;
            var secs = Math.max(0.1, (performance.now() - st.startAt) / 1000);
            st.speed = receivedTotal / secs;
            renderIncoming(latestIncoming);
          }
        };
      };

      pc.setRemoteDescription({ type: 'offer', sdp: offerSdp }).then(function () {
        return pc.createAnswer();
      }).then(function (answer) {
        return gatherLocalSdp(pc, answer, 1800);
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

    // Large files (> 64 MB): use browser-native download stream so 0 MB JavaScript RAM is consumed!
    var hasLarge = t.files.some(function (f) { return f.size > WEBRTC_MAX_BYTES; });
    if (hasLarge) {
      st.nativeMode = true;
      if (t.files.length === 1 && !st.nativeTriggered.has(0)) {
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
        showToast('Empfangen (LAN-Stream)');
        renderIncoming(latestIncoming);
        return;
      }
      var file = t.files[idx];
      var fileIdx = idx++;
      var url = streamUrl(t, fileIdx);
      fetch(url).then(function (res) {
        if (!res.ok) throw new Error('Stream-Download fehlgeschlagen (' + res.status + ')');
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
              var secs = Math.max(0.1, (performance.now() - st.startAt) / 1000);
              st.speed = st.bytes / secs;
              renderIncoming(latestIncoming);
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

  var latestIncoming = [];
  var latestOutgoing = [];

  function renderPeers() {
    var grid = byId('peerGrid');
    var empty = byId('peerEmpty');
    byId('peerCount').textContent = peers.length + ' online';

    // Auto-select when exactly 1 other device is online so sending takes 2 taps!
    if (selectedPeerId && !peers.some(function (p) { return p.id === selectedPeerId; })) {
      selectedPeerId = null;
    }
    if (!selectedPeerId && peers.length === 1) {
      selectedPeerId = peers[0].id;
    }

    var sig = JSON.stringify(peers) + '|' + (selectedPeerId || '');
    if (sig !== lastPeersSig) {
      lastPeersSig = sig;
      grid.innerHTML = '';
      empty.hidden = peers.length > 0;
      peers.forEach(function (p) {
        var btn = document.createElement('button');
        btn.type = 'button';
        btn.className = 'peer-card' + (p.id === selectedPeerId ? ' selected' : '');
        btn.innerHTML = '<span class="peer-ico" aria-hidden="true">' + deviceSvg(p.kind) + '</span>' +
          '<span class="peer-meta"><div class="peer-title"></div><div class="peer-sub"><span class="dot"></span><span class="peer-ip"></span></div></span>';
        btn.querySelector('.peer-title').textContent = p.name;
        btn.querySelector('.peer-ip').textContent = p.ip || 'Im WLAN';
        btn.onclick = function () {
          selectedPeerId = p.id;
          lastPeersSig = '';
          renderPeers();
          renderSendCard();
        };
        // Drag & drop directly onto a device card!
        btn.addEventListener('dragover', function (e) {
          e.preventDefault();
          btn.classList.add('drag-over');
        });
        btn.addEventListener('dragleave', function () {
          btn.classList.remove('drag-over');
        });
        btn.addEventListener('drop', function (e) {
          e.preventDefault();
          btn.classList.remove('drag-over');
          selectedPeerId = p.id;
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
    var target = peers.filter(function (p) { return p.id === selectedPeerId; })[0];
    card.hidden = !target;
    if (!target) return;
    byId('sendHeading').textContent = 'Senden an: ' + target.name;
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
      chip.className = 'file-chip';
      var nameEl = document.createElement('span');
      nameEl.className = 'file-chip-name';
      nameEl.textContent = f.name;
      var sizeEl = document.createElement('span');
      sizeEl.className = 'file-chip-size';
      sizeEl.textContent = formatBytes(f.size);
      var rm = document.createElement('button');
      rm.type = 'button';
      rm.className = 'btn sm';
      rm.textContent = '×';
      rm.setAttribute('aria-label', 'Entfernen');
      rm.onclick = function () {
        stagedFiles.splice(idx, 1);
        renderStagedFiles();
      };
      chip.appendChild(nameEl);
      chip.appendChild(sizeEl);
      chip.appendChild(rm);
      box.appendChild(chip);
    });
    byId('selectedSummary').textContent = stagedFiles.length
      ? (stagedFiles.length === 1 ? '1 Datei · ' : stagedFiles.length + ' Dateien · ') + formatBytes(total)
      : 'Keine Dateien ausgewählt';
    byId('clearFilesBtn').hidden = stagedFiles.length === 0;
    byId('sendFilesBtn').disabled = stagedFiles.length === 0 || !selectedPeerId;
  }

  function modeBadge(mode) {
    if (mode === 'webrtc') return { cls: 'pill ok', text: 'Direkt P2P (WLAN)' };
    if (mode === 'stream') return { cls: 'pill', text: 'LAN-Stream · 0 MB Disk' };
    return { cls: 'pill', text: 'Wartet…' };
  }

  function renderIncoming(serverList) {
    latestIncoming = serverList || [];
    var card = byId('incomingCard');
    var list = byId('incomingList');

    // Merge active server transfers + locally retained finished transfers (with download links)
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
    var incSigParts = receivedTexts.map(function (m) { return 'T:' + m.id; });
    byIdMap.forEach(function (t) {
      var st = incomingState.get(t.id);
      var bytes = st && st.bytes ? st.bytes : (t.bytesTransferred || 0);
      var pct = t.totalBytes > 0 ? Math.min(100, Math.round((bytes / t.totalBytes) * 100)) : 100;
      incSigParts.push([
        t.id, t.state, t.mode, pct, Math.round(bytes / 65536),
        st && st.doneLocal ? 1 : 0, st && st.error ? st.error : '',
        st && st.nativeMode ? 1 : 0, st && st.downloads ? st.downloads.length : 0,
      ].join(':'));
    });
    var incSig = incSigParts.join('|');
    if (incSig === lastIncomingSig) return;
    lastIncomingSig = incSig;

    card.hidden = totalItems === 0;
    byId('incomingCount').textContent = String(totalItems);
    if (totalItems === 0) {
      list.innerHTML = '';
      return;
    }

    list.innerHTML = '';

    // 1. Incoming text/link messages
    receivedTexts.forEach(function (msg) {
      var item = document.createElement('div');
      item.className = 'xfer-item';
      var head = document.createElement('div');
      head.className = 'xfer-head';
      var title = document.createElement('span');
      title.className = 'xfer-title';
      title.textContent = 'Text von ' + msg.fromName;
      var badge = document.createElement('span');
      badge.className = 'pill ok';
      badge.textContent = 'Text / Link';
      head.appendChild(title);
      head.appendChild(badge);
      item.appendChild(head);

      var body = document.createElement('div');
      body.className = 'text-body';
      body.textContent = msg.text;
      item.appendChild(body);

      var acts = document.createElement('div');
      acts.className = 'row';
      var copyBtn = document.createElement('button');
      copyBtn.type = 'button';
      copyBtn.className = 'btn primary sm';
      copyBtn.textContent = 'Kopieren';
      copyBtn.onclick = function () {
        copyText(msg.text).then(function (ok) {
          showToast(ok ? 'Text kopiert' : 'Kopieren fehlgeschlagen', !ok);
        });
      };
      acts.appendChild(copyBtn);

      var trimmed = msg.text.trim();
      if (/^https?:\/\/\S+$/i.test(trimmed)) {
        var openA = document.createElement('a');
        openA.className = 'btn sm';
        openA.href = trimmed;
        openA.target = '_blank';
        openA.rel = 'noopener noreferrer';
        openA.textContent = 'Link öffnen';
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

    // 2. Incoming file transfers
    byIdMap.forEach(function (t) {
      var st = incomingState.get(t.id);
      var item = document.createElement('div');
      item.className = 'xfer-item' + (t.state === 'pending' ? ' incoming-pending' : '');

      var head = document.createElement('div');
      head.className = 'xfer-head';
      var title = document.createElement('span');
      title.className = 'xfer-title';
      title.textContent = 'Von ' + t.fromName + ' (' + formatBytes(t.totalBytes) + ')';
      var bInfo = (t.state === 'done' || (st && st.doneLocal))
        ? { cls: 'pill ok', text: '✓ Empfangen' }
        : (t.state === 'cancelled' || t.state === 'declined' || (st && st.error))
          ? { cls: 'pill bad', text: (st && st.error) ? st.error : 'Abgebrochen' }
          : (t.state === 'pending')
            ? { cls: 'pill warn', text: 'Eingehende Anfrage' }
            : modeBadge(t.mode);
      var badge = document.createElement('span');
      badge.className = bInfo.cls;
      badge.textContent = bInfo.text;
      head.appendChild(title);
      head.appendChild(badge);
      item.appendChild(head);

      var ul = document.createElement('ul');
      ul.className = 'xfer-files';
      t.files.forEach(function (f) {
        var li = document.createElement('li');
        li.textContent = f.name + ' · ' + formatBytes(f.size);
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
        var pct = t.totalBytes > 0 ? Math.min(100, Math.round((bytes / t.totalBytes) * 100)) : 100;
        var prog = document.createElement('progress');
        prog.max = Math.max(1, t.totalBytes);
        prog.value = bytes;
        item.appendChild(prog);

        var detail = document.createElement('div');
        detail.className = 'muted';
        var speedTxt = (st && st.speed > 0) ? (' · ' + formatBytes(st.speed) + '/s') : '';
        detail.textContent = pct + ' % · ' + formatBytes(bytes) + ' / ' + formatBytes(t.totalBytes) + speedTxt;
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
          if (st && st.downloads) {
            st.downloads.forEach(function (dl) { URL.revokeObjectURL(dl.url); });
          }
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
    var outSig = visible.map(function (t) {
      var st = outgoingState.get(t.id);
      var bytes = st && st.bytes ? st.bytes : (t.bytesTransferred || 0);
      var pct = t.totalBytes > 0 ? Math.min(100, Math.round((bytes / t.totalBytes) * 100)) : 100;
      return [
        t.id, t.state, t.mode, pct, Math.round(bytes / 65536),
        st && st.doneLocal ? 1 : 0, st && st.error ? st.error : '',
      ].join(':');
    }).join('|');
    if (outSig === lastOutgoingSig) return;
    lastOutgoingSig = outSig;

    card.hidden = visible.length === 0;
    if (visible.length === 0) {
      list.innerHTML = '';
      return;
    }

    list.innerHTML = '';
    visible.forEach(function (t) {
      var st = outgoingState.get(t.id);
      var item = document.createElement('div');
      item.className = 'xfer-item';

      var head = document.createElement('div');
      head.className = 'xfer-head';
      var title = document.createElement('span');
      title.className = 'xfer-title';
      title.textContent = 'An ' + t.toName + ' · ' + (t.files.length === 1 ? t.files[0].name : (t.files.length + ' Dateien')) + ' (' + formatBytes(t.totalBytes) + ')';

      var bInfo;
      if (t.state === 'done' || (st && st.doneLocal)) bInfo = { cls: 'pill ok', text: '✓ Übertragen' };
      else if (t.state === 'declined') bInfo = { cls: 'pill warn', text: 'Abgelehnt' };
      else if (t.state === 'cancelled' || (st && st.error)) bInfo = { cls: 'pill bad', text: (st && st.error) ? st.error : 'Abgebrochen' };
      else if (t.state === 'pending') bInfo = { cls: 'pill warn', text: 'Warte auf Annahme…' };
      else bInfo = modeBadge(t.mode);

      var badge = document.createElement('span');
      badge.className = bInfo.cls;
      badge.textContent = bInfo.text;
      head.appendChild(title);
      head.appendChild(badge);
      item.appendChild(head);

      if ((t.state === 'accepted' || t.state === 'transferring') && !(st && st.doneLocal) && !(st && st.error)) {
        var bytes = st && st.bytes ? st.bytes : (t.bytesTransferred || 0);
        var pct = t.totalBytes > 0 ? Math.min(100, Math.round((bytes / t.totalBytes) * 100)) : 100;
        var prog = document.createElement('progress');
        prog.max = Math.max(1, t.totalBytes);
        prog.value = bytes;
        item.appendChild(prog);

        var detail = document.createElement('div');
        detail.className = 'muted';
        var speedTxt = (st && st.speed > 0) ? (' · ' + formatBytes(st.speed) + '/s') : '';
        detail.textContent = pct + ' % · ' + formatBytes(bytes) + ' / ' + formatBytes(t.totalBytes) + speedTxt;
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
    if (!selfPeer) return;
    api('respond', {
      peer: selfPeer.peer,
      token: selfPeer.token,
      id: t.id,
      accept: true,
      canWebrtc: CAN_WEBRTC,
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
    api('respond', {
      peer: selfPeer.peer,
      token: selfPeer.token,
      id: t.id,
      accept: false,
      canWebrtc: false,
    }).then(function () {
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
    if (!selfPeer || !selectedPeerId || !stagedFiles.length) return;
    var filesCopy = stagedFiles.slice();
    var meta = filesCopy.map(function (f) {
      return { name: f.name, size: f.size, mime: f.type || 'application/octet-stream' };
    });
    byId('sendFilesBtn').disabled = true;
    api('offer', {
      peer: selfPeer.peer,
      token: selfPeer.token,
      to: selectedPeerId,
      files: meta,
      canWebrtc: CAN_WEBRTC,
    }).then(function (res) {
      var t = res.transfer;
      outgoingState.set(t.id, { files: filesCopy, latest: t, bytes: 0, speed: 0 });
      stagedFiles = [];
      byId('fileInput').value = '';
      renderStagedFiles();
      latestOutgoing = latestOutgoing.concat([t]);
      renderOutgoing(latestOutgoing);
      schedulePoll(POLL_FAST_MS);
      showToast('Anfrage gesendet — warte auf Annahme');
    }).catch(function (err) {
      showToast(err.message || 'Senden fehlgeschlagen', true);
      renderStagedFiles();
    });
  }

  function sendTextMessage() {
    if (!selfPeer || !selectedPeerId) return;
    var ta = byId('textInput');
    var txt = ta.value;
    if (!txt.trim()) {
      showToast('Bitte zuerst einen Text eingeben', true);
      return;
    }
    byId('sendTextBtn').disabled = true;
    api('text', {
      peer: selfPeer.peer,
      token: selfPeer.token,
      to: selectedPeerId,
      text: txt,
    }).then(function () {
      ta.value = '';
      showToast('Text gesendet');
    }).catch(function (err) {
      showToast(err.message || 'Senden fehlgeschlagen', true);
    }).finally(function () {
      byId('sendTextBtn').disabled = false;
    });
  }

  function setTab(tab) {
    activeTab = tab;
    var isFiles = tab === 'files';
    byId('tabFiles').className = isFiles ? 'active' : '';
    byId('tabText').className = isFiles ? '' : 'active';
    byId('tabFiles').setAttribute('aria-selected', String(isFiles));
    byId('tabText').setAttribute('aria-selected', String(!isFiles));
    byId('filesPane').hidden = !isFiles;
    byId('textPane').hidden = isFiles;
  }

  // --- Polling loop (zero held threads on server, pauses when tab hidden) ---

  function setOnlineUi(online, label) {
    byId('statusDot').className = online ? 'dot' : 'dot off';
    var badge = byId('statusBadge');
    badge.className = online ? 'pill ok' : 'pill warn';
    badge.textContent = label || (online ? 'Im WLAN sichtbar' : 'Verbinde neu…');
  }

  function schedulePoll(ms) {
    clearTimeout(pollTimer);
    if (stopped || document.hidden) return;
    pollTimer = setTimeout(tick, ms);
  }

  function tick() {
    if (stopped || document.hidden) return;
    var p = selfPeer
      ? Promise.resolve(selfPeer)
      : api('join', detectDevice()).then(function (joined) {
          selfPeer = joined;
          byId('selfName').textContent = joined.name;
          return joined;
        });

    p.then(function () {
      return api('poll', { peer: selfPeer.peer, token: selfPeer.token });
    }).then(function (data) {
      setOnlineUi(true, 'Im WLAN sichtbar');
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

      var fastNeeded = inc.some(function (t) { return t.state === 'pending' || t.state === 'accepted' || t.state === 'transferring'; }) ||
        out.some(function (t) { return t.state === 'pending' || t.state === 'accepted' || t.state === 'transferring'; });
      schedulePoll(fastNeeded ? POLL_FAST_MS : POLL_IDLE_MS);
    }).catch(function (err) {
      if (err && err.status === 404) {
        selfPeer = null;
        schedulePoll(500);
        return;
      }
      if (err && err.status === 403) {
        setOnlineUi(false, 'Nur im lokalen WLAN');
        showToast(err.message || 'Nur im lokalen WLAN verfügbar', true);
        return;
      }
      setOnlineUi(false, 'Verbinde neu…');
      schedulePoll(3000);
    });
  }

  // --- Wire up events ---

  function init() {
    var proto = location.protocol === 'https:' ? 'https:' : 'http:';
    var rawHost = location.hostname || '192.168.0.250';
    var host = rawHost.indexOf(':') >= 0 && rawHost.charAt(0) !== '[' ? '[' + rawHost + ']' : rawHost;
    byId('cloudNavLink').href = proto + '//' + host + ':8085/';
    var shareUrl = location.origin + '/drop/';
    byId('shareUrlBox').textContent = shareUrl;

    function doCopyUrl() {
      copyText(shareUrl).then(function (ok) {
        showToast(ok ? 'Adresse kopiert: ' + shareUrl : 'Kopieren fehlgeschlagen', !ok);
      });
    }
    byId('copyUrlBtn').onclick = doCopyUrl;
    byId('emptyCopyBtn').onclick = doCopyUrl;

    byId('renameBtn').onclick = function () {
      byId('renameInput').value = selfPeer ? selfPeer.name : detectDevice().name;
      byId('renameForm').hidden = false;
      byId('renameInput').focus();
      byId('renameInput').select();
    };
    byId('renameCancel').onclick = function () {
      byId('renameForm').hidden = true;
    };
    byId('renameForm').onsubmit = function (e) {
      e.preventDefault();
      var next = byId('renameInput').value.trim();
      if (!next) return;
      try { localStorage.setItem(NAME_KEY, next); } catch (_) {}
      byId('renameForm').hidden = true;
      if (!selfPeer) {
        byId('selfName').textContent = next;
        return;
      }
      api('rename', { peer: selfPeer.peer, token: selfPeer.token, name: next }).then(function (res) {
        selfPeer.name = res.name;
        byId('selfName').textContent = res.name;
        showToast('Gerätename gespeichert');
      }).catch(function (err) {
        showToast(err.message || 'Umbenennen fehlgeschlagen', true);
      });
    };

    byId('tabFiles').onclick = function () { setTab('files'); };
    byId('tabText').onclick = function () { setTab('text'); };

    var dz = byId('dropzone');
    var fi = byId('fileInput');
    dz.onclick = function () { fi.click(); };
    dz.onkeydown = function (e) {
      if (e.key === 'Enter' || e.key === ' ') { e.preventDefault(); fi.click(); }
    };
    fi.onchange = function () {
      addStagedFiles(fi.files);
      fi.value = '';
    };
    dz.addEventListener('dragover', function (e) { e.preventDefault(); dz.classList.add('drag-over'); });
    dz.addEventListener('dragleave', function () { dz.classList.remove('drag-over'); });
    dz.addEventListener('drop', function (e) {
      e.preventDefault();
      dz.classList.remove('drag-over');
      addStagedFiles(e.dataTransfer && e.dataTransfer.files);
    });

    byId('clearFilesBtn').onclick = function () {
      stagedFiles = [];
      renderStagedFiles();
    };
    byId('sendFilesBtn').onclick = sendStagedFiles;
    byId('sendTextBtn').onclick = sendTextMessage;

    document.addEventListener('visibilitychange', function () {
      if (document.hidden) clearTimeout(pollTimer);
      else if (!stopped) tick();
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

  if (document.readyState === 'loading') {
    document.addEventListener('DOMContentLoaded', init);
  } else {
    init();
  }
})();
