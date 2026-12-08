'use strict';

const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');

const assets = path.join(__dirname, '../app/src/main/assets');
const dashboardHtml = fs.readFileSync(path.join(assets, 'dashboard.html'), 'utf8');
const dropHtml = fs.readFileSync(path.join(assets, 'drop.html'), 'utf8');
const dropJs = fs.readFileSync(path.join(assets, 'drop.js'), 'utf8');

test('dashboard login screen exposes pre-login SmartHome Cloud and P2P Drop quick-access links', () => {
  const loginSection = dashboardHtml.match(/<div id="loginView"[\s\S]*?<div id="appView"/);
  assert.ok(loginSection, 'loginView markup missing');
  const html = loginSection[0];
  assert.match(html, /id="loginQuickAccess"/);
  assert.match(html, /id="loginCloudLink"[^>]*href="http:\/\/192\.168\.0\.250:8085\/"/);
  assert.match(html, /SmartHome Cloud/);
  assert.match(html, /id="loginDropLink"[^>]*href="\/drop\/"/);
  assert.match(html, /P2P Direkt-Tausch/);
  assert.match(dashboardHtml, /loginCloudLink/);
});

test('drop.html and drop.js parse cleanly and avoid plain-HTTP or legacy-Android incompatibilities', () => {
  assert.doesNotThrow(() => new vm.Script(dropJs, {filename: 'drop.js'}));
  assert.match(dropHtml, /<script src="\/drop\/app\.js" defer><\/script>/);
  assert.match(dropHtml, /id="cloudNavLink"/);
  assert.match(dropHtml, /id="peerGrid"/);
  assert.match(dropHtml, /id="dropzone"/);
  // Plain HTTP LAN pages must not depend on HTTPS-only crypto.randomUUID or newer ES2022 Object.hasOwn
  assert.doesNotMatch(dropJs, /crypto\.randomUUID/);
  assert.doesNotMatch(dropJs, /Object\.hasOwn/);
  assert.doesNotMatch(dropJs, /\.replaceAll\(/);
  // Must stay 100% local LAN — never call public STUN/TURN servers
  assert.match(dropJs, /iceServers:\s*\[\s*\]/);
  assert.doesNotMatch(dropJs, /stun:|turn:/i);
});
