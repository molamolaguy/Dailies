'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const known = require(path.join(__dirname, '../../main/assets/known-games.js'));

test('known games match by host and path prefix', () => {
  assert.equal(known.find('https://www.nytimes.com/games/wordle/index.html').name, 'Wordle');
  assert.equal(known.find('nytimes.com/games/connections').name, 'Connections');
  assert.equal(known.find('https://www.nytimes.com/crosswords'), null);
  assert.equal(known.find('https://nerdlegame.com/').resetZone, 'utc');
  assert.equal(known.find('https://wafflegame.net/daily').name, 'Waffle');
  assert.equal(known.find('https://example.com/'), null);
  assert.equal(known.find('not a url at all %%%'), null);
});

const validZone = (z) => { try { new Intl.DateTimeFormat('en-US', { timeZone: z }); return true; } catch (e) { return false; } };

test('every catalogue entry has a valid schedule', () => {
  for (const e of known.CATALOG) {
    assert.match(e.resetTime, /^\d{2}:\d{2}$/, e.name);
    assert.ok(e.resetZone === 'local' || e.resetZone === 'utc' || validZone(e.resetZone), e.name);
    assert.ok(e.host && !e.host.startsWith('www.'), e.name);
  }
});

test('1.4.0: popular games, including the ones asked for', () => {
  assert.ok(known.CATALOG.length >= 54);
  const keys = new Set();
  for (const e of known.CATALOG) {
    const k = `${e.host}${e.path || ''}`;
    assert.ok(!keys.has(k), `duplicate ${k}`);
    keys.add(k);
    if (e.url) assert.ok(known.find(e.url) && known.find(e.url).name === e.name, `url of ${e.name} matches itself`);
  }
  assert.equal(known.find('https://fe-guess.com/').name, 'FE Guess');
  assert.equal(known.find('https://globle-game.com/game').name, 'Globle');
  assert.equal(known.find('https://krillion.io/').name, 'Krillion · The Daily Dive');
  const nk = known.find('https://n-puzzle.com/en/nintendoku');
  assert.equal(nk.name, 'Nintendoku');
  assert.deepEqual([nk.resetTime, nk.resetZone], ['06:00', 'Europe/Paris']);
  assert.equal(known.find('https://www.linkedin.com/games/queens/').resetZone, 'America/Los_Angeles');
  assert.equal(known.find('https://www.nytimes.com/puzzles/spelling-bee').resetTime, '03:00');
});

test('1.4.0 review: moved sites and sibling games', () => {
  assert.equal(known.find('https://games.oec.world/en/tradle/').name, 'Tradle');
  assert.equal(known.find('https://oec.world/en/tradle').name, 'Tradle');
  assert.equal(known.find('https://www.britannica.com/games/octordle').name, 'Octordle');
  assert.equal(known.find('https://www.britannica.com/games/other'), null);
  // A whole-site entry doesn't cover the site's subdomains (other games).
  assert.equal(known.find('https://mini.nerdlegame.com/'), null);
  assert.equal(known.find('https://nerdlegame.com/').name, 'Nerdle');
  const names = new Set();
  for (const e of known.CATALOG) { assert.ok(!names.has(e.name), `duplicate name ${e.name}`); names.add(e.name); }
});

test('1.8.3: more popular games', () => {
  assert.ok(known.CATALOG.length >= 67);
  assert.equal(known.find('https://www.merriam-webster.com/games/blossom-word-game').name, 'Blossom');
  assert.equal(known.find('https://www.merriam-webster.com/games/blossom-word-game').resetZone, 'America/New_York');
  assert.equal(known.find('https://www.washingtonpost.com/games/keyword/').name, 'Keyword');
  assert.equal(known.find('https://whentaken.com/').verified, true);
  assert.equal(known.find('https://www.sedecordle.com/').maxTries, '21 guesses');
  assert.equal(known.find('https://www.merriam-webster.com/dictionary/game'), null);
});

test('1.9.7: mobile m. URLs match catalogue entries alongside www.', () => {
  assert.equal(known.find('https://m.contexto.me/').name, 'Contexto');
  assert.equal(known.find('https://m.nerdlegame.com/').name, 'Nerdle');
  assert.equal(known.find('https://m.nytimes.com/games/wordle/index.html').name, 'Wordle');
  assert.equal(known.find('http://m.wafflegame.net/daily').name, 'Waffle');
  assert.equal(known.find('https://farflung.game/').name, 'Farflung');
  assert.equal(known.find('https://www.n-puzzle.com/de/nintendoku').name, 'Nintendoku');
});

