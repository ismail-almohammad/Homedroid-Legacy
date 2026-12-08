'use strict';

const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const assets = path.join(__dirname, '../app/src/main/assets');
const dashboardHtml = fs.readFileSync(path.join(assets, 'dashboard.html'), 'utf8');
const calHtml = fs.readFileSync(path.join(assets, 'calendar.html'), 'utf8');
const calJs = fs.readFileSync(path.join(assets, 'calendar.js'), 'utf8');
const dropHtml = fs.readFileSync(path.join(assets, 'drop.html'), 'utf8');

test('calendar.html and calendar.js are valid, mobile-ready, and legacy-browser safe', () => {
  assert.doesNotThrow(() => new vm.Script(calJs, {filename: 'calendar.js'}));
  assert.match(calHtml, /<script src="\/calendar\/app\.js" defer><\/script>/);
  assert.match(calHtml, /viewport-fit=cover/);
  assert.match(calHtml, /id="viewYear"/);
  assert.match(calHtml, /id="viewMonth"/);
  assert.match(calHtml, /id="viewList"/);
  assert.match(calHtml, /id="yearPane"/);
  assert.match(calHtml, /id="yearGrid"/);
  assert.match(calHtml, /id="daySheet"/);
  assert.match(calHtml, /id="fabNew"/);
  assert.match(calHtml, /id="filterToggle"/);
  assert.match(calHtml, /id="moreMenu"/);
  assert.match(calHtml, /id="daysGrid"/);
  assert.match(calHtml, /id="eventDlg"/);
  assert.match(calHtml, /id="exportBtn"[^>]*href="\/api\/calendar\/export\.ics"/);
  assert.match(calHtml, /id="importBtn"/);
  assert.match(calHtml, /id="navFiles"/);
  assert.match(calHtml, /href="\/drop\/"/);
  assert.match(calHtml, /href="\/calendar\/"/);
  // Strict CSP: zero inline event handlers or inline scripts in calendar.html
  assert.doesNotMatch(calHtml, /\bonclick\s*=/i);
  assert.doesNotMatch(calHtml, /<script(?![^>]*\bsrc=)/i);
  // Mobile support checks: 16px inputs, responsive breakpoints, mobile dot indicator cascade, bottom-sheet modal
  assert.match(calHtml, /@media\(max-width:640px\)/);
  assert.match(calHtml, /@media\(max-width:560px\)/);
  assert.match(calHtml, /font-size:16px/);
  assert.match(calHtml, /overflow-x:clip/);
  assert.ok(calHtml.indexOf('.cell .dots{display:none}') < calHtml.indexOf('@media(max-width:560px)'),
    'mobile .cell .dots display:flex must come after default display:none');
  // Legacy Android & plain HTTP safety
  assert.doesNotMatch(calJs, /crypto\.randomUUID/);
  assert.doesNotMatch(calJs, /Object\.hasOwn/);
  assert.doesNotMatch(calJs, /\.replaceAll\(/);
  assert.doesNotMatch(calJs, /\.finally\(/);
  assert.match(calJs, /If-None-Match/);
  assert.match(calJs, /X-Homedroid-Request/);
  assert.match(calJs, /buildYearIndex/);
  assert.match(calJs, /bindHorizontalSwipe/);
});

test('calendar.js year indexer matches occursOn across recurrences, leap years, and multi-day spans', () => {
  // Expose internal helpers in a sandboxed VM without mutating calendar.js
  const instrumented = calJs.replace(
    /if \(document\.readyState === 'loading'\)[\s\S]*?\}\)\(\);/,
    'globalThis.__calTest = { setEvents: function(e){ events = e; }, buildYearIndex: buildYearIndex, occursOn: occursOn, buildRangeIndex: buildRangeIndex }; })();'
  );
  const sandbox = {
    window: { innerWidth: 390 },
    location: { hash: '', protocol: 'http:', hostname: '192.168.0.250' },
    document: { readyState: 'complete', addEventListener: () => {} },
    localStorage: { getItem: () => null, setItem: () => {} },
    Date, Math, Number, String, Array, Object, RegExp, encodeURIComponent,
    setTimeout, clearTimeout,
  };
  sandbox.globalThis = sandbox;
  vm.runInNewContext(instrumented, sandbox, {filename: 'calendar.js'});
  const api = sandbox.__calTest;

  const sample = [
    { id: '1', title: 'Urlaub', date: '2026-07-30', endDate: '2026-08-02', allDay: true, category: 'familie', repeat: 'none' },
    { id: '2', title: 'Wocheneinkauf', date: '2026-01-05', endDate: '2026-01-05', allDay: false, startTime: '17:00', category: 'familie', repeat: 'weekly' },
    { id: '3', title: 'Monatsabrechnung', date: '2026-01-31', endDate: '2026-01-31', allDay: true, category: 'arbeit', repeat: 'monthly' },
    { id: '4', title: 'Schaltjahr-Geburtstag', date: '2024-02-29', endDate: '2024-02-29', allDay: true, category: 'geburtstag', repeat: 'yearly' },
  ];
  api.setEvents(sample);

  const idx2026 = api.buildYearIndex(2026);
  // 2026 is not a leap year -> Feb 29 yearly event clamps to 2026-02-28
  assert.ok(idx2026.byDay['2026-02-28'].some(e => e.id === '4'), 'yearly Feb 29 should clamp to Feb 28 in 2026');
  // Monthly 31st clamps to Feb 28, Apr 30, etc. -> 12 monthly occurrences in 2026
  let monthlyHits = 0;
  for (const d of idx2026.sortedDays) {
    if (idx2026.byDay[d].some(e => e.id === '3')) monthlyHits++;
  }
  assert.equal(monthlyHits, 12);
  assert.ok(idx2026.byDay['2026-02-28'].some(e => e.id === '3'));
  assert.ok(idx2026.byDay['2026-04-30'].some(e => e.id === '3'));
  // Multi-day event spans across July/August boundary (4 days)
  for (const d of ['2026-07-30', '2026-07-31', '2026-08-01', '2026-08-02']) {
    assert.ok(idx2026.byDay[d].some(e => e.id === '1'), `expected multi-day span on ${d}`);
  }
  // Weekly Monday event starting Jan 5, 2026 -> 52 Mondays in 2026 (including across DST transitions)
  let weeklyHits = 0;
  for (const d of idx2026.sortedDays) {
    if (idx2026.byDay[d].some(e => e.id === '2')) weeklyHits++;
  }
  assert.equal(weeklyHits, 52);

  // Cross-check EVERY day of 2026 against occursOn() to guarantee 100% parity
  const cursor = new Date(2026, 0, 1);
  while (cursor.getFullYear() === 2026) {
    const iso = `${cursor.getFullYear()}-${String(cursor.getMonth() + 1).padStart(2, '0')}-${String(cursor.getDate()).padStart(2, '0')}`;
    const expectedIds = sample.filter(e => api.occursOn(e, iso)).map(e => e.id).sort();
    const actualIds = Array.from(idx2026.byDay[iso] || []).map(e => e.id).sort();
    assert.deepEqual(actualIds, expectedIds, `mismatch on ${iso}`);
    cursor.setDate(cursor.getDate() + 1);
  }

  // Leap year 2028 check -> Feb 29 lands on exact 2028-02-29
  const idx2028 = api.buildYearIndex(2028);
  assert.ok(idx2028.byDay['2028-02-29'].some(e => e.id === '4'));
  assert.ok(!(idx2028.byDay['2028-02-28'] || []).some(e => e.id === '4'));
});

