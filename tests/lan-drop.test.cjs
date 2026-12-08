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

test('drop.html and drop.js are zero-link, multi-device, lightweight and legacy-browser safe', () => {
  assert.doesNotThrow(() => new vm.Script(dropJs, {filename: 'drop.js'}));
  assert.match(dropHtml, /<script src="\/drop\/app\.js" defer><\/script>/);
  assert.match(dropHtml, /id="cloudNavLink"/);
  assert.match(dropHtml, /id="peerGrid"/);
  assert.match(dropHtml, /id="selectAllBtn"/);
  assert.match(dropHtml, /id="dropzone"/);
  // Strictly zero-link UI: no copy-link or share-URL input clutter
  assert.doesNotMatch(dropHtml, /id="copyUrlBtn"/);
  assert.doesNotMatch(dropHtml, /id="shareUrlBox"/);
  // Plain HTTP LAN & legacy Android browser safety
  assert.doesNotMatch(dropJs, /crypto\.randomUUID/);
  assert.doesNotMatch(dropJs, /Object\.hasOwn/);
  assert.doesNotMatch(dropJs, /\.replaceAll\(/);
  assert.doesNotMatch(dropJs, /\.finally\(/);
  assert.match(dropJs, /function readBlobBuffer/);
  assert.match(dropJs, /oniceconnectionstatechange/);
  // Must stay 100% local LAN — never call public STUN/TURN servers
  assert.match(dropJs, /iceServers:\s*\[\s*\]/);
  assert.doesNotMatch(dropJs, /stun:|turn:/i);
  // Logged-in dashboard sidebar also links to SmartHome Cloud and zero-link P2P Drop
  assert.match(dashboardHtml, /id="navCloudLink"/);
  assert.match(dashboardHtml, /id="navDropLink"[^>]*href="\/drop\/"/);
});