test('sameGame matches entry aliases and also-links while keeping sibling games separate', () => {
  assert.equal(known.sameGame('https://globle-game.com', 'https://globle-game.com/game'), true);
  assert.equal(known.sameGame('https://octordle.com/', 'https://www.britannica.com/games/octordle'), true);
  assert.equal(known.sameGame('https://n-puzzle.com/nintendoku', 'https://www.n-puzzle.com/de/nintendoku'), true);
  assert.equal(known.sameGame('https://oec.world/en/tradle', 'https://games.oec.world/en/tradle/'), true);
  assert.equal(known.sameGame('https://www.nytimes.com/games/wordle', 'https://www.nytimes.com/games/wordle/index.html'), true);
  // Sibling games on multi-game sites or distinct mode subpaths must NOT match.
  assert.equal(known.sameGame('https://www.nytimes.com/games/wordle', 'https://www.nytimes.com/games/connections'), false);
  assert.equal(known.sameGame('https://www.linkedin.com/games/queens', 'https://www.linkedin.com/games/tango'), false);
  assert.equal(known.sameGame('https://www.puzzmo.com/today', 'https://www.puzzmo.com/play/spelltower'), false);
  assert.equal(known.sameGame('https://framed.wtf/', 'https://framed.wtf/episode'), false);
  assert.equal(known.sameGame('https://octordle.com/', 'https://octordle.com/daily-sequence'), false);
});

test('applyLinkUpdates updates moved URLs, preserves old/new aliases, flags dead entries, and resets cleanly', () => {
  const fe = known.CATALOG.find((e) => e.name === 'FE Guess');
  const globle = known.CATALOG.find((e) => e.name === 'Globle');
  assert.equal(known.entryKey(fe), 'fe-guess.com');
  assert.equal(known.entryKey(globle), 'globle-game.com');

  const applied = known.applyLinkUpdates({
    checkedAt: 1700000000000,
    updates: {
      'fe-guess.com': { status: 'moved', url: 'https://feguess.example/daily' },
      'sedecordle.com': { status: 'dead' }
    }
  });
  assert.equal(applied, 2);
  assert.equal(fe.url, 'https://feguess.example/daily');
  assert.equal(known.find('https://feguess.example/daily').name, 'FE Guess');
  assert.equal(known.find('https://fe-guess.com/').name, 'FE Guess');
  assert.equal(known.sameGame('https://fe-guess.com/', 'https://feguess.example/daily'), true);
  assert.equal(known.CATALOG.find((e) => e.name === 'Sedecordle').dead, true);

  // Applying an empty updates map restores the original bundled catalog cleanly.
  assert.equal(known.applyLinkUpdates({ updates: {} }), 0);
  assert.equal(fe.url, undefined);
  assert.equal(globle.url, 'https://globle-game.com/game');
  assert.equal(known.CATALOG.find((e) => e.name === 'Sedecordle').dead, undefined);
});

test('expanded catalog contains 945+ live games, excludes dead/bogon domains, and KnownGames.search ranks closest matches', () => {
  assert.ok(known.CATALOG.length >= 945, `expected >= 945 catalog entries, got ${known.CATALOG.length}`);
  assert.equal(known.CATALOG.some((e) => e.host === 'moviedle.app'), false);
  assert.equal(known.CATALOG.some((e) => /^0\./.test(e.host)), false);
  assert.equal(known.CATALOG.some((e) => /listdle/i.test(known.entryUrl(e))), false);
  assert.equal(known.CATALOG.some((e) => /\p{Extended_Pictographic}/u.test((e.desc || '') + (e.maxTries || ''))), false);
  assert.equal(known.entryHost({ host: 'www.nytimes.com', url: 'https://m.nytimes.com/games/wordle' }), 'nytimes.com');

  const wordleHits = known.search('wordle', 5);
  assert.ok(wordleHits.length > 0);
  assert.equal(wordleHits[0].name, 'Wordle');

  const globleHits = known.search('globle', 5);
  assert.equal(globleHits[0].name, 'Globle');
  assert.equal(known.entryUrl(globleHits[0]), 'https://globle-game.com/game');

  const feHits = known.search('feguess', 5);
  assert.ok(feHits.some((e) => e.name === 'FE Guess'));

  // Dead entries flagged by background checks are hidden from autocomplete suggestions and deprioritized in find().
  known.applyLinkUpdates({ updates: { 'fe-guess.com': { status: 'dead' } } });
  assert.equal(known.search('fe guess', 10).some((e) => e.name === 'FE Guess'), false);
  known.applyLinkUpdates({ updates: {} });

  // Pathless host updates do NOT clobber sibling entries on multi-game portals like nytimes.com.
  assert.equal(known.applyLinkUpdates({ updates: { 'nytimes.com': { status: 'dead' } } }), 0);
  assert.equal(known.CATALOG.find((e) => e.name === 'Wordle').dead, undefined);
  known.applyLinkUpdates({ updates: {} });

  // 1.16.9: no catalog entry has bogus "0 ..." maxTries scraper artifacts, and multi-path host lookup picks longest prefix.
  assert.equal(known.CATALOG.some((e) => /^0\b/.test(String(e.maxTries || '').trim())), false);
  assert.equal(known.find('https://www.nytimes.com/crosswords/game/mini').name, 'Mini Crossword');
  assert.equal(known.find('https://www.nytimes.com/crosswords/game/daily').name, 'The Crossword');

  // Multi-game portal subpath entries must not accept a redirect to the portal root.
  const wordle = known.CATALOG.find((e) => e.name === 'Wordle');
  const prevWordleUrl = wordle.url;
  const rejected = known.applyLinkUpdates({
    updates: { 'nytimes.com/games/wordle': { status: 'moved', url: 'https://www.nytimes.com/' } }
  });
  assert.equal(rejected, 0);
  assert.equal(wordle.url, prevWordleUrl);
  known.applyLinkUpdates({ updates: {} });
});
