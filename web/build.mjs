#!/usr/bin/env node
/*
 * Builds the Dailies web app into dist-web/ from the same hub the Android app ships
 * (app/src/main/assets), plus the web-only files in web/. No dependencies: `node web/build.mjs`.
 *
 * index.html gets the web app's head tags (manifest, icons, iPhone settings) and web.js / web.css;
 * local file URLs get ?v=<version> so a new deploy never mixes old and new files from a cache.
 */
import { createHash } from 'node:crypto';
import { cpSync, existsSync, mkdirSync, readFileSync, readdirSync, rmSync, writeFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = join(dirname(fileURLToPath(import.meta.url)), '..');
const assets = join(root, 'app/src/main/assets');
const web = join(root, 'web');
const out = resolve(root, process.argv[2] || 'dist-web');

rmSync(out, { recursive: true, force: true });
mkdirSync(join(out, 'fonts'), { recursive: true });
mkdirSync(join(out, 'icons'), { recursive: true });

const copies = [
  [join(assets, 'hub-core.js'), 'hub-core.js'],
  [join(assets, 'hub-ui-helpers.js'), 'hub-ui-helpers.js'],
  [join(assets, 'known-games.js'), 'known-games.js'],
  [join(assets, 'app.css'), 'app.css'],
  [join(web, 'web.js'), 'web.js'],
  [join(web, 'web.css'), 'web.css'],
  [join(web, 'manifest.webmanifest'), 'manifest.webmanifest']
];
for (const f of readdirSync(join(assets, 'fonts'))) copies.push([join(assets, 'fonts', f), `fonts/${f}`]);
for (const f of readdirSync(join(web, 'icons'))) copies.push([join(web, 'icons', f), `icons/${f}`]);
for (const [from, to] of copies) cpSync(from, join(out, to));

let html = readFileSync(join(assets, 'index.html'), 'utf8');
const swSrc = readFileSync(join(web, 'sw.js'), 'utf8');
const hash = createHash('sha256');
hash.update(html);
hash.update(swSrc);
for (const [from] of copies) hash.update(readFileSync(from));
const version = hash.digest('hex').slice(0, 12);
const v = (path) => `${path}?v=${version}`;

const head = [
  '<meta name="theme-color" content="#121118" />',
  '<meta name="description" content="Your daily puzzle games in one place: streaks, results, stats and reset countdowns." />',
  '<meta name="mobile-web-app-capable" content="yes" />',
  '<meta name="apple-mobile-web-app-capable" content="yes" />',
  '<meta name="apple-mobile-web-app-status-bar-style" content="black-translucent" />',
  '<meta name="apple-mobile-web-app-title" content="Dailies" />',
  `<link rel="manifest" href="${v('manifest.webmanifest')}" />`,
  `<link rel="icon" type="image/svg+xml" href="${v('icons/icon.svg')}" />`,
  `<link rel="icon" type="image/png" sizes="192x192" href="${v('icons/icon-192.png')}" />`,
  `<link rel="apple-touch-icon" href="${v('icons/icon-180.png')}" />`,
  `<link rel="stylesheet" href="${v('web.css')}" />`,
  `<script src="${v('web.js')}"></script>`
].map((l) => `  ${l}`).join('\n');

const csp = /(<meta http-equiv="Content-Security-Policy"[^>]*>\r?\n)/;
const viewport = /(<meta name="viewport"[^>]*>\r?\n)/;
if (csp.test(html)) html = html.replace(csp, `$1${head}\n`);
else if (viewport.test(html)) html = html.replace(viewport, `$1${head}\n`);
else throw new Error('index.html: viewport/CSP meta not found');
for (const name of ['app.css', 'hub-core.js', 'hub-ui-helpers.js', 'known-games.js']) {
  const before = html;
  html = html.replace(new RegExp(`(src|href)="${name.replaceAll('.', '\\.')}"`, 'g'), `$1="${v(name)}"`);
  if (html === before) throw new Error(`index.html: no reference to ${name}`);
}
html = html.replace(
  /(<link\b[^>]*?\bhref=["'])(?:\.\/)?(fonts\/[^"'?#]+\.woff2)(["'])/gi,
  (_, pre, p, post) => `${pre}${v(p)}${post}`
);
if (/<title>[^<]*<\/title>/.test(html) === false) throw new Error('index.html: no <title>');
writeFileSync(join(out, 'index.html'), html);

let appCss = readFileSync(join(out, 'app.css'), 'utf8');
appCss = appCss.replace(
  /url\(\s*(['"]?)(?:\.\/)?(fonts\/[^'")\s?#]+\.woff2)\1\s*\)/g,
  (_, q, p) => `url(${q}${v(p)}${q})`
);
writeFileSync(join(out, 'app.css'), appCss);

// The URLs the page really requests: versioned where index.html or app.css links them, plus every
// unversioned manifest icon (including icons/icon-192.png, icon-512.png, maskable-512.png).
const fontFiles = copies.map(([, to]) => to).filter((to) => to.startsWith('fonts/') && to.endsWith('.woff2'));
const versioned = ['app.css', 'hub-core.js', 'hub-ui-helpers.js', 'known-games.js', 'web.js', 'web.css', 'manifest.webmanifest',
  'icons/icon.svg', 'icons/icon-192.png', 'icons/icon-180.png', ...fontFiles];
const manifestIcons = JSON.parse(readFileSync(join(web, 'manifest.webmanifest'), 'utf8')).icons.map((i) => i.src);
const versionedSet = new Set(versioned);
const plain = [...new Set([
  ...copies.map(([, to]) => to).filter((to) => to.startsWith('icons/') && !versionedSet.has(to)),
  ...manifestIcons
])];
const files = ['./', 'index.html', ...versioned.map(v), ...plain];
const sw = swSrc
  .replace('__VERSION__', version)
  .replace('__FILES__', JSON.stringify(files, null, 2));
writeFileSync(join(out, 'sw.js'), sw);
writeFileSync(join(out, '.nojekyll'), '');
if (existsSync(join(out, 'index.html'))) console.log(`Dailies web app ${version} built in ${out} (${copies.length + 2} files)`);