test('pre-login Apps section and standalone apps contain zero AI-slop copy or gradients', () => {
  const loginSection = dashboardHtml.match(/<div id="loginView"[\s\S]*?<div id="appView"/)[0];
  assert.match(loginSection, /<div class="login-apps-head">Apps<\/div>/);
  assert.match(loginSection, /id="loginCloudLink"[^>]*href="http:\/\/192\.168\.0\.250:8085\/"/);
  assert.match(loginSection, /id="loginDropLink"[^>]*href="\/drop\/"/);
  assert.match(loginSection, /id="loginCalendarLink"[^>]*href="\/calendar\/"/);
  assert.match(loginSection, /Dateien/);
  assert.match(loginSection, /Austausch/);
  assert.match(loginSection, /Kalender/);
  assert.match(dashboardHtml, /id="navCalendarLink"[^>]*href="\/calendar\/"/);

  // Zero AI-slop buzzwords or linear-gradient logos across login Apps, drop, and calendar
  for (const [name, src] of [['login', loginSection], ['drop.html', dropHtml], ['calendar.html', calHtml]]) {
    assert.doesNotMatch(src, /Zero-GC|Stream-Puffer|100\s*%\s*lokal über dein WLAN|Lokaler Schnellzugriff/i, name);
    assert.doesNotMatch(src, /linearGradient|linear-gradient/i, name);
  }
});
