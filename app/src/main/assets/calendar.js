'use strict';

(function () {
  var MONTHS = ['Januar', 'Februar', 'März', 'April', 'Mai', 'Juni', 'Juli', 'August', 'September', 'Oktober', 'November', 'Dezember'];
  var WEEKDAYS = ['Sonntag', 'Montag', 'Dienstag', 'Mittwoch', 'Donnerstag', 'Freitag', 'Samstag'];
  var DOW_SHORT = ['M', 'D', 'M', 'D', 'F', 'S', 'S'];
  var CAT_LABELS = { allgemein: 'Allgemein', familie: 'Familie', arbeit: 'Arbeit', wichtig: 'Wichtig', geburtstag: 'Geburtstag' };
  var REP_LABELS = { none: '', weekly: 'Wöchentlich', monthly: 'Monatlich', yearly: 'Jährlich' };
  var AUTHOR_KEY = 'homedroid_cal_author';
  var VIEW_KEY = 'homedroid_cal_view';
  var SYNC_MS = 30000;
  var MS_PER_DAY = 86400000;

  var now = new Date();
  var viewYear = now.getFullYear();
  var viewMonth = now.getMonth(); // 0..11
  var selectedIso = toIso(now);
  var activeView = loadInitialView();
  var activeCategory = '';
  var searchQuery = '';
  var agendaDays = 90;
  var events = [];
  var lastEtag = '';
  var editingId = null;
  var syncTimer = null;
  var toastTimer = null;
  var filtersOpen = false;
  var moreOpen = false;
  var currentYearIndex = null;

  function byId(id) { return document.getElementById(id); }

  function pad2(n) { return n < 10 ? '0' + n : String(n); }

  function toIso(d) {
    return d.getFullYear() + '-' + pad2(d.getMonth() + 1) + '-' + pad2(d.getDate());
  }

  function parseIsoParts(iso) {
    var p = iso.split('-');
    return { y: Number(p[0]), m0: Number(p[1]) - 1, d: Number(p[2]) };
  }

  function parseIso(iso) {
    var p = parseIsoParts(iso);
    return new Date(p.y, p.m0, p.d);
  }

  function isoToDayNum(iso) {
    var p = parseIsoParts(iso);
    return Math.floor(Date.UTC(p.y, p.m0, p.d) / MS_PER_DAY);
  }

  function dayNumToIso(dn) {
    var d = new Date(dn * MS_PER_DAY);
    return d.getUTCFullYear() + '-' + pad2(d.getUTCMonth() + 1) + '-' + pad2(d.getUTCDate());
  }

  function daysInMonth(y, m0) { return new Date(y, m0 + 1, 0).getDate(); }

  function isNarrowSheetMode() { return window.innerWidth <= 940; }

  function loadInitialView() {
    var h = (location.hash || '').replace(/^#/, '').toLowerCase();
    if (h === 'year' || h === 'jahr') return 'year';
    if (h === 'list' || h === 'liste') return 'list';
    if (h === 'month' || h === 'monat') return 'month';
    try {
      var saved = localStorage.getItem(VIEW_KEY);
      if (saved === 'year' || saved === 'month' || saved === 'list') return saved;
    } catch (_) {}
    return 'month';
  }

  function saveViewPref(v) {
    try { localStorage.setItem(VIEW_KEY, v); } catch (_) {}
  }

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

  function sortEvents(list) {
    return list.sort(function (a, b) {
      if (a.allDay !== b.allDay) return a.allDay ? -1 : 1;
      return (a.startTime || '').localeCompare(b.startTime || '') || a.title.localeCompare(b.title);
    });
  }

  // Checks if event (including multi-day or weekly/monthly/yearly recurrence) falls on isoDate
  function occursOn(ev, isoDate) {
    if (isoDate < ev.date) return false;
    var end = ev.endDate && ev.endDate >= ev.date ? ev.endDate : ev.date;
    if (isoDate >= ev.date && isoDate <= end) return true;
    if (!ev.repeat || ev.repeat === 'none') return false;

    var start = parseIsoParts(ev.date);
    var target = parseIsoParts(isoDate);
    if (ev.repeat === 'weekly') {
      var diffDays = isoToDayNum(isoDate) - isoToDayNum(ev.date);
      return diffDays >= 0 && diffDays % 7 === 0;
    }
    if (ev.repeat === 'monthly') {
      var wantedDay = Math.min(start.d, daysInMonth(target.y, target.m0));
      return target.d === wantedDay;
    }
    if (ev.repeat === 'yearly') {
      var wantedYDay = Math.min(start.d, daysInMonth(target.y, start.m0));
      return target.m0 === start.m0 && target.d === wantedYDay;
    }
    return false;
  }

  function eventsForDay(isoDate) {
    var list = [];
    for (var i = 0; i < events.length; i++) {
      var ev = events[i];
      if (matchesFilter(ev) && occursOn(ev, isoDate)) list.push(ev);
    }
    return sortEvents(list);
  }

  function addBucketEvent(byDay, iso, ev) {
    var arr = byDay[iso];
    if (!arr) {
      byDay[iso] = [ev];
    } else if (arr.indexOf(ev) < 0) {
      arr.push(ev);
    }
  }

  // Single-pass O(N) range indexer for Month, Year (365/366d), and Agenda (90-365d) views
  function buildRangeIndex(startIso, endIso) {
    var byDay = Object.create(null);
    var startNum = isoToDayNum(startIso);
    var endNum = isoToDayNum(endIso);
    var startP = parseIsoParts(startIso);
    var endP = parseIsoParts(endIso);

    for (var i = 0; i < events.length; i++) {
      var ev = events[i];
      if (!matchesFilter(ev)) continue;
      if (ev.date > endIso) continue;

      var evStartNum = isoToDayNum(ev.date);
      var evEndIso = ev.endDate && ev.endDate >= ev.date ? ev.endDate : ev.date;
      var evEndNum = isoToDayNum(evEndIso);

      // 1. Primary (possibly multi-day) span clipped to [startNum, endNum]
      var spanFrom = Math.max(evStartNum, startNum);
      var spanTo = Math.min(evEndNum, endNum);
      for (var dn = spanFrom; dn <= spanTo; dn++) {
        addBucketEvent(byDay, dayNumToIso(dn), ev);
      }

      if (!ev.repeat || ev.repeat === 'none') continue;
      var sp = parseIsoParts(ev.date);

      if (ev.repeat === 'weekly') {
        var firstW;
        if (evStartNum >= startNum) {
          firstW = evStartNum;
        } else {
          var rem = (startNum - evStartNum) % 7;
          firstW = rem === 0 ? startNum : startNum + (7 - rem);
        }
        for (var w = firstW; w <= endNum; w += 7) {
          addBucketEvent(byDay, dayNumToIso(w), ev);
        }
      } else if (ev.repeat === 'monthly') {
        var y = Math.max(startP.y, sp.y);
        var m = y === startP.y ? startP.m0 : 0;
        if (y === sp.y && m < sp.m0) m = sp.m0;
        while (y < endP.y || (y === endP.y && m <= endP.m0)) {
          var md = Math.min(sp.d, daysInMonth(y, m));
          var miso = y + '-' + pad2(m + 1) + '-' + pad2(md);
          if (miso >= startIso && miso <= endIso && miso >= ev.date) {
            addBucketEvent(byDay, miso, ev);
          }
          m++;
          if (m > 11) { m = 0; y++; }
        }
      } else if (ev.repeat === 'yearly') {
        var yyStart = Math.max(startP.y, sp.y);
        for (var yy = yyStart; yy <= endP.y; yy++) {
          var yd = Math.min(sp.d, daysInMonth(yy, sp.m0));
          var yiso = yy + '-' + pad2(sp.m0 + 1) + '-' + pad2(yd);
          if (yiso >= startIso && yiso <= endIso && yiso >= ev.date) {
            addBucketEvent(byDay, yiso, ev);
          }
        }
      }
    }

    var keys = Object.keys(byDay).sort();
    for (var k = 0; k < keys.length; k++) {
      sortEvents(byDay[keys[k]]);
    }
    return { byDay: byDay, sortedDays: keys };
  }

  function buildYearIndex(year) {
    var idx = buildRangeIndex(year + '-01-01', year + '-12-31');
    var monthCounts = [0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0];
    var monthFirstDay = [null, null, null, null, null, null, null, null, null, null, null, null];
    var totalOccurrences = 0;
    var todayIso = toIso(new Date());
    var nextUpcomingIso = null;

    for (var i = 0; i < idx.sortedDays.length; i++) {
      var iso = idx.sortedDays[i];
      var m0 = Number(iso.slice(5, 7)) - 1;
      var cnt = idx.byDay[iso].length;
      monthCounts[m0] += cnt;
      totalOccurrences += cnt;
      if (!monthFirstDay[m0]) monthFirstDay[m0] = iso;
      if (!nextUpcomingIso && iso >= todayIso) nextUpcomingIso = iso;
    }
    if (!nextUpcomingIso && idx.sortedDays.length) {
      nextUpcomingIso = idx.sortedDays[0];
    }

    return {
      year: year,
      byDay: idx.byDay,
      sortedDays: idx.sortedDays,
      monthCounts: monthCounts,
      monthFirstDay: monthFirstDay,
      totalOccurrences: totalOccurrences,
      activeDays: idx.sortedDays.length,
      nextUpcomingIso: nextUpcomingIso,
    };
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
    btn.onclick = function () {
      closeDaySheet();
      openEditModal(ev);
    };
    return btn;
  }

  function populateEventContainer(box, list) {
    box.innerHTML = '';
    if (!list.length) {
      var empty = document.createElement('div');
      empty.className = 'empty-msg';
      empty.textContent = 'Keine Termine an diesem Tag.';
      box.appendChild(empty);
      return;
    }
    var frag = document.createDocumentFragment();
    for (var i = 0; i < list.length; i++) frag.appendChild(makeEventRow(list[i]));
    box.appendChild(frag);
  }

  // --- Toolbar, Filters & Popovers ---

  function syncToolbarChrome() {
    var titleBtn = byId('monthTitle');
    var prevBtn = byId('prevBtn');
    var nextBtn = byId('nextBtn');

    if (activeView === 'year') {
      titleBtn.textContent = String(viewYear);
      titleBtn.title = 'Jahresübersicht ' + viewYear;
      prevBtn.setAttribute('aria-label', 'Vorheriges Jahr');
      nextBtn.setAttribute('aria-label', 'Nächstes Jahr');
      prevBtn.hidden = false;
      nextBtn.hidden = false;
    } else if (activeView === 'month') {
      titleBtn.textContent = MONTHS[viewMonth] + ' ' + viewYear;
      titleBtn.title = 'Zur Jahresansicht wechseln';
      prevBtn.setAttribute('aria-label', 'Vorheriger Monat');
      nextBtn.setAttribute('aria-label', 'Nächster Monat');
      prevBtn.hidden = false;
      nextBtn.hidden = false;
    } else {
      titleBtn.textContent = 'Anstehende Termine';
      titleBtn.title = 'Zur Monatsansicht wechseln';
      prevBtn.hidden = true;
      nextBtn.hidden = true;
    }

    var tabs = [
      { id: 'viewYear', v: 'year' },
      { id: 'viewMonth', v: 'month' },
      { id: 'viewList', v: 'list' },
    ];
    for (var i = 0; i < tabs.length; i++) {
      var el = byId(tabs[i].id);
      var on = activeView === tabs[i].v;
      el.className = on ? 'active' : '';
      el.setAttribute('aria-selected', on ? 'true' : 'false');
    }

    syncFilterIndicators();
  }

  function syncFilterIndicators() {
    var activeCount = (activeCategory ? 1 : 0) + (searchQuery ? 1 : 0);
    var badge = byId('filterBadge');
    badge.textContent = String(activeCount);
    badge.hidden = activeCount === 0;

    var bar = byId('activeFilterBar');
    if (activeCount > 0 && !filtersOpen) {
      var parts = [];
      if (activeCategory) parts.push(CAT_LABELS[activeCategory] || activeCategory);
      if (searchQuery) parts.push('„' + searchQuery + '“');
      byId('activeFilterText').textContent = 'Filter aktiv: ' + parts.join(' · ');
      bar.classList.add('show');
    } else {
      bar.classList.remove('show');
    }
  }

  function setFiltersOpen(open) {
    filtersOpen = !!open;
    byId('filtersWrap').classList.toggle('open', filtersOpen);
    byId('filterToggle').setAttribute('aria-expanded', filtersOpen ? 'true' : 'false');
    syncFilterIndicators();
    if (filtersOpen) {
      setTimeout(function () {
        var inp = byId('searchInput');
        if (inp) inp.focus();
      }, 20);
    }
  }

  function setMoreOpen(open) {
    moreOpen = !!open;
    byId('moreMenu').classList.toggle('open', moreOpen);
    byId('moreBtn').setAttribute('aria-expanded', moreOpen ? 'true' : 'false');
  }

  function setView(nextView, opts) {
    if (activeView !== nextView) {
      activeView = nextView;
      saveViewPref(nextView);
    }
    closeDaySheet();
    setMoreOpen(false);
    render(opts);
  }

  // --- Year View ---

  function renderYear(opts) {
    currentYearIndex = buildYearIndex(viewYear);
    var today = new Date();
    var todayIso = toIso(today);
    var curYear = today.getFullYear();
    var curMonth = today.getMonth();

    // Keep selectedIso anchored within the viewed year so the day sidebar stays in sync
    if (selectedIso.slice(0, 4) !== String(viewYear)) {
      if (viewYear === curYear) selectedIso = todayIso;
      else if (currentYearIndex.nextUpcomingIso) selectedIso = currentYearIndex.nextUpcomingIso;
      else selectedIso = viewYear + '-01-01';
    }

    // Summary strip
    var statsEl = byId('yearStats');
    statsEl.innerHTML = '';
    var strong = document.createElement('strong');
    strong.textContent = String(viewYear);
    statsEl.appendChild(strong);
    var suffix;
    if (currentYearIndex.totalOccurrences === 0) {
      suffix = (activeCategory || searchQuery) ? ' · Keine passenden Termine' : ' · Noch keine Termine';
    } else {
      var termWord = currentYearIndex.totalOccurrences === 1 ? 'Termin' : 'Termine';
      var dayWord = currentYearIndex.activeDays === 1 ? 'Tag' : 'Tagen';
      suffix = ' · ' + currentYearIndex.totalOccurrences + ' ' + termWord + ' an ' + currentYearIndex.activeDays + ' ' + dayWord;
    }
    statsEl.appendChild(document.createTextNode(suffix));

    var nextBtn = byId('yearNextEvBtn');
    if (currentYearIndex.nextUpcomingIso) {
      var nd = parseIso(currentYearIndex.nextUpcomingIso);
      nextBtn.textContent = (viewYear === curYear && currentYearIndex.nextUpcomingIso >= todayIso ? 'Nächster: ' : 'Erster: ') +
        nd.getDate() + '. ' + MONTHS[nd.getMonth()].slice(0, 3);
      nextBtn.dataset.iso = currentYearIndex.nextUpcomingIso;
      nextBtn.hidden = false;
    } else {
      nextBtn.hidden = true;
    }

    var grid = byId('yearGrid');
    grid.innerHTML = '';
    var frag = document.createDocumentFragment();

    for (var m = 0; m < 12; m++) {
      var card = document.createElement('section');
      card.className = 'ym-card' + (viewYear === curYear && m === curMonth ? ' ym-cur' : '');
      card.dataset.month = String(m);

      var headBtn = document.createElement('button');
      headBtn.type = 'button';
      headBtn.className = 'ym-head';
      headBtn.setAttribute('aria-label', MONTHS[m] + ' ' + viewYear + ' in Monatsansicht öffnen');

      var mName = document.createElement('span');
      mName.className = 'ym-name';
      mName.textContent = MONTHS[m];
      headBtn.appendChild(mName);

      var headR = document.createElement('span');
      headR.className = 'ym-head-r';
      if (currentYearIndex.monthCounts[m] > 0) {
        var cnt = document.createElement('span');
        cnt.className = 'ym-cnt';
        cnt.textContent = String(currentYearIndex.monthCounts[m]);
        headR.appendChild(cnt);
      }
      var go = document.createElement('span');
      go.className = 'ym-go';
      go.setAttribute('aria-hidden', 'true');
      go.textContent = '›';
      headR.appendChild(go);
      headBtn.appendChild(headR);

      headBtn.onclick = (function (targetM) {
        return function () {
          openMonthFromYear(targetM);
        };
      })(m);
      card.appendChild(headBtn);

      var dowRow = document.createElement('div');
      dowRow.className = 'ym-dow';
      dowRow.setAttribute('aria-hidden', 'true');
      for (var w = 0; w < 7; w++) {
        var dw = document.createElement('div');
        dw.textContent = DOW_SHORT[w];
        dowRow.appendChild(dw);
      }
      card.appendChild(dowRow);

      var daysBox = document.createElement('div');
      daysBox.className = 'ym-days';
      var first = new Date(viewYear, m, 1);
      var offset = (first.getDay() + 6) % 7;
      for (var sp = 0; sp < offset; sp++) {
        var spacer = document.createElement('span');
        spacer.className = 'ym-sp';
        spacer.setAttribute('aria-hidden', 'true');
        daysBox.appendChild(spacer);
      }

      var totalD = daysInMonth(viewYear, m);
      for (var day = 1; day <= totalD; day++) {
        var iso = viewYear + '-' + pad2(m + 1) + '-' + pad2(day);
        var dayEvs = currentYearIndex.byDay[iso];
        var col = (offset + day - 1) % 7;
        var cls = 'ym-day';
        if (col >= 5) cls += ' wknd';
        if (dayEvs && dayEvs.length) {
          cls += dayEvs.length >= 3 ? ' lv3' : dayEvs.length === 2 ? ' lv2' : ' lv1';
        }
        if (iso === todayIso) cls += ' today';
        if (iso === selectedIso) cls += ' sel';

        var dBtn = document.createElement('button');
        dBtn.type = 'button';
        dBtn.className = cls;
        dBtn.dataset.iso = iso;

        var nSpan = document.createElement('span');
        nSpan.textContent = String(day);
        dBtn.appendChild(nSpan);

        if (dayEvs && dayEvs.length) {
          var dots = document.createElement('span');
          dots.className = 'ym-dots';
          var seenCats = [];
          for (var di = 0; di < dayEvs.length && seenCats.length < 3; di++) {
            var c = dayEvs[di].category || 'allgemein';
            if (seenCats.indexOf(c) < 0 || dayEvs.length <= 3) seenCats.push(c);
          }
          for (var dj = 0; dj < seenCats.length; dj++) {
            var dot = document.createElement('span');
            dot.className = 'ym-dot';
            dot.style.background = 'var(--c-' + seenCats[dj] + ')';
            dots.appendChild(dot);
          }
          dBtn.appendChild(dots);

          var previewTitles = [];
          for (var ti = 0; ti < Math.min(3, dayEvs.length); ti++) previewTitles.push(dayEvs[ti].title);
          var labelCount = dayEvs.length === 1 ? '1 Termin' : dayEvs.length + ' Termine';
          var fullLabel = day + '. ' + MONTHS[m] + ' ' + viewYear + ' – ' + labelCount + ': ' + previewTitles.join(', ');
          dBtn.title = fullLabel;
          dBtn.setAttribute('aria-label', fullLabel);
        } else {
          dBtn.setAttribute('aria-label', day + '. ' + MONTHS[m] + ' ' + viewYear + ', keine Termine');
        }

        dBtn.onclick = (function (targetIso, targetM) {
          return function () {
            selectYearDay(targetIso, targetM, isNarrowSheetMode());
          };
        })(iso, m);

        daysBox.appendChild(dBtn);
      }

      card.appendChild(daysBox);
      frag.appendChild(card);
    }

    grid.appendChild(frag);
    renderYearDaySidebar();
    if (!byId('daySheet').hidden) openDaySheet(selectedIso);

    if (opts && opts.scrollToMonth !== undefined) {
      var targetCard = grid.querySelector('.ym-card[data-month="' + opts.scrollToMonth + '"]');
      if (targetCard && targetCard.scrollIntoView) {
        targetCard.scrollIntoView({ behavior: 'smooth', block: 'center' });
      }
    }
  }

  function openMonthFromYear(monthIdx, specificIso) {
    viewMonth = monthIdx;
    if (specificIso) {
      selectedIso = specificIso;
    } else {
      var selP = parseIsoParts(selectedIso);
      if (selP.y !== viewYear || selP.m0 !== monthIdx) {
        var today = new Date();
        if (today.getFullYear() === viewYear && today.getMonth() === monthIdx) {
          selectedIso = toIso(today);
        } else if (currentYearIndex && currentYearIndex.monthFirstDay[monthIdx]) {
          selectedIso = currentYearIndex.monthFirstDay[monthIdx];
        } else {
          selectedIso = viewYear + '-' + pad2(monthIdx + 1) + '-01';
        }
      }
    }
    setView('month');
  }

  function selectYearDay(iso, monthIdx, openSheet) {
    var prevSel = byId('yearGrid').querySelector('.ym-day.sel');
    if (prevSel) prevSel.classList.remove('sel');
    var nextSel = byId('yearGrid').querySelector('.ym-day[data-iso="' + iso + '"]');
    if (nextSel) nextSel.classList.add('sel');

    selectedIso = iso;
    viewMonth = monthIdx;
    renderYearDaySidebar();
    if (openSheet) openDaySheet(iso);
  }

  function renderYearDaySidebar() {
    byId('yearDayTitle').textContent = formatDayHeading(selectedIso);
    var list = (currentYearIndex && selectedIso.slice(0, 4) === String(currentYearIndex.year))
      ? (currentYearIndex.byDay[selectedIso] || [])
      : eventsForDay(selectedIso);
    var cnt = byId('yearDayCount');
    cnt.textContent = String(list.length);
    cnt.hidden = list.length === 0;
    populateEventContainer(byId('yearDayEvents'), list);
  }

  function openDaySheet(iso) {
    byId('sheetTitle').textContent = formatDayHeading(iso);
    var list = (currentYearIndex && iso.slice(0, 4) === String(currentYearIndex.year))
      ? (currentYearIndex.byDay[iso] || [])
      : eventsForDay(iso);
    populateEventContainer(byId('sheetEvents'), list);
    byId('daySheetBg').hidden = false;
    byId('daySheet').hidden = false;
  }

  function closeDaySheet() {
    byId('daySheetBg').hidden = true;
    byId('daySheet').hidden = true;
  }

  // --- Month View ---

  function renderMonth() {
    var grid = byId('daysGrid');
    grid.innerHTML = '';

    var first = new Date(viewYear, viewMonth, 1);
    var startOffset = (first.getDay() + 6) % 7; // Monday = 0
    var cursor = new Date(viewYear, viewMonth, 1 - startOffset);
    var todayIso = toIso(new Date());

    var totalCells = startOffset + daysInMonth(viewYear, viewMonth) > 35 ? 42 : 35;
    var rangeStartIso = toIso(cursor);
    var endDateObj = new Date(cursor.getFullYear(), cursor.getMonth(), cursor.getDate() + totalCells - 1);
    var rangeEndIso = toIso(endDateObj);
    var idx = buildRangeIndex(rangeStartIso, rangeEndIso);

    var frag = document.createDocumentFragment();
    for (var i = 0; i < totalCells; i++) {
      var iso = toIso(cursor);
      var inMonth = cursor.getMonth() === viewMonth;
      var col = i % 7;
      var cell = document.createElement('button');
      cell.type = 'button';
      cell.className = 'cell' +
        (inMonth ? '' : ' out') +
        (col >= 5 && inMonth ? ' wknd' : '') +
        (iso === todayIso ? ' today' : '') +
        (iso === selectedIso ? ' sel' : '');
      cell.dataset.iso = iso;

      var num = document.createElement('span');
      num.className = 'cnum';
      num.textContent = String(cursor.getDate());
      cell.appendChild(num);

      var dayEvs = idx.byDay[iso] || [];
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
        var dotLimit = Math.min(3, dayEvs.length);
        for (var dIdx = 0; dIdx < dotLimit; dIdx++) {
          var dot = document.createElement('span');
          dot.className = 'mdot';
          dot.style.background = 'var(--c-' + (dayEvs[dIdx].category || 'allgemein') + ')';
          dots.appendChild(dot);
        }
        if (dayEvs.length > 3) {
          var plus = document.createElement('span');
          plus.className = 'mplus';
          plus.textContent = '+';
          dots.appendChild(plus);
        }
        cell.appendChild(dots);
        cell.setAttribute('aria-label', formatDayHeading(iso) + ', ' + dayEvs.length + (dayEvs.length === 1 ? ' Termin' : ' Termine'));
      } else {
        cell.setAttribute('aria-label', formatDayHeading(iso) + ', keine Termine');
      }

      cell.onclick = (function (targetIso, targetMonth, targetYear) {
        return function () {
          selectedIso = targetIso;
          if (targetMonth !== viewMonth || targetYear !== viewYear) {
            viewMonth = targetMonth;
            viewYear = targetYear;
            render();
          } else {
            var prev = byId('daysGrid').querySelector('.cell.sel');
            if (prev) prev.classList.remove('sel');
            this.classList.add('sel');
            renderDaySidebar();
          }
        };
      })(iso, cursor.getMonth(), cursor.getFullYear());

      cell.ondblclick = (function (targetIso) {
        return function () { openNewModal(targetIso); };
      })(iso);

      frag.appendChild(cell);
      cursor.setDate(cursor.getDate() + 1);
    }

    grid.appendChild(frag);
    renderDaySidebar(idx.byDay[selectedIso]);
  }

  function renderDaySidebar(preloadedList) {
    byId('dayTitle').textContent = formatDayHeading(selectedIso);
    var list = preloadedList !== undefined ? preloadedList : eventsForDay(selectedIso);
    var cnt = byId('dayCount');
    cnt.textContent = String(list.length);
    cnt.hidden = list.length === 0;
    populateEventContainer(byId('dayEvents'), list);
  }

  function stepSelectedDay(delta) {
    var nextIso = dayNumToIso(isoToDayNum(selectedIso) + delta);
    var p = parseIsoParts(nextIso);
    selectedIso = nextIso;
    viewYear = p.y;
    viewMonth = p.m0;
    render();
  }

  // --- Agenda / List View ---

  function renderAgenda() {
    var pane = byId('listPane');
    pane.innerHTML = '';
    var start = new Date();
    start.setHours(0, 0, 0, 0);
    var span = (searchQuery || activeCategory) ? Math.max(agendaDays, 365) : agendaDays;
    var startIso = toIso(start);
    var endIso = dayNumToIso(isoToDayNum(startIso) + span - 1);
    var idx = buildRangeIndex(startIso, endIso);

    var frag = document.createDocumentFragment();
    var lastMonthKey = '';

    for (var i = 0; i < idx.sortedDays.length; i++) {
      var iso = idx.sortedDays[i];
      var dayEvs = idx.byDay[iso];
      if (!dayEvs || !dayEvs.length) continue;

      var monthKey = iso.slice(0, 7);
      if (monthKey !== lastMonthKey) {
        lastMonthKey = monthKey;
        var p = parseIsoParts(iso);
        var sep = document.createElement('div');
        sep.className = 'ag-month-sep';
        sep.textContent = MONTHS[p.m0] + ' ' + p.y;
        frag.appendChild(sep);
      }

      var group = document.createElement('div');
      group.className = 'ag-group';
      var head = document.createElement('div');
      head.className = 'ag-head';
      var hText = document.createElement('span');
      hText.textContent = formatDayHeading(iso);
      head.appendChild(hText);

      var items = document.createElement('div');
      items.className = 'ag-items';
      for (var j = 0; j < dayEvs.length; j++) items.appendChild(makeEventRow(dayEvs[j]));
      group.appendChild(head);
      group.appendChild(items);
      frag.appendChild(group);
    }

    if (idx.sortedDays.length === 0) {
      var empty = document.createElement('div');
      empty.className = 'panel empty-msg';
      empty.textContent = searchQuery || activeCategory
        ? 'Keine passenden Termine in den nächsten ' + span + ' Tagen.'
        : 'Noch keine anstehenden Termine in den nächsten ' + span + ' Tagen.';
      frag.appendChild(empty);
    }

    if (span < 365) {
      var moreWrap = document.createElement('div');
      moreWrap.className = 'ag-more-wrap';
      var moreBtn = document.createElement('button');
      moreBtn.type = 'button';
      moreBtn.className = 'btn';
      moreBtn.textContent = 'Ganzes Jahr anzeigen (365 Tage)';
      moreBtn.onclick = function () {
        agendaDays = 365;
        renderAgenda();
      };
      moreWrap.appendChild(moreBtn);
      frag.appendChild(moreWrap);
    }

    pane.appendChild(frag);
  }

  function render(opts) {
    syncToolbarChrome();
    byId('yearPane').hidden = activeView !== 'year';
    byId('monthPane').hidden = activeView !== 'month';
    byId('listPane').hidden = activeView !== 'list';

    if (activeView === 'year') renderYear(opts);
    else if (activeView === 'month') renderMonth();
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

  // --- Dialog / Modal ---

  function showDialogSafe(dlg) {
    if (typeof dlg.showModal === 'function') {
      if (!dlg.open) dlg.showModal();
    } else {
      dlg.setAttribute('open', 'open');
    }
  }

  function closeDialogSafe(dlg) {
    if (typeof dlg.close === 'function') {
      if (dlg.open) dlg.close();
    } else {
      dlg.removeAttribute('open');
    }
  }

  function syncTimeVisibility() {
    byId('timeRow').hidden = byId('fAllDay').checked;
  }

  function syncEndDateMin() {
    var startVal = byId('fDate').value;
    var endEl = byId('fEndDate');
    endEl.min = startVal || '';
    if (startVal && endEl.value && endEl.value < startVal) {
      endEl.value = '';
    }
  }

  function openNewModal(isoDate) {
    editingId = null;
    closeDaySheet();
    setMoreOpen(false);
    byId('dlgTitle').textContent = 'Neuer Termin';
    byId('fTitle').value = '';
    byId('fDate').value = isoDate || selectedIso;
    byId('fEndDate').value = '';
    syncEndDateMin();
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
    showDialogSafe(byId('eventDlg'));
    if (window.innerWidth > 640) byId('fTitle').focus();
  }

  function openEditModal(ev) {
    editingId = ev.id;
    closeDaySheet();
    setMoreOpen(false);
    byId('dlgTitle').textContent = 'Termin bearbeiten';
    byId('fTitle').value = ev.title || '';
    byId('fDate').value = ev.date || selectedIso;
    byId('fEndDate').value = ev.endDate && ev.endDate !== ev.date ? ev.endDate : '';
    syncEndDateMin();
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
    showDialogSafe(byId('eventDlg'));
  }

  // --- Navigation & Touch Swipe ---

  function stepPeriod(delta) {
    if (activeView === 'year') {
      viewYear += delta;
      render();
    } else if (activeView === 'month') {
      viewMonth += delta;
      if (viewMonth < 0) { viewMonth = 11; viewYear--; }
      else if (viewMonth > 11) { viewMonth = 0; viewYear++; }
      render();
    }
  }

  function bindHorizontalSwipe(el, onLeft, onRight) {
    if (!el) return;
    var sx = 0, sy = 0, st = 0;
    el.addEventListener('touchstart', function (e) {
      if (!e.touches || e.touches.length !== 1) return;
      sx = e.touches[0].clientX;
      sy = e.touches[0].clientY;
      st = Date.now();
    }, { passive: true });
    el.addEventListener('touchend', function (e) {
      if (!st || !e.changedTouches || e.changedTouches.length !== 1) return;
      var dx = e.changedTouches[0].clientX - sx;
      var dy = e.changedTouches[0].clientY - sy;
      var dt = Date.now() - st;
      st = 0;
      if (dt < 600 && Math.abs(dx) >= 56 && Math.abs(dx) > Math.abs(dy) * 1.5) {
        if (dx < 0) onLeft();
        else onRight();
      }
    }, { passive: true });
  }

  function bindSheetSwipeDown(el) {
    if (!el) return;
    var sy = 0, st = 0;
    el.addEventListener('touchstart', function (e) {
      if (!e.touches || e.touches.length !== 1) return;
      sy = e.touches[0].clientY;
      st = Date.now();
    }, { passive: true });
    el.addEventListener('touchend', function (e) {
      if (!st || !e.changedTouches || e.changedTouches.length !== 1) return;
      var dy = e.changedTouches[0].clientY - sy;
      var dt = Date.now() - st;
      st = 0;
      if (dt < 500 && dy >= 52) closeDaySheet();
    }, { passive: true });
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

    byId('prevBtn').onclick = function () { stepPeriod(-1); };
    byId('nextBtn').onclick = function () { stepPeriod(1); };
    byId('todayBtn').onclick = function () {
      var t = new Date();
      viewYear = t.getFullYear();
      viewMonth = t.getMonth();
      selectedIso = toIso(t);
      closeDaySheet();
      render(activeView === 'year' ? { scrollToMonth: viewMonth } : null);
    };

    // Clicking the period title zooms out from Month -> Year, or returns from List -> Month
    byId('monthTitle').onclick = function () {
      if (activeView === 'month') setView('year', { scrollToMonth: viewMonth });
      else if (activeView === 'list') setView('month');
    };

    byId('viewYear').onclick = function () { setView('year'); };
    byId('viewMonth').onclick = function () { setView('month'); };
    byId('viewList').onclick = function () { setView('list'); };

    byId('filterToggle').onclick = function () {
      setMoreOpen(false);
      setFiltersOpen(!filtersOpen);
    };

    byId('clearFiltersBtn').onclick = function () {
      activeCategory = '';
      searchQuery = '';
      byId('searchInput').value = '';
      var all = byId('catBar').querySelectorAll('.cat-btn');
      for (var i = 0; i < all.length; i++) all[i].classList.toggle('active', all[i].dataset.cat === '');
      render();
    };

    byId('moreBtn').onclick = function (e) {
      e.stopPropagation();
      setMoreOpen(!moreOpen);
    };

    document.addEventListener('click', function (e) {
      if (!moreOpen) return;
      var wrap = byId('moreMenu').parentNode;
      if (wrap && !wrap.contains(e.target)) setMoreOpen(false);
    });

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

    // Year view controls
    byId('yearNextEvBtn').onclick = function () {
      var iso = this.dataset.iso;
      if (!iso) return;
      var p = parseIsoParts(iso);
      selectYearDay(iso, p.m0, isNarrowSheetMode());
      var card = byId('yearGrid').querySelector('.ym-card[data-month="' + p.m0 + '"]');
      if (card && card.scrollIntoView) card.scrollIntoView({ behavior: 'smooth', block: 'center' });
    };
    byId('yearOpenMonthBtn').onclick = function () {
      var p = parseIsoParts(selectedIso);
      viewYear = p.y;
      openMonthFromYear(p.m0, selectedIso);
    };
    byId('yearAddDayBtn').onclick = function () { openNewModal(selectedIso); };

    // Mobile Day Quick-Sheet controls
    byId('daySheetBg').onclick = closeDaySheet;
    byId('sheetClose').onclick = closeDaySheet;
    byId('sheetOpenMonth').onclick = function () {
      var p = parseIsoParts(selectedIso);
      viewYear = p.y;
      openMonthFromYear(p.m0, selectedIso);
    };
    byId('sheetAddBtn').onclick = function () { openNewModal(selectedIso); };
    bindSheetSwipeDown(byId('sheetGrab'));

    // Month view & FAB controls
    byId('prevDayBtn').onclick = function () { stepSelectedDay(-1); };
    byId('nextDayBtn').onclick = function () { stepSelectedDay(1); };
    byId('newBtn').onclick = function () { openNewModal(selectedIso); };
    byId('fabNew').onclick = function () { openNewModal(selectedIso); };
    byId('addForDayBtn').onclick = function () { openNewModal(selectedIso); };

    // Swipe navigation on Month and Year grids
    bindHorizontalSwipe(byId('daysGrid'), function () { stepPeriod(1); }, function () { stepPeriod(-1); });
    bindHorizontalSwipe(byId('yearGrid'), function () { stepPeriod(1); }, function () { stepPeriod(-1); });

    // Modal handlers
    byId('fAllDay').onchange = syncTimeVisibility;
    byId('fDate').onchange = syncEndDateMin;
    byId('dlgClose').onclick = function () { closeDialogSafe(byId('eventDlg')); };
    byId('cancelBtn').onclick = function () { closeDialogSafe(byId('eventDlg')); };
    byId('eventDlg').addEventListener('click', function (e) {
      if (e.target === byId('eventDlg')) closeDialogSafe(byId('eventDlg'));
    });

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
        var pd = parseIsoParts(payload.date);
        viewYear = pd.y;
        viewMonth = pd.m0;
        render();
        closeDialogSafe(byId('eventDlg'));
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
        closeDialogSafe(byId('eventDlg'));
        showToast('Termin gelöscht');
      }).catch(function (err) {
        showToast(err.message || 'Löschen fehlgeschlagen', true);
      });
    };

    byId('exportBtn').onclick = function () { setMoreOpen(false); };
    byId('importBtn').onclick = function () {
      setMoreOpen(false);
      byId('importInput').click();
    };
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

    // Keyboard shortcuts (desktop power users)
    document.addEventListener('keydown', function (e) {
      if (e.key === 'Escape') {
        if (moreOpen) setMoreOpen(false);
        if (!byId('daySheet').hidden) closeDaySheet();
        return;
      }
      var tag = e.target && e.target.tagName ? e.target.tagName.toLowerCase() : '';
      if (tag === 'input' || tag === 'textarea' || tag === 'select' || e.ctrlKey || e.metaKey || e.altKey) return;
      if (byId('eventDlg').open) return;

      var k = e.key.toLowerCase();
      if (k === 'y' || k === 'j') setView('year');
      else if (k === 'm') setView('month');
      else if (k === 'l') setView('list');
      else if (k === 't' || k === 'h') byId('todayBtn').click();
      else if (k === 'n') openNewModal(selectedIso);
      else if (e.key === 'ArrowLeft' && activeView !== 'list') stepPeriod(-1);
      else if (e.key === 'ArrowRight' && activeView !== 'list') stepPeriod(1);
    });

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
