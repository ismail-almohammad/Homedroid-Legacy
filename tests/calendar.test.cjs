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
  assert.match(calHtml, /id="daysGrid"/);
  assert.match(calHtml, /id="eventDlg"/);
  assert.match(calHtml, /id="exportBtn"[^>]*href="\/api\/calendar\/export\.ics"/);
  assert.match(calHtml, /id="importBtn"/);
  assert.match(calHtml, /id="navFiles"/);
  assert.match(calHtml, /href="\/drop\/"/);
  assert.match(calHtml, /href="\/calendar\/"/);
  // Mobile support checks: 16px inputs, responsive breakpoint, mobile dot indicator cascade
  assert.match(calHtml, /@media\(max-width:560px\)/);
  assert.match(calHtml, /font-size:16px/);
  assert.ok(calHtml.indexOf('.cell .dots{display:none}') < calHtml.indexOf('@media(max-width:560px)'),
    'mobile .cell .dots display:flex must come after default display:none');
  // Legacy Android & plain HTTP safety
  assert.doesNotMatch(calJs, /crypto\.randomUUID/);
  assert.doesNotMatch(calJs, /Object\.hasOwn/);
  assert.doesNotMatch(calJs, /\.replaceAll\(/);
  assert.doesNotMatch(calJs, /\.finally\(/);
  assert.match(calJs, /If-None-Match/);
  assert.match(calJs, /X-Homedroid-Request/);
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
