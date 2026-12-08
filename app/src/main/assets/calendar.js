'use strict';

(function () {
  var MONTHS = ['Januar', 'Februar', 'März', 'April', 'Mai', 'Juni', 'Juli', 'August', 'September', 'Oktober', 'November', 'Dezember'];
  var WEEKDAYS = ['Sonntag', 'Montag', 'Dienstag', 'Mittwoch', 'Donnerstag', 'Freitag', 'Samstag'];
  var CAT_LABELS = { allgemein: 'Allgemein', familie: 'Familie', arbeit: 'Arbeit', wichtig: 'Wichtig', geburtstag: 'Geburtstag' };
  var REP_LABELS = { none: '', weekly: 'Wöchentlich', monthly: 'Monatlich', yearly: 'Jährlich' };
  var AUTHOR_KEY = 'homedroid_cal_author';
  var SYNC_MS = 30000;

  var now = new Date();
  var viewYear = now.getFullYear();
  var viewMonth = now.getMonth(); // 0..11
  var selectedIso = toIso(now);
  var activeView = 'month';
  var activeCategory = '';
  var searchQuery = '';
  var events = [];
  var lastEtag = '';
  var editingId = null;
  var syncTimer = null;
  var toastTimer = null;

  function byId(id) { return document.getElementById(id); }

  function pad2(n) { return n < 10 ? '0' + n : String(n); }

  function toIso(d) {
    return d.getFullYear() + '-' + pad2(d.getMonth() + 1) + '-' + pad2(d.getDate());
  }

  function parseIso(iso) {
    var p = iso.split('-');
    return new Date(Number(p[0]), Number(p[1]) - 1, Number(p[2]));
  }

  function daysInMonth(y, m0) { return new Date(y, m0 + 1, 0).getDate(); }

  function formatDayHeading(iso) {
    var d = parseIso(iso);
    var todayIso = toIso(new Date());
    var tom = new Date(); tom.setDate(tom.getDate() + 1);
    var prefix = iso === todayIso ? 'Heute, ' : iso === toIso(tom) ? 'Morgen, ' : WEEKDAYS[d.getDay()] + ', ';
    return prefix + d.getDate() + '. ' + MONTHS[d.getMonth()] + ' ' + d.getFullYear();
  }

  function showToast(msg, bad) {
    var el = byId('toast');
    el.textContent = msg;
    el.className = bad ? 'toast bad' : 'toast';
    el.hidden = false;
    clearTimeout(toastTimer);
    toastTimer = setTimeout(function () { el.hidden = true; }, 2800);
  }

  function matchesFilter(ev) {
    if (activeCategory && ev.category !== activeCategory) return false;
    if (searchQuery) {
      var hay = (ev.title + ' ' + (ev.location || '') + ' ' + (ev.note || '') + ' ' + (ev.author || '')).toLowerCase();
      if (hay.indexOf(searchQuery) < 0) return false;
    }
    return true;
  }

  // Checks if event (including multi-day or weekly/monthly/yearly recurrence) falls on isoDate
  function occursOn(ev, isoDate) {
    if (isoDate < ev.date) return false;
    var end = ev.endDate && ev.endDate >= ev.date ? ev.endDate : ev.date;
    if (isoDate >= ev.date && isoDate <= end) return true;
    if (!ev.repeat || ev.repeat === 'none') return false;

    var start = parseIso(ev.date);
    var target = parseIso(isoDate);
    if (ev.repeat === 'weekly') {
      var diffDays = Math.round((target - start) / 86400000);
      return diffDays >= 0 && diffDays % 7 === 0;
    }
    if (ev.repeat === 'monthly') {
      var wantedDay = Math.min(start.getDate(), daysInMonth(target.getFullYear(), target.getMonth()));
      return target.getDate() === wantedDay;
    }
    if (ev.repeat === 'yearly') {
      var wantedYDay = Math.min(start.getDate(), daysInMonth(target.getFullYear(), start.getMonth()));
      return target.getMonth() === start.getMonth() && target.getDate() === wantedYDay;
    }
    return false;
  }

  function eventsForDay(isoDate) {
    return events.filter(function (ev) {
      return matchesFilter(ev) && occursOn(ev, isoDate);
    }).sort(function (a, b) {
      if (a.allDay !== b.allDay) return a.allDay ? -1 : 1;
      return (a.startTime || '').localeCompare(b.startTime || '') || a.title.localeCompare(b.title);
    });
  }

  function timeLabel(ev) {
    if (ev.allDay) return 'Ganztägig';
    return ev.endTime ? (ev.startTime + ' bis ' + ev.endTime) : (ev.startTime || 'Ganztägig');
  }

  function makeEventRow(ev) {
    var btn = document.createElement('button');
    btn.type = 'button';
    btn.className = 'ev-row cat-' + (ev.category || 'allgemein');
    var top = document.createElement('div');
    top.className = 'ev-top';
    var title = document.createElement('span');
    title.className = 'ev-title';
    title.textContent = ev.title;
    var tm = document.createElement('span');
    tm.className = 'ev-time';
    tm.textContent = timeLabel(ev);
    top.appendChild(title);
    top.appendChild(tm);
    btn.appendChild(top);

    var metaParts = [];
    if (ev.location) metaParts.push(ev.location);
    if (ev.repeat && ev.repeat !== 'none') metaParts.push(REP_LABELS[ev.repeat] || '');
    if (ev.author) metaParts.push(ev.author);
    if (metaParts.length) {
      var m = document.createElement('div');
      m.className = 'ev-meta';
      m.textContent = metaParts.join(', ');
      btn.appendChild(m);
    }
    if (ev.note) {
      var n = document.createElement('div');
      n.className = 'ev-meta';
      n.textContent = ev.note.length > 90 ? ev.note.slice(0, 90) + '…' : ev.note;
      btn.appendChild(n);
    }
    btn.onclick = function () { openEditModal(ev); };
    return btn;
  }

  function renderMonth() {
    byId('monthTitle').textContent = MONTHS[viewMonth] + ' ' + viewYear;
    var grid = byId('daysGrid');
    grid.innerHTML = '';

    var first = new Date(viewYear, viewMonth, 1);
    var startOffset = (first.getDay() + 6) % 7; // Monday = 0
    var cursor = new Date(viewYear, viewMonth, 1 - startOffset);
    var todayIso = toIso(new Date());

    // Render 5 or 6 crisp weeks
    var totalCells = startOffset + daysInMonth(viewYear, viewMonth) > 35 ? 42 : 35;
    for (var i = 0; i < totalCells; i++) {
      var iso = toIso(cursor);
      var inMonth = cursor.getMonth() === viewMonth;
      var cell = document.createElement('button');
      cell.type = 'button';
      cell.className = 'cell' + (inMonth ? '' : ' out') + (iso === todayIso ? ' today' : '') + (iso === selectedIso ? ' sel' : '');
      cell.dataset.iso = iso;

      var num = document.createElement('span');
      num.className = 'cnum';
      num.textContent = String(cursor.getDate());
      cell.appendChild(num);

      var dayEvs = eventsForDay(iso);
      if (dayEvs.length) {
        var list = document.createElement('div');
        list.className = 'cevents';
        var show = Math.min(3, dayEvs.length);
        for (var j = 0; j < show; j++) {
          var ev = dayEvs[j];
          var tag = document.createElement('div');
          tag.className = 'cev cat-' + (ev.category || 'allgemein');
          tag.textContent = (ev.allDay || !ev.startTime ? '' : ev.startTime + ' ') + ev.title;
          list.appendChild(tag);
        }
        if (dayEvs.length > 3) {
          var more = document.createElement('div');
          more.className = 'cmore';
          more.textContent = '+' + (dayEvs.length - 3) + ' weitere';
          list.appendChild(more);
        }
        cell.appendChild(list);

        var dots = document.createElement('div');
        dots.className = 'dots';
        for (var dIdx = 0; dIdx < Math.min(4, dayEvs.length); dIdx++) {
          var dot = document.createElement('span');
          dot.className = 'mdot';
          dot.style.background = 'var(--c-' + (dayEvs[dIdx].category || 'allgemein') + ')';
          dots.appendChild(dot);
        }
        cell.appendChild(dots);
      }

      cell.onclick = (function (targetIso, targetMonth, targetYear) {
        return function () {
          selectedIso = targetIso;
          if (targetMonth !== viewMonth || targetYear !== viewYear) {
            viewMonth = targetMonth;
            viewYear = targetYear;
          }
          render();
        };
      })(iso, cursor.getMonth(), cursor.getFullYear());

      grid.appendChild(cell);
      cursor.setDate(cursor.getDate() + 1);
    }

    renderDaySidebar();
  }

  function renderDaySidebar() {
    byId('dayTitle').textContent = formatDayHeading(selectedIso);
    var box = byId('dayEvents');
    box.innerHTML = '';
    var list = eventsForDay(selectedIso);
    if (!list.length) {
      var empty = document.createElement('div');
      empty.className = 'empty-msg';
      empty.textContent = 'Keine Termine an diesem Tag.';
      box.appendChild(empty);
      return;
    }
    list.forEach(function (ev) { box.appendChild(makeEventRow(ev)); });
  }

  function renderAgenda() {
    var pane = byId('listPane');
    pane.innerHTML = '';
    var start = new Date();
    start.setHours(0, 0, 0, 0);
    var found = 0;

    // Expand next 90 days (plus any matching search results beyond)
    for (var offset = 0; offset < 90; offset++) {
      var d = new Date(start.getFullYear(), start.getMonth(), start.getDate() + offset);
      var iso = toIso(d);
      var dayEvs = eventsForDay(iso);
      if (!dayEvs.length) continue;
      found += dayEvs.length;

      var group = document.createElement('div');
      group.className = 'ag-group';
      var head = document.createElement('div');
      head.className = 'ag-head';
      head.textContent = formatDayHeading(iso);
      var items = document.createElement('div');
      items.className = 'ag-items';
      dayEvs.forEach(function (ev) { items.appendChild(makeEventRow(ev)); });
      group.appendChild(head);
      group.appendChild(items);
      pane.appendChild(group);
    }

    if (found === 0) {
      var empty = document.createElement('div');
      empty.className = 'panel empty-msg';
      empty.textContent = searchQuery || activeCategory
        ? 'Keine passenden Termine in den nächsten 90 Tagen.'
        : 'Noch keine anstehenden Termine. Lege oben rechts den ersten Termin an.';
      pane.appendChild(empty);
    }
  }

  function render() {
    byId('monthPane').hidden = activeView !== 'month';
    byId('listPane').hidden = activeView !== 'list';
    if (activeView === 'month') renderMonth();
    else renderAgenda();
  }

  // --- API & ETag sync ---

  function fetchEvents(silent) {
    var headers = {};
    if (lastEtag) headers['If-None-Match'] = lastEtag;
    return fetch('/api/calendar/events', { headers: headers }).then(function (res) {
      if (res.status === 304) return;
      if (!res.ok) throw new Error('HTTP ' + res.status);
      var tag = res.headers.get('ETag');
      if (tag) lastEtag = tag;
      return res.json().then(function (data) {
        events = data.events || [];
        render();
      });
    }).catch(function (err) {
      if (!silent) showToast('Kalender konnte nicht geladen werden: ' + err.message, true);
    });
  }

  function saveEvent(payload, id) {
    var url = id ? '/api/calendar/events/' + encodeURIComponent(id) : '/api/calendar/events';
    return fetch(url, {
      method: id ? 'PUT' : 'POST',
      headers: { 'Content-Type': 'application/json', 'X-Homedroid-Request': '1' },
      body: JSON.stringify(payload),
    }).then(function (res) {
      return res.json().catch(function () { return {}; }).then(function (data) {
        if (!res.ok) throw new Error(data.error || ('HTTP ' + res.status));
        lastEtag = '';
        return fetchEvents(true);
      });
    });
  }

  function deleteEvent(id) {
    return fetch('/api/calendar/events/' + encodeURIComponent(id), {
      method: 'DELETE',
      headers: { 'X-Homedroid-Request': '1' },
    }).then(function (res) {
      if (!res.ok) throw new Error('Löschen fehlgeschlagen');
      lastEtag = '';
      return fetchEvents(true);
    });
  }

  // --- Modal ---

  function syncTimeVisibility() {
    byId('timeRow').hidden = byId('fAllDay').checked;
  }

  function openNewModal(isoDate) {
    editingId = null;
    byId('dlgTitle').textContent = 'Neuer Termin';
    byId('fTitle').value = '';
    byId('fDate').value = isoDate || selectedIso;
    byId('fEndDate').value = '';
    byId('fAllDay').checked = true;
    byId('fStart').value = '09:00';
    byId('fEnd').value = '10:00';
    byId('fCat').value = activeCategory || 'familie';
    byId('fRepeat').value = 'none';
    byId('fLocation').value = '';
    byId('fNote').value = '';
    try { byId('fAuthor').value = localStorage.getItem(AUTHOR_KEY) || ''; } catch (_) { byId('fAuthor').value = ''; }
    byId('deleteBtn').hidden = true;
    syncTimeVisibility();
    byId('eventDlg').showModal();
    byId('fTitle').focus();
  }

  function openEditModal(ev) {
    editingId = ev.id;
    byId('dlgTitle').textContent = 'Termin bearbeiten';
    byId('fTitle').value = ev.title || '';
    byId('fDate').value = ev.date || selectedIso;
    byId('fEndDate').value = ev.endDate && ev.endDate !== ev.date ? ev.endDate : '';
    byId('fAllDay').checked = !!ev.allDay;
    byId('fStart').value = ev.startTime || '09:00';
    byId('fEnd').value = ev.endTime || '10:00';
    byId('fCat').value = ev.category || 'allgemein';
    byId('fRepeat').value = ev.repeat || 'none';
    byId('fLocation').value = ev.location || '';
    byId('fAuthor').value = ev.author || '';
    byId('fNote').value = ev.note || '';
    byId('deleteBtn').hidden = false;
    syncTimeVisibility();
    byId('eventDlg').showModal();
  }

  function scheduleSync() {
    clearTimeout(syncTimer);
    if (document.hidden) return;
    syncTimer = setTimeout(function () {
      fetchEvents(true).then(scheduleSync, scheduleSync);
    }, SYNC_MS);
  }

  function init() {
    var proto = location.protocol === 'https:' ? 'https:' : 'http:';
    var rawHost = location.hostname || '192.168.0.250';
    var host = rawHost.indexOf(':') >= 0 && rawHost.charAt(0) !== '[' ? '[' + rawHost + ']' : rawHost;
    byId('navFiles').href = proto + '//' + host + ':8085/';
    var dayText = byId('logoDay');
    if (dayText) dayText.textContent = String(new Date().getDate());

    byId('prevBtn').onclick = function () {
      viewMonth--;
      if (viewMonth < 0) { viewMonth = 11; viewYear--; }
      render();
    };
    byId('nextBtn').onclick = function () {
      viewMonth++;
      if (viewMonth > 11) { viewMonth = 0; viewYear++; }
      render();
    };
    byId('todayBtn').onclick = function () {
      var t = new Date();
      viewYear = t.getFullYear();
      viewMonth = t.getMonth();
      selectedIso = toIso(t);
      render();
    };

    byId('viewMonth').onclick = function () {
      activeView = 'month';
      byId('viewMonth').className = 'active';
      byId('viewList').className = '';
      byId('viewMonth').setAttribute('aria-selected', 'true');
      byId('viewList').setAttribute('aria-selected', 'false');
      render();
    };
    byId('viewList').onclick = function () {
      activeView = 'list';
      byId('viewList').className = 'active';
      byId('viewMonth').className = '';
      byId('viewList').setAttribute('aria-selected', 'true');
      byId('viewMonth').setAttribute('aria-selected', 'false');
      render();
    };

    byId('searchInput').oninput = function (e) {
      searchQuery = e.target.value.trim().toLowerCase();
      render();
    };

    byId('catBar').onclick = function (e) {
      var btn = e.target.closest ? e.target.closest('.cat-btn') : null;
      if (!btn) return;
      activeCategory = btn.dataset.cat || '';
      var all = byId('catBar').querySelectorAll('.cat-btn');
      for (var i = 0; i < all.length; i++) all[i].classList.toggle('active', all[i] === btn);
      render();
    };

    byId('newBtn').onclick = function () { openNewModal(selectedIso); };
    byId('addForDayBtn').onclick = function () { openNewModal(selectedIso); };
    byId('fAllDay').onchange = syncTimeVisibility;
    byId('dlgClose').onclick = function () { byId('eventDlg').close(); };
    byId('cancelBtn').onclick = function () { byId('eventDlg').close(); };

    byId('eventForm').onsubmit = function (e) {
      e.preventDefault();
      var author = byId('fAuthor').value.trim();
      try { if (author) localStorage.setItem(AUTHOR_KEY, author); } catch (_) {}
      var allDay = byId('fAllDay').checked;
      var payload = {
        title: byId('fTitle').value.trim(),
        date: byId('fDate').value,
        endDate: byId('fEndDate').value || byId('fDate').value,
        allDay: allDay,
        startTime: allDay ? '' : byId('fStart').value,
        endTime: allDay ? '' : byId('fEnd').value,
        category: byId('fCat').value,
        repeat: byId('fRepeat').value,
        location: byId('fLocation').value.trim(),
        author: author,
        note: byId('fNote').value.trim(),
      };
      byId('saveBtn').disabled = true;
      saveEvent(payload, editingId).then(function () {
        selectedIso = payload.date;
        var pd = parseIso(payload.date);
        viewYear = pd.getFullYear();
        viewMonth = pd.getMonth();
        byId('eventDlg').close();
        byId('saveBtn').disabled = false;
        showToast(editingId ? 'Termin aktualisiert' : 'Termin gespeichert');
      }).catch(function (err) {
        byId('saveBtn').disabled = false;
        showToast(err.message || 'Speichern fehlgeschlagen', true);
      });
    };

    byId('deleteBtn').onclick = function () {
      if (!editingId) return;
      var id = editingId;
      deleteEvent(id).then(function () {
        byId('eventDlg').close();
        showToast('Termin gelöscht');
      }).catch(function (err) {
        showToast(err.message || 'Löschen fehlgeschlagen', true);
      });
    };

    byId('importBtn').onclick = function () { byId('importInput').click(); };
    byId('importInput').onchange = function () {
      var file = byId('importInput').files[0];
      byId('importInput').value = '';
      if (!file) return;
      var fr = new FileReader();
      fr.onload = function () {
        fetch('/api/calendar/import', {
          method: 'POST',
          headers: { 'Content-Type': 'text/calendar; charset=utf-8', 'X-Homedroid-Request': '1' },
          body: String(fr.result || ''),
        }).then(function (res) {
          return res.json().then(function (data) {
            if (!res.ok) throw new Error(data.error || ('HTTP ' + res.status));
            lastEtag = '';
            return fetchEvents(true).then(function () {
              showToast(data.added + ' Termin(e) importiert');
            });
          });
        }).catch(function (err) {
          showToast(err.message || 'Import fehlgeschlagen', true);
        });
      };
      fr.readAsText(file, 'utf-8');
    };

    document.addEventListener('visibilitychange', function () {
      if (document.hidden) clearTimeout(syncTimer);
      else fetchEvents(true).then(scheduleSync, scheduleSync);
    });

    render();
    fetchEvents(false).then(scheduleSync, scheduleSync);
  }

  if (document.readyState === 'loading') document.addEventListener('DOMContentLoaded', init);
  else init();
})();
