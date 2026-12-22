// Unit tests for app/src/main/assets/hub-core.js. Run with:  node --test app/src/test/js
'use strict';
const test = require('node:test');
const assert = require('node:assert/strict');
const path = require('node:path');
const fs = require('node:fs');

const core = require(path.join(__dirname, '../../main/assets/hub-core.js'));
const cases = JSON.parse(fs.readFileSync(path.join(__dirname, '../resources/schedule_cases.json'), 'utf8'));

function inZone(tz, fn) {
  const prev = process.env.TZ;
  process.env.TZ = tz;
  try { return fn(); } finally { process.env.TZ = prev; }
}

test('cycle keys match the shared Kotlin/JS fixtures', () => {
  for (const c of cases.cycleKey) {
    const key = inZone(c.tz, () => core.getCycleDateKey(c.resetTime, c.resetZone, new Date(c.now)));
    assert.equal(key, c.expect, c.note);
  }
});

test('ms until next reset match the shared fixtures', () => {
  for (const c of cases.msUntilNextReset) {
    const ms = inZone(c.tz, () => core.getMsUntilNextReset(c.resetTime, c.resetZone, new Date(c.now)));
    assert.equal(ms, c.expect, c.note);
  }
});

test('a UTC reset shows the right local time on both sides of a DST change', () => {
  inZone('America/New_York', () => {
    const winter = core.getLocalResetHourMinute('00:00', 'utc', new Date('2026-01-15T12:00:00Z'));
    const summer = core.getLocalResetHourMinute('00:00', 'utc', new Date('2026-07-15T12:00:00Z'));
    assert.deepEqual(winter, { hour: 19, minute: 0 });
    assert.deepEqual(summer, { hour: 20, minute: 0 });
  });
});

test('scheduleKeyShift maps flattened local times onto UTC days', () => {
  inZone('America/New_York', () => {
    const ref = new Date('2026-01-15T12:00:00Z');
    assert.equal(core.scheduleKeyShift({ resetTime: '19:00', resetZone: 'local' }, { resetTime: '00:00', resetZone: 'utc' }, ref), 1);
  });
  inZone('Europe/Berlin', () => {
    const ref = new Date('2026-01-15T12:00:00Z');
    assert.equal(core.scheduleKeyShift({ resetTime: '01:00', resetZone: 'local' }, { resetTime: '00:00', resetZone: 'utc' }, ref), 0);
  });
});

test('streaks and totals come from dayHistory', () => {
  inZone('UTC', () => {
    const now = new Date('2026-03-10T12:00:00Z');
    const game = {
      resetTime: '00:00', resetZone: 'utc', status: 'ready',
      dayHistory: {
        '2026-03-01': 'completed', '2026-03-02': 'completed', '2026-03-03': 'completed',
        '2026-03-04': 'missed',
        '2026-03-08': 'completed', '2026-03-09': 'completed'
      }
    };
    core.recomputeGameStatsFromHistory(game, now);
    assert.equal(game.streak, 2, 'yesterday + day before, today still open');
    assert.equal(game.bestStreak, 3);
    assert.equal(game.totalPlayed, 6);
    assert.equal(game.totalWon, 5);
    assert.equal(game.status, 'ready');

    game.dayHistory['2026-03-10'] = 'completed';
    core.recomputeGameStatsFromHistory(game, now);
    assert.equal(game.streak, 3);
    assert.equal(game.status, 'completed');
  });
});

test('history is never pruned, even with years of days', () => {
  inZone('UTC', () => {
    const dayHistory = {};
    for (let i = 0; i < 3000; i++) dayHistory[core.addDaysToCycleKey('2018-01-01', i)] = 'completed';
    const game = { resetTime: '00:00', resetZone: 'utc', dayHistory };
    core.recomputeGameStatsFromHistory(game, new Date('2026-03-10T12:00:00Z'));
    assert.equal(Object.keys(game.dayHistory).length, 3000);
    assert.equal(game.totalWon, 3000);
  });
});

test('shiftDayHistory and cleanDayHistory', () => {
  assert.deepEqual(core.shiftDayHistory({ '2026-02-28': 'completed', bad: 'x' }, 1), { '2026-03-01': 'completed' });
  assert.deepEqual(core.cleanDayHistory({ '2026-01-01': 'completed', '2026-01-02': 'weird', nope: 'missed' }), { '2026-01-01': 'completed' });
});

test('indexHistoryLogs finds rows by game id or legacy name', () => {
  const idx = core.indexHistoryLogs([
    { date: '2026-01-01', gameId: 'a', outcome: 'Completed' },
    { date: '2026-01-02', gameName: 'Legacy', outcome: 'Missed' }
  ]);
  assert.equal(idx.get('a|2026-01-01').outcome, 'Completed');
  assert.equal(idx.get('name:Legacy|2026-01-02').outcome, 'Missed');
});

test('looksLikeShareResult accepts share grids and rejects ordinary clipboard text', () => {
  const g = { name: 'FE Guess', url: 'https://fe-guess.com/' };
  assert.equal(core.looksLikeShareResult('Wordle 1,234 3/6\n\n⬛🟨⬛⬛⬛\n🟩🟩🟩🟩🟩', g), true);
  assert.equal(core.looksLikeShareResult('I got FE Guess in 4!', g), true);
  assert.equal(core.looksLikeShareResult('https://fe-guess.com/ daily', g), true);
  assert.equal(core.looksLikeShareResult('Puzzle #88\n4/8', g), true);
  assert.equal(core.looksLikeShareResult('buy milk and eggs', g), false);
  assert.equal(core.looksLikeShareResult('meeting at 3/4 pm', g), false);
  assert.equal(core.looksLikeShareResult('', g), false);
});

test('named zones: stored as found, displayed in local time', () => {
  assert.equal(core.normalizeZone('America/New_York'), 'America/New_York');
  assert.equal(core.normalizeZone('Etc/UTC'), 'utc');
  assert.equal(core.normalizeZone('Not/AZone'), 'local');
  assert.equal(core.normalizeZone(''), 'local');
  inZone('Europe/London', () => {
    // 9 AM Eastern is 2 PM in London in January, 1 PM in the 3 weeks the US is on DST and the UK isn't.
    assert.deepEqual(core.getLocalResetHourMinute('09:00', 'America/New_York', new Date('2026-01-15T00:00:00Z')), { hour: 14, minute: 0 });
    assert.deepEqual(core.getLocalResetHourMinute('09:00', 'America/New_York', new Date('2026-03-15T00:00:00Z')), { hour: 13, minute: 0 });
  });
  assert.equal(core.zoneLabel('America/Los_Angeles'), 'Los Angeles time');
});

test('strict share detection matches the shared Kotlin/JS fixtures', () => {
  const sc = JSON.parse(fs.readFileSync(path.join(__dirname, '../resources/share_cases.json'), 'utf8'));
  for (const c of sc.cases) {
    const game = { name: c.name || sc.game.name, url: c.url || sc.game.url };
    assert.equal(core.isStrictShareResult(c.text, game), c.strict, JSON.stringify(c.text));
  }
});

test('stats follow history down again (undo / relabel), keeping a legacy baseline', () => {
  inZone('UTC', () => {
    const now = new Date('2026-03-10T12:00:00Z');
    const g = { resetTime: '00:00', resetZone: 'utc', dayHistory: { '2026-03-08': 'completed', '2026-03-09': 'completed' } };
    core.recomputeGameStatsFromHistory(g, now);
    g.dayHistory['2026-03-10'] = 'completed'; core.recomputeGameStatsFromHistory(g, now);
    assert.deepEqual([g.streak, g.bestStreak, g.totalPlayed, g.totalWon], [3, 3, 3, 3]);
    delete g.dayHistory['2026-03-10']; core.recomputeGameStatsFromHistory(g, now);
    assert.deepEqual([g.streak, g.bestStreak, g.totalPlayed, g.totalWon], [2, 2, 2, 2]);
    g.dayHistory['2026-03-09'] = 'missed'; core.recomputeGameStatsFromHistory(g, now);
    assert.deepEqual([g.streak, g.totalPlayed, g.totalWon], [0, 2, 1]);
    // Legacy counters from before day history existed are kept as a baseline.
    const old = { resetTime: '00:00', resetZone: 'utc', totalPlayed: 40, totalWon: 30, bestStreak: 12, dayHistory: { '2026-03-09': 'completed' } };
    core.recomputeGameStatsFromHistory(old, now);
    assert.deepEqual([old.totalPlayed, old.totalWon, old.bestStreak], [40, 30, 12]);
    old.dayHistory['2026-03-10'] = 'completed'; core.recomputeGameStatsFromHistory(old, now);
    assert.deepEqual([old.totalPlayed, old.totalWon], [41, 31]);
  });
});

test('uniqueId never loops and skips taken suffixes', () => {
  const seen = new Set(['a-2', 'a', 'a-3']);
  assert.equal(core.uniqueId('a', seen), 'a-4');
  assert.equal(core.uniqueId('b', seen), 'b');
});

test('zone ids are canonicalised to the spelling Java accepts', () => {
  assert.equal(core.normalizeZone('america/new_york'), 'America/New_York');
  assert.equal(core.normalizeZone('EUROPE/LONDON'), 'Europe/London');
});

test('scheduleKeyShift keeps plays on the most-overlapping day when a wrong reset is corrected', () => {
  inZone('America/New_York', () => {
    // "00:00 local" corrected to "00:00 UTC" (7 PM New York): the old Nov 8 local day overlaps the
    // Nov 8 UTC puzzle for 19 of its 24 hours, so history must not move.
    const ref = new Date('2026-11-09T01:00:00Z'); // 8 PM New York, after the UTC reset
    assert.equal(core.scheduleKeyShift({ resetTime: '00:00', resetZone: 'local' }, { resetTime: '00:00', resetZone: 'utc' }, ref), 0);
    assert.equal(core.scheduleKeyShift({ resetTime: '00:00', resetZone: 'local' }, { resetTime: '09:00', resetZone: 'local' }, ref), 0);
    // Same instant, different label still shifts exactly.
    assert.equal(core.scheduleKeyShift({ resetTime: '19:00', resetZone: 'local' }, { resetTime: '00:00', resetZone: 'utc' }, ref), 1);
  });
});

test('isFailedShareResult spots unsolved results', () => {
  const failed = [
    'Wordle 1,238 X/6\n\n⬛🟨⬛⬛⬛\n⬛⬛⬛⬛⬛',
    'Wordle 1,238 x/6*',
    'Framed #900\n🎥 🟥 🟥 🟥 🟥 🟥 🟥\nNext time!',
    'Framed #1234\n🎥 🟥 🟥 🟥 🟥 🟥 🟥\n\nhttps://framed.wtf',
    'Connections\nPuzzle #500\n🟨🟩🟨🟨\n🟦🟦🟪🟦\n🟩🟨🟩🟩\n🟪🟪🟦🟪',
    'Better luck tomorrow — Globle #12'
  ];
  const solved = [
    'Wordle 1,238 3/6\n\n⬛🟨⬛⬛⬛\n🟩🟩🟩🟩🟩',
    'Connections\nPuzzle #500\n🟨🟩🟨🟨\n🟨🟨🟨🟨\n🟩🟩🟩🟩\n🟦🟦🟦🟦\n🟪🟪🟪🟪',
    'Nerdle 900 4/6 nerdlegame.com',
    'Framed #1234\n🎥 🟥 🟥 🟩 ⬛ ⬛ ⬛',
    'Travle #400 +2\n✅✅🟧✅',
    'Box 4x/6 tiles',
    ''
  ];
  failed.forEach((t) => assert.equal(core.isFailedShareResult(t), true, t));
  solved.forEach((t) => assert.equal(core.isFailedShareResult(t), false, t));
});

test('scoreStats: win rate and average (1.1.0)', () => {
  const rows = [
    { outcome: 'Completed', score: 'Wordle 1,234 3/6\n⬛🟩🟩🟩🟩' },
    { outcome: 'Completed', score: '4/6' },
    { outcome: 'Missed', score: 'Wordle 1,235 X/6' },
    { outcome: 'Completed', score: '' },
    { outcome: 'Completed', score: 'Nerdle 2/6' },
    { outcome: 'Completed', score: '7/6' }
  ];
  const st = core.scoreStats(rows);
  assert.equal(st.played, 6);
  assert.equal(st.won, 5);
  assert.equal(st.winRate, 83);
  assert.equal(st.max, 6);
  assert.equal(st.avg, 3);
  assert.equal(st.dist, undefined); // 1.3.0: no distribution any more
  // Free-form scores: win rate only.
  const plain = core.scoreStats([{ outcome: 'Completed', score: '2,450 pts' }, { outcome: 'Missed', score: '' }]);
  assert.equal(plain.winRate, 50);
  assert.equal(plain.avg, null);
  assert.equal(core.scoreStats([]).winRate, null);
  assert.equal(core.scoreStats(null).played, 0);
});

test('1.2.0: play times, records, achievements and monthly recap', () => {
  assert.equal(core.formatDuration(65000), '1m 05s');
  assert.equal(core.formatDuration(42000), '42s');
  assert.equal(core.formatDuration(3780000), '1h 03m');
  assert.deepEqual(core.parseScore('Wordle 1,600 X/6'), { n: null, max: 6, fail: true });
  assert.equal(core.parseScore('no score'), null);

  const rows = [
    { outcome: 'Completed', score: '4/6', timeMs: 180000, streak: 3 },
    { outcome: 'Completed', score: '3/6', timeMs: 120000, streak: 4 },
    { outcome: 'Missed', score: 'X/6', streak: 0 }
  ];
  const st = core.scoreStats(rows);
  assert.equal(st.fastestMs, 120000);
  assert.equal(st.avgMs, 150000);

  const rec = core.newRecords(rows, { outcome: 'Completed', score: '2/6', timeMs: 90000, streak: 5 }, 4);
  assert.deepEqual(rec.map((r) => r.kind), ['score', 'time', 'streak']);
  assert.equal(rec[0].value, '2/6');
  assert.deepEqual(core.newRecords([], { outcome: 'Completed', score: '2/6', timeMs: 1000, streak: 1 }, 0), [], 'a first solve is not a record');
  assert.deepEqual(core.newRecords(rows, { outcome: 'Missed', score: 'X/6' }, 4), []);
  assert.deepEqual(core.personalBests(rows, 4), { bestScore: '3/6', bestKind: 'guesses', fastestMs: 120000, bestStreak: 4 });

  const day = (n) => `2026-11-${String(n).padStart(2, '0')}`;
  const hist = (from, to, skip) => { const h = {}; for (let d = from; d <= to; d++) h[day(d)] = d === skip ? 'missed' : 'completed'; return h; };
  const games = [{ id: 'a', dayHistory: hist(1, 9) }, { id: 'b', dayHistory: hist(3, 9, 5) }];
  // b is eligible from the 3rd and missed the 5th, so the best all-solved run is the 6th-9th (4 days)
  assert.equal(core.perfectRun(games), 4);
  assert.equal(core.perfectRun([{ id: 'a', dayHistory: hist(1, 9) }]), 9);

  const logs = [];
  for (let d = 1; d <= 9; d++) logs.push({ date: day(d), gameId: 'a', gameName: 'Wordle', outcome: 'Completed', score: d === 2 ? '2/6' : '4/6', streak: d, timeMs: d === 3 ? 50000 : 0 });
  const ach = core.computeAchievements([{ id: 'a', bestStreak: 9, dayHistory: hist(1, 9) }], logs);
  const earned = ach.filter((a) => a.earned).map((a) => a.id);
  // 2/6 on the 2nd beat the 4/6 before it: a personal best.
  assert.deepEqual(earned.sort(), ['first', 'lucky', 'perfectWeek', 'records', 'roll', 'speed']);
  assert.equal(ach.find((a) => a.id === 'started').next.progress, 9);

  const recap = core.monthlyRecap(logs.concat([{ date: '2026-10-31', gameName: 'Wordle', outcome: 'Completed', score: '1/6' }]), 2026, 10);
  assert.equal(recap.results, 9);
  assert.equal(recap.winRate, 100);
  assert.equal(recap.bestStreak, 9);
  assert.deepEqual(recap.bestResult, { game: 'Wordle', score: '2/6' });
  assert.deepEqual(recap.topGame, { name: 'Wordle', count: 9 });
  assert.equal(recap.timeMs, 50000);
  assert.equal(core.monthlyRecap([], 2026, 10).winRate, null);
});

test('extractResultText keeps the result lines of recognised screenshot text', () => {
  const ocr = '9:41\nWordle\nStatistics\n42\nPlayed\n95\nWin %\nWordle 1,234 3/6\nNext Wordle\n04:12:33\nShare';
  const out = core.extractResultText(ocr);
  assert.ok(out.includes('Wordle 1,234 3/6'));
  assert.ok(!out.includes('Statistics'));
  assert.equal(core.extractResultText(''), '');
  assert.equal(core.extractResultText('just\nsome\nwords'), 'just\nsome\nwords');
});

test('1.3.0: times, points and counts are scored like with like', () => {
  const v = (t) => core.parseResultValue(t);
  assert.deepEqual([v('Wordle 1,234 3/6').kind, v('Wordle 1,234 3/6').label], ['guesses', '3/6']);
  assert.equal(v('Wordle 1,235 X/6'), null);
  assert.deepEqual([v('Mini 1:42').kind, v('Mini 1:42').ms], ['time', 102000]);
  assert.equal(v('Solved in 1m 05s').ms, 65000);
  assert.equal(v('Queens #300 ⏱️ 42s').label, '0:42');
  assert.equal(v('Played at 9:14 AM'), null); // a clock time, not a score
  assert.deepEqual([v('Contexto #812 - 45 guesses').kind, v('Contexto #812 - 45 guesses').n], ['count', 45]);
  assert.deepEqual([v('Score: 2,450').kind, v('Score: 2,450').value, v('Score: 2,450').label], ['points', 2450, '2,450 pts']);
  assert.equal(v('Dove 4,250m').label, '4,250m');
  const kr = v('Krillion #117 🦐\n60\n\n⬛⬛🫧🫧🫧🐟⬛');
  assert.deepEqual([kr.kind, kr.value, kr.label], ['points', 60, '60']); // not the puzzle number
  // Noillirk: sub-1000m altitudes ("520m") and bare scores must record as numeric scores, never as minutes/time.
  const n1 = v('Noillirk 🎈 Daily #47 · 520m\n🟨🟥🟥🟧🟩🟦⬜');
  assert.deepEqual([n1.kind, n1.value, n1.label], ['points', 520, '520m']);
  const n2 = v('Noillirk #47\n440\nTime: 1:12');
  assert.deepEqual([n2.kind, n2.value, n2.label], ['points', 440, '440']);
  const n3 = v('Noillirk 🎈 Classic · 9,394m\n🟨🟨🟥🟥🟧🟩🟦');
  assert.deepEqual([n3.kind, n3.value, n3.label], ['points', 9394, '9,394m']);
  assert.deepEqual([v('Strands #200\n🔵🟡').kind, v('Strands #200\n🔵🟡').n, v('Strands #200\n🔵🟡').label], ['count', 0, '0 hints']);

  // Points: higher is better; times: lower is better.
  const pts = [{ outcome: 'Completed', score: 'Krillion #117\n60' }, { outcome: 'Completed', score: 'Krillion #118\n85' },
    { outcome: 'Missed', score: 'Krillion #119\n99' }, { outcome: 'Completed', score: 'Krillion #120\n40' }];
  assert.equal(core.personalBests(pts, 0).bestScore, '85');
  assert.equal(core.scoreStats(pts).avgText, '61.7');
  assert.deepEqual(core.newRecords(pts, { outcome: 'Completed', score: 'Krillion #121\n90' }, 0).map((r) => r.value), ['90']);
  assert.deepEqual(core.newRecords(pts, { outcome: 'Completed', score: 'Krillion #121\n70' }, 0), []);
  const times = [{ outcome: 'Completed', score: 'Mini 1:42' }, { outcome: 'Completed', score: 'Mini 0:58' }];
  assert.equal(core.personalBests(times, 0).bestScore, '0:58');
  assert.equal(core.scoreStats(times).scoreKind, 'time');
  assert.equal(core.scoreStats(times).avgText, '1:20');
  assert.deepEqual(core.newRecords(times, { outcome: 'Completed', score: 'Mini 0:45' }, 0).map((r) => r.value), ['0:45']);
  // Guess scores keep working as before.
  assert.equal(core.personalBests([{ outcome: 'Completed', score: '4/6' }, { outcome: 'Completed', score: '2/6' }], 0).bestScore, '2/6');
});

test('1.4.0: puzzle numbers and auto-detected reset times', () => {
  assert.equal(core.puzzleNumber('Krillion #117 🦐\n60'), 117);
  assert.equal(core.puzzleNumber('Wordle 1,234 3/6\n🟩🟩'), 1234);
  assert.equal(core.puzzleNumber('Nerdle 123 3/6'), 123);
  assert.equal(core.puzzleNumber('Connections\nPuzzle #512'), 512);
  assert.equal(core.puzzleNumber('Score: 2,450'), null);
  assert.equal(core.puzzleNumber('Mini 1:42'), null);
  assert.equal(core.puzzleNumber('Dove 4,250m'), null);

  const row = (n, iso) => ({ score: `Krillion #${n}`, loggedAt: Date.parse(iso) });
  // Really resets at midnight New York time (05:00 UTC in November); set up as midnight UTC.
  const ny = [row(100, '2026-11-02T02:00:00Z'), row(101, '2026-11-02T06:00:00Z'), row(101, '2026-11-02T23:00:00Z'),
    row(102, '2026-11-03T05:30:00Z'), row(102, '2026-11-04T04:30:00Z'), row(103, '2026-11-04T06:00:00Z')];
  assert.deepEqual(core.suggestResetTime(ny, { resetTime: '00:00', resetZone: 'utc' }), { resetTime: '00:00', resetZone: 'America/New_York' });
  // Already right: nothing to suggest.
  assert.equal(core.suggestResetTime(ny, { resetTime: '00:00', resetZone: 'America/New_York' }), null);
  // Too little evidence, or rows from before 1.4.0 without a logged time.
  assert.equal(core.suggestResetTime(ny.slice(0, 2), { resetTime: '00:00', resetZone: 'utc' }), null);
  assert.equal(core.suggestResetTime(ny.map((r) => ({ score: r.score })), { resetTime: '00:00', resetZone: 'utc' }), null);
  // Ambiguous (many midnights fit, none local or UTC): wait for more results.
  const wide = [row(100, '2026-11-01T10:00:00Z'), row(101, '2026-11-01T21:00:00Z'), row(102, '2026-11-03T08:00:00Z'), row(103, '2026-11-03T22:00:00Z')];
  assert.equal(core.suggestResetTime(wide, { resetTime: '00:00', resetZone: 'utc' }), null);
});

test('1.4.0 review: reset suggestions only when unambiguous', () => {
  const at = (iso) => Date.parse(iso);
  const row = (n, iso) => ({ score: `Game #${n} 3/6`, loggedAt: at(iso) });
  // Configured right (midnight New York), one result logged just after the reset with yesterday's number.
  const late = [row(1000, '2026-06-15T02:00:00Z'), row(1001, '2026-06-16T02:05:00Z'), row(1001, '2026-06-16T04:02:00Z'),
    row(1002, '2026-06-17T01:00:00Z'), row(1003, '2026-06-18T02:00:00Z')];
  assert.equal(core.suggestResetTime(late, { resetTime: '00:00', resetZone: 'America/New_York' }), null);
  // An old (archive) puzzle among the rows.
  const archive = [row(1000, '2026-06-15T12:00:00Z'), row(1001, '2026-06-16T12:00:00Z'), row(700, '2026-06-16T13:00:00Z'),
    row(1002, '2026-06-17T12:00:00Z'), row(1003, '2026-06-18T12:00:00Z')];
  assert.equal(core.suggestResetTime(archive, { resetTime: '00:00', resetZone: 'utc' }), null);
  // Wrong, but the results only narrow it to "some time in the evening": wait.
  const vague = [row(1000, '2026-06-15T15:00:00Z'), row(1001, '2026-06-16T22:00:00Z'), row(1001, '2026-06-17T14:00:00Z'),
    row(1002, '2026-06-17T23:30:00Z'), row(1003, '2026-06-18T23:00:00Z')];
  assert.equal(core.suggestResetTime(vague, { resetTime: '00:00', resetZone: 'America/New_York' }), null);
});

test('1.4.0 review: changing the schedule keeps a just-logged result on its day', () => {
  const now = new Date('2026-10-30T05:00:00Z'); // 14:00 in Tokyo
  const from = { resetTime: '00:00', resetZone: 'America/New_York' };
  const to = { resetTime: '00:00', resetZone: 'Asia/Tokyo' };
  const hist = { '2026-10-27': 'completed', '2026-10-28': 'completed', '2026-10-29': 'completed', '2026-10-30': 'completed' };
  const rows = [{ date: '2026-10-30', outcome: 'Completed', loggedAt: now.getTime() - 60000 }, { date: '2026-10-29', outcome: 'Completed' }];
  const out = core.rescheduleDays(hist, rows, from, to, now);
  const today = core.getCycleDateKey(to.resetTime, to.resetZone, now);
  assert.equal(out.dates[0], today);
  assert.ok(Object.keys(out.dayHistory).every((k) => k <= today), JSON.stringify(out.dayHistory));
  assert.equal(out.dayHistory[today], 'completed');
});

test('1.4.0 review: score parsing', () => {
  const p = (t) => { const v = core.parseResultValue(t); return v ? `${v.kind} ${v.label}` : null; };
  assert.equal(p('1h 3m'), 'time 1:03:00');
  assert.equal(p('58m'), 'time 58:00');
  assert.equal(p('Krillion dive 4,250m'), 'points 4,250m');
  assert.equal(p('Squaredle 11/13:\n📖 42/42 words'), null);
  assert.equal(p('TimeGuessr #890 38,412/50,000'), 'points 38,412 pts');
  assert.equal(p('12.5 pts'), 'points 12.5 pts');
  assert.equal(p('-50 pts'), 'points -50 pts');
  assert.equal(p('High score: 900 Score: 100'), 'points 100 pts');
  assert.equal(p('putt.day #210 ⛳\n3 strokes'), 'count 3 strokes');
  assert.equal(p('FE Guess 512 - guessed in 4'), 'count 4 guesses');
  assert.equal(core.formatClock(Infinity), '0:00');
  assert.equal(core.puzzleNumber('I solved Clues by Sam, Nov 13th 2026 (Hard) in 05:12'), null);
  assert.equal(core.puzzleNumber('Moviedle #2026-11-13'), null);
  assert.equal(core.isFailedShareResult('Daily Quordle 1389\n🟥🟥\n6️⃣4️⃣'), true);
  assert.equal(core.isFailedShareResult('I failed to resist: Wordle 1,234 3/6'), false);
});

test('1.5.0: two-tier achievements, old badges carried over', () => {
  assert.equal(core.ACHIEVEMENTS.length, 19);
  assert.equal(core.ALL_TIER_KEYS.length, 38);
  assert.deepEqual(core.migrateAchievementKeys(['first', 'solves100', 'streak365', 'speed', 'roll#2', 'future#1', 42]).sort(),
    ['centurion#1', 'centurion#2', 'first#1', 'future#1', 'roll#2', 'speed#1', 'started#1', 'started#2'].sort());

  const day = (n) => `2026-11-${String(n).padStart(2, '0')}`;
  // Midnight-UTC game: one solve 10 min after the reset, one 20 min before the next.
  const g = { id: 'a', name: 'A', resetTime: '00:00', resetZone: 'utc', bestStreak: 3,
    dayHistory: { [day(2)]: 'missed', [day(3)]: 'completed', [day(4)]: 'completed', [day(7)]: 'completed', [day(8)]: 'completed' } };
  const rows = [
    { gameId: 'a', date: day(3), outcome: 'Completed', score: 'A #3 1/6', loggedAt: Date.parse('2026-11-03T00:10:00Z'), timeMs: 15000 },
    { gameId: 'a', date: day(4), outcome: 'Completed', score: 'A #4 3/6', loggedAt: Date.parse('2026-11-04T23:40:00Z') }
  ];
  const m = core.achievementMetrics([g], rows);
  assert.equal(m.early, 1);
  assert.equal(m.late, 1);
  assert.equal(m.holeInOne, 1);
  assert.equal(m.lucky, 1);
  assert.equal(m.bounces, 1);
  assert.equal(m.weekends, 1, 'Sat 7th and Sun 8th');
  assert.equal(m.fastest, 15000);
  const ach = core.computeAchievements([g], rows);
  const speed = ach.find((a) => a.id === 'speed');
  assert.equal(speed.tier, 2, 'under 20 seconds');
  assert.deepEqual(speed.keys, ['speed#1', 'speed#2']);
  assert.equal(speed.next, null);
  const first = ach.find((a) => a.id === 'first');
  assert.equal(first.tier, 1);
  assert.deepEqual(first.next, { desc: 'Solve a puzzle in 5 different games', progress: 1, target: 5, below: false, unit: '' });
  assert.deepEqual(first.tierList.map((t) => t.earned), [true, false]);
  // Marathon counts whole hours (rounded), not milliseconds.
  const marathon = core.computeAchievements([{ id: 'a' }], [{ gameId: 'a', date: '2026-11-01', outcome: 'Completed', score: 'x', timeMs: 3.6 * 3600000 }])
    .find((x) => x.id === 'marathon');
  assert.deepEqual([marathon.next.progress, marathon.next.target, marathon.next.unit], [4, 10, 'hours']);
  // Clean sweep needs at least 3 games, all solved on the day.
  const three = ['a', 'b', 'c'].map((id) => ({ id, dayHistory: { [day(1)]: 'completed', [day(2)]: id === 'c' ? 'missed' : 'completed' } }));
  assert.equal(core.achievementMetrics(three, []).sweeps, 1);
});

// ---- 1.6.0 ----
const H = core;
test('weekBounds: Monday to Sunday', () => {
  assert.deepStrictEqual(H.weekBounds('2026-11-13'), { from: '2026-11-09', to: '2026-11-15' });
  assert.deepStrictEqual(H.weekBounds('2026-11-15'), { from: '2026-11-09', to: '2026-11-15' });
  assert.deepStrictEqual(H.weekBounds('2026-11-16'), { from: '2026-11-16', to: '2026-11-22' });
  assert.deepStrictEqual(H.weekBounds('2027-01-01'), { from: '2026-12-28', to: '2027-01-03' });
});

test('periodRecap and recapChange: a week compared with the one before', () => {
  const logs = [
    { date: '2026-11-10', gameName: 'Wordle', outcome: 'Completed', score: 'Wordle 1 3/6', streak: 4 },
    { date: '2026-11-11', gameName: 'Wordle', outcome: 'Completed', score: 'Wordle 2 2/6', streak: 5 },
    { date: '2026-11-11', gameName: 'Strands', outcome: 'Missed', score: '', streak: 0 },
    { date: '2026-11-12', gameName: 'Strands', outcome: 'Completed', score: '', streak: 1 },
    { date: '2026-11-03', gameName: 'Wordle', outcome: 'Completed', score: 'Wordle 0 4/6', streak: 2 },
    { date: '2026-11-08', gameName: 'Wordle', outcome: 'Missed', score: 'X/6', streak: 0 }
  ];
  const r = H.periodRecap(logs, '2026-11-09', '2026-11-15');
  assert.strictEqual(r.results, 4);
  assert.strictEqual(r.solved, 3);
  assert.strictEqual(r.winRate, 75);
  assert.strictEqual(r.games, 2);
  assert.strictEqual(r.days, 3);
  assert.deepStrictEqual(r.bestGame, { name: 'Wordle', solved: 2, results: 2 });
  assert.deepStrictEqual(r.bestResult, { game: 'Wordle', score: '2/6' });
  const prev = H.periodRecap(logs, '2026-11-02', '2026-11-08');
  assert.deepStrictEqual(H.recapChange(r, prev), { solved: 2, winRate: 25 });
  assert.strictEqual(H.recapChange(r, H.periodRecap([], '2026-01-01', '2026-01-07')), null);
  // The monthly recap is the same thing for a month.
  assert.strictEqual(H.monthlyRecap(logs, 2026, 10).results, 6);
});

test('toughDays: much worse than usual, at most the worst 15%', () => {
  const rows = [3, 4, 4, 5, 4, 3, 6, 4, 4, 4].map((n, i) => ({ date: `2026-11-${String(i + 1).padStart(2, '0')}`, outcome: 'Completed', score: `Wordle 1 ${n}/6` }));
  const t = H.toughDays(rows);
  assert.deepStrictEqual([...t.keys()], ['2026-11-07']);
  assert.deepStrictEqual(t.get('2026-11-07'), { label: '6/6', typical: '4/6' });
  // Too few results: nothing is tough yet.
  assert.strictEqual(H.toughDays(rows.slice(0, 4)).size, 0);
  // Times: 1.75x the usual and at least 30 s slower.
  const timed = ['1:00', '1:05', '0:58', '1:02', '3:40', '1:01'].map((t2, i) => ({ date: `2026-10-0${i + 1}`, outcome: 'Completed', score: `Mini ${t2}` }));
  assert.deepStrictEqual([...H.toughDays(timed).keys()], ['2026-10-05']);
  // Points: half the usual or less.
  const pts = [800, 820, 790, 300, 810, 805].map((p, i) => ({ date: `2026-09-0${i + 1}`, outcome: 'Completed', score: `Score: ${p}` }));
  assert.deepStrictEqual([...H.toughDays(pts).keys()], ['2026-09-04']);
});

test('sortGames: custom, A-Z, next reset and least played (ties keep the custom order)', () => {
  const games = [{ name: 'wordle', t: 3, p: 10 }, { name: 'Connections', t: 1, p: 2 }, { name: 'bandle', t: 3, p: 2 }];
  const names = (l) => l.map((g) => g.name);
  const opts = { msUntilReset: (g) => g.t, playCount: (g) => g.p };
  assert.deepStrictEqual(names(H.sortGames(games, 'custom', opts)), ['wordle', 'Connections', 'bandle']);
  assert.deepStrictEqual(names(H.sortGames(games, 'alpha', opts)), ['bandle', 'Connections', 'wordle']);
  assert.deepStrictEqual(names(H.sortGames(games, 'reset', opts)), ['Connections', 'wordle', 'bandle']);
  assert.deepStrictEqual(names(H.sortGames(games, 'least', opts)), ['Connections', 'bandle', 'wordle']);
  assert.deepStrictEqual(names(H.sortGames(games, 'nonsense', opts)), ['wordle', 'Connections', 'bandle']);
});

test('combinedShareText: heading, results, names added where missing, grids optional', () => {
  const entries = [
    { name: 'Wordle', outcome: 'completed', text: 'Wordle 1,234 3/6\n\n⬛🟨⬛⬛⬛\n🟩🟩🟩🟩🟩' },
    { name: 'Krillion', url: 'https://krillion.io/daily', outcome: 'completed', text: '60' },
    { name: 'Strands', outcome: 'missed', text: '' }
  ];
  const withGrids = H.combinedShareText(entries, { dateLabel: 'Fri 13 Nov', total: 4 });
  assert.ok(withGrids.startsWith('Dailies · Fri 13 Nov — 2/4 solved\n\n'));
  assert.ok(withGrids.includes('🟩🟩🟩🟩🟩'));
  assert.ok(withGrids.includes('✓ Krillion\n60'));
  assert.ok(withGrids.endsWith('✗ Strands'));
  const noGrids = H.combinedShareText(entries, { dateLabel: 'Fri 13 Nov', total: 4, grids: false });
  assert.ok(!noGrids.includes('🟩'));
  assert.ok(noGrids.includes('Wordle 1,234 3/6\n\n───────────\n\n✓ Krillion'));
  // A spacer between games, not after the heading or at the end.
  assert.strictEqual(withGrids.split('───────────').length - 1, 2);
  assert.ok(withGrids.includes('🟩🟩🟩🟩🟩\n\n───────────\n\n✓ Krillion\n60\n\n───────────\n\n✗ Strands'));
  assert.ok(H.isGridLine('🟩🟩⬛⬛⬛'));
  assert.ok(H.isGridLine('1️⃣ 2️⃣'));
  assert.ok(!H.isGridLine('60'));
  assert.ok(!H.isGridLine('Wordle 3/6 🟩'));
});

test('recheckChanges: only real, stated changes; known games, learned formats and declined ones left alone', () => {
  const games = [
    { id: 'a', name: 'Kinda Hard', url: 'https://kindahard.golf/', icon: 'https://kindahard.golf/old.png', desc: 'Golf puzzle.', resetTime: '00:00', resetZone: 'local', maxTries: 'Daily Puzzle', category: 'Custom Daily' },
    { id: 'b', name: 'My Wordle', url: 'https://www.nytimes.com/games/wordle/index.html', icon: '🟩', desc: '', resetTime: '00:00', resetZone: 'local', maxTries: '6 guesses', category: 'Word & Association' },
    { id: 'c', name: 'Bandle', url: 'https://bandle.app/', icon: '🎵', desc: 'Guess the song', resetTime: '00:00', resetZone: 'UTC', maxTries: 'Fewest tries', category: 'Movies & Media' },
    { id: 'd', name: 'Moved', url: 'https://old-site.example/', icon: 'https://old-site.example/i.png', desc: 'A daily puzzle game.', resetTime: '00:00', resetZone: 'local', maxTries: 'Daily Puzzle', category: 'Custom Daily' }
  ];
  const parsed = (p) => Object.assign({ name: '', description: '', faviconUrl: '', resetTime: '00:00', resetZone: 'local', timeFound: false, zoneFound: false, metricType: '', par: 0, category: '' }, p);
  const results = [
    { id: 'a', url: 'https://kindahard.golf/', finalUrl: 'https://kindahard.golf/', parsed: parsed({ name: 'Kinda Hard Golf', description: 'A daily mini golf puzzle game.', faviconUrl: 'https://kindahard.golf/new.png', resetTime: '05:00', resetZone: 'UTC', timeFound: true, zoneFound: true, metricType: 'tries', par: 6, category: 'Trivia' }) },
    { id: 'b', url: 'https://www.nytimes.com/games/wordle/index.html', finalUrl: 'https://www.nytimes.com/games/wordle/index.html', parsed: parsed({ name: 'Wordle', timeFound: true, resetTime: '03:00' }) },
    // Bandle: a learned score format and an emoji icon stay; a reset time the page doesn't state isn't suggested.
    { id: 'c', url: 'https://bandle.app/', finalUrl: 'https://bandle.app/', parsed: parsed({ name: 'bandle', description: 'Guess the song', faviconUrl: 'https://bandle.app/x.png', resetTime: '07:00', metricType: 'tries', par: 6 }) },
    // A name made up from the address is no news; the site moved to a new host.
    { id: 'd', url: 'https://old-site.example/', finalUrl: 'https://new-site.example/play', parsed: parsed({ name: 'New Site', description: 'A daily puzzle game.' }) },
    { id: 'zz', url: 'https://gone.example/', parsed: parsed({ name: 'Gone' }) }
  ];
  const isKnown = (u) => /nytimes\.com/.test(u);
  const category = (c) => (c === 'Trivia' ? 'Gaming & RPG' : 'Custom Daily');
  const out = H.recheckChanges(games, results, { isKnown, category });
  assert.deepStrictEqual(out.map((x) => x.id), ['a', 'd']);
  const a = out[0].changes;
  assert.deepStrictEqual(a.map((c) => c.field), ['name', 'desc', 'icon', 'reset', 'maxTries', 'category']);
  assert.deepStrictEqual(a.find((c) => c.field === 'reset').to, { time: '05:00', zone: H.normalizeZone('UTC') });
  assert.strictEqual(a.find((c) => c.field === 'maxTries').to, '6 guesses');
  assert.strictEqual(a.find((c) => c.field === 'category').to, 'Gaming & RPG');
  assert.deepStrictEqual(out[1].changes, [{ field: 'url', from: 'https://old-site.example/', to: 'https://new-site.example/play' }]);
  // Declined suggestions aren't made again (but a different new value is).
  const declined = { a: { name: 'Kinda Hard Golf', reset: H.recheckKey({ time: '05:00', zone: H.normalizeZone('UTC') }), desc: 'something else' } };
  const again = H.recheckChanges(games, results, { isKnown, category, declined });
  assert.deepStrictEqual(again[0].changes.map((c) => c.field), ['desc', 'icon', 'maxTries', 'category']);
  // A link edited since the pass: that result no longer applies.
  const edited = games.map((g) => (g.id === 'a' ? Object.assign({}, g, { url: 'https://kindahard.golf/daily' }) : g));
  assert.deepStrictEqual(H.recheckChanges(edited, results, { isKnown, category }).map((x) => x.id), ['d']);
  assert.deepStrictEqual(H.recheckChanges([], null), []);
});

test('themeTokens: readable tones from a seed, in and out of gamut', () => {
  const hex = /^#[0-9A-F]{6}$/;
  for (const seed of ['#1E88C8', '#2E8B57', '#F06A3C', '#D9467A', '#FF0000', '#00FF00', '#808080', '#000000', '#FFFFFF']) {
    for (const light of [false, true]) {
      const t = H.themeTokens(seed, light);
      ['--md-surface', '--md-primary', '--md-on-primary', '--md-primary-container', '--md-on-primary-container', '--md-tertiary'].forEach((k) => assert.match(t[k], hex, `${seed} ${k}`));
      const lum = (h) => H.hexToOklch(h).L;
      // Text on the primary colour and on the container stays far apart in lightness.
      assert.ok(Math.abs(lum(t['--md-primary']) - lum(t['--md-on-primary'])) > 0.4, `${seed} ${light} primary contrast`);
      assert.ok(Math.abs(lum(t['--md-primary-container']) - lum(t['--md-on-primary-container'])) > 0.45, `${seed} ${light} container contrast`);
      assert.ok(light ? lum(t['--md-surface']) > 0.95 : lum(t['--md-surface']) < 0.2);
    }
  }
  assert.strictEqual(H.themeTokens('blue', false), null);
  // Round trip.
  const o = H.hexToOklch('#1E88C8');
  assert.strictEqual(H.oklchToHex(o.L, o.C, o.H), '#1E88C8');
});

// ---- 1.7.0 ----
test('secret achievements: what each measures', () => {
  const at = (y, m, d, h, mi) => new Date(y, m - 1, d, h, mi).getTime();
  const games = [{ id: 'w', name: 'Wordle', resetTime: '00:00', resetZone: 'local' }, { id: 'c', name: 'C', resetTime: '00:00', resetZone: 'local' }];
  const row = (id, date, loggedAt, score, timeMs) => ({ gameId: id, date, outcome: 'Completed', score, loggedAt, timeMs });
  const logs = [
    row('w', '2026-11-14', at(2026, 11, 14, 0, 3), 'Wordle 6/6', 3600000),
    row('c', '2026-11-14', at(2026, 11, 14, 3, 10), 'C 4/4', 3700000),
    row('w', '2026-11-13', at(2026, 11, 13, 12, 0), 'Wordle 3/6', 1000)
  ];
  const m = H.secretMetrics(games, logs);
  assert.strictEqual(m.firstInLine, 1);
  assert.strictEqual(m.nightShift, 1);
  assert.strictEqual(m.clutch, 2);
  assert.strictEqual(m.dawnPatrol, 2);
  assert.strictEqual(m.deepDive, 7300000);
  const s = H.computeSecrets(games, logs);
  assert.deepStrictEqual(s.filter((x) => x.earned).map((x) => x.id).sort(), ['deepDive', 'firstInLine', 'nightShift'].sort());
  // Five secrets since the daily challenge (and its "Challenger" secret) was removed in 1.8.2.
  assert.strictEqual(H.SECRET_KEYS.length, 5);
  assert.ok(!H.SECRET_KEYS.includes('secret:challenger'));
  assert.strictEqual(H.pickChallenge, undefined);
  // Secret keys survive the achievement-key migration (backups).
  assert.deepStrictEqual(H.migrateAchievementKeys(['secret:clutch', 'roll#1', 'bogus']), ['secret:clutch', 'roll#1']);
});


// ---- 1.8.3 ----
test('learnScoreFormat: guesses with their maximum, times, points, counts; unsure is null', () => {
  const rows = (scores) => scores.map((score, i) => ({ score, loggedAt: 1000 + i }));
  assert.deepStrictEqual(H.learnScoreFormat(rows(['Wordle 1,234 3/6', 'Wordle 1,235 X/6', 'Wordle 1,236 5/6'])), { kind: 'guesses', label: '6 guesses' });
  assert.deepStrictEqual(H.learnScoreFormat(rows(['Mini 0:42', 'Mini 1:05', 'Solved in 0:58'])), { kind: 'time', label: 'Fastest time' });
  assert.deepStrictEqual(H.learnScoreFormat(rows(['Score 4,250 pts', '3,900 points', '5,100 pts'])), { kind: 'points', label: 'Most points' });
  assert.deepStrictEqual(H.learnScoreFormat(rows(['Solved in 14 moves', '12 moves', '19 moves'])), { kind: 'count', label: 'Fewest moves' });
  // Too few, or mixed.
  assert.strictEqual(H.learnScoreFormat(rows(['3/6', '4/6'])), null);
  assert.strictEqual(H.learnScoreFormat(rows(['3/6', '1:05', '400 pts', '12 moves'])), null);
  // Unreadable results don't count.
  assert.strictEqual(H.learnScoreFormat(rows(['', 'Auto-marked missed', 'nice'])), null);
});

test('isGenericScoreFormat: what the app filled in, not what the user typed', () => {
  ['', 'Daily Puzzle', '6 guesses', '60s target', '100 pts', 'Fastest time', 'Fewest moves'].forEach((t) => assert.ok(H.isGenericScoreFormat(t), t));
  ['4 mistakes', 'Find all theme words', 'Under 2 minutes', 'Fewest guesses please'].forEach((t) => assert.ok(!H.isGenericScoreFormat(t), t));
});

test('the same game behind a different link is recognised (1.8.13, tightened)', () => {
  const known = require(path.join(__dirname, '../../main/assets/known-games.js'));
  const games = [
    { id: 'w', name: 'Wordle', url: 'https://www.nytimes.com/games/wordle/index.html' },
    { id: 'g', name: 'Globle', url: 'https://globle-game.com/game' },
    { id: 'k', name: 'Krillion', url: 'https://krillion.io/play' },
    { id: 'n', name: 'Noillirk', url: 'https://noillirk.com/' },
    { id: 'c', name: 'Costcodle', url: 'https://costcodle.com', altUrls: ['https://www.costcodle.com/game'] },
    { id: 'o', name: 'Octordle', url: 'https://octordle.com/' },
    { id: 'mc', name: 'Mini Crossword', url: 'https://www.nytimes.com/crosswords/game/mini' },
    { id: 's', name: 'NYT Sudoku', url: 'https://www.nytimes.com/puzzles/sudoku' },
    { id: 'l', name: 'LoLdle - Classic', url: 'https://loldle.net/classic' },
    { id: 'e', name: 'Mini Game', url: 'https://puzzles.example/mini', embeds: ['https://minigame.example/play'] },
    { id: 'a', name: 'Old One', url: 'https://archived.example/', archived: true }
  ];
  const find = (c, opts) => {
    const r = core.findSameGame(c, games, Object.assign({ sameKnownGame: known.sameGame }, opts || {}));
    return r ? `${r.game.id} ${r.reason}${r.sure ? '!' : ''}` : 'none';
  };
  // The same page however it's written: blocked.
  assert.equal(find({ url: 'https://nytimes.com/games/wordle/' }), 'w same!');
  assert.equal(find({ url: 'http://m.nytimes.com/games/wordle?ref=x#top' }), 'w same!');
  assert.equal(find({ url: 'https://www.nytimes.com/games/wordle/play' }), 'w same!');
  // Entry/menu pages above or below the game (globle-game.com vs /game, krillion.io vs /play vs /play/today): blocked.
  assert.equal(find({ url: 'https://globle-game.com' }), 'g same!');
  assert.equal(find({ url: 'https://www.globle-game.com/' }), 'g same!');
  assert.equal(find({ url: 'https://krillion.io' }), 'k same!');
  assert.equal(find({ url: 'https://krillion.io/play/today' }), 'k same!');
  // Catalogue cross-domain aliases (octordle.com vs britannica.com/games/octordle): blocked.
  assert.equal(find({ url: 'https://www.britannica.com/games/octordle' }), 'o same!');
  // A link that leads to the game's page, and one of a game's other links: blocked.
  assert.equal(find({ url: 'https://short.example/abc', finalUrl: 'https://noillirk.com' }), 'n redirect!');
  assert.equal(find({ url: 'https://costcodle.com/game/' }), 'c same!');
  // Another site with the game in a frame, and the game's own page showing this one: blocked.
  assert.equal(find({ url: 'https://other.example/wordle', embeds: ['https://www.nytimes.com/games/wordle/index.html?x=1'] }), 'w embedded!');
  assert.equal(find({ url: 'https://minigame.example/play/' }), 'e embedded!');
  // Mirror or portal site carrying the same unique game brand name: blocked.
  assert.equal(find({ url: 'https://wordlegame.example/', name: 'Wordle - The Original Word Game' }), 'w name!');
  assert.equal(find({ url: 'https://mystery-portal.example/', name: 'Noillirk' }), 'n name!');
  // Non-entry subpage without matching title: asked; includeArchived finds archived games.
  assert.equal(find({ url: 'https://noillirk.com/custom-room' }), 'n menu');
  assert.equal(find({ url: 'https://archived.example/' }), 'none');
  assert.equal(find({ url: 'https://archived.example/play' }, { includeArchived: true }), 'a same!');
  // Different games on the same multi-game site (NYT Games, LoLdle modes, Globle Capitals, Daily Crossword vs Mini, another Sudoku site): allowed!
  assert.equal(find({ url: 'https://www.nytimes.com/games/connections', name: 'Connections' }), 'none');
  assert.equal(find({ url: 'https://www.nytimes.com/games/strands', name: 'Strands' }), 'none');
  assert.equal(find({ url: 'https://www.nytimes.com/crosswords/game/daily', name: 'The Crossword' }), 'none');
  assert.equal(find({ url: 'https://globle-capitals.com/game', name: 'Globle: Capitals' }), 'none');
  assert.equal(find({ url: 'https://loldle.net/quote', name: 'LoLdle - Quote' }), 'none');
  assert.equal(find({ url: 'https://sudoku-daily.example/', name: 'Daily Sudoku' }), 'none');
  assert.equal(find({ url: 'https://other.example/', name: 'Daily Game' }), 'none');
  assert.equal(core.gameNameKey('The NYT Wordle - Play Online'), 'wordle');
  assert.equal(core.gameNameKey('Krillion | The Daily Dive'), 'krillion');
  assert.equal(core.gameNameKey('LoLdle - Quote'), 'loldlequote');
});

test('1.9.4: singular swap/click/step share score groups with plural forms', () => {
  for (const [sing, plur, group] of [
    ['Solved in 1 step', 'Solved in 4 steps', 'c:steps'],
    ['Won in 1 swap', 'Won in 3 swaps', 'c:swaps'],
    ['Done in 1 click', 'Done in 5 clicks', 'c:clicks']
  ]) {
    const a = core.parseResultValue(sing);
    const b = core.parseResultValue(plur);
    assert.ok(a && b, `${sing} / ${plur}`);
    assert.equal(a.group, group);
    assert.equal(b.group, group);
    assert.equal(a.group, b.group);
    // Personal record compares 1 step against earlier 4 steps in the same group.
    const recs = core.newRecords([{ outcome: 'Completed', score: plur }], { outcome: 'Completed', score: sing }, 0);
    assert.ok(recs.some((r) => r.kind === 'score'), `record for ${sing}`);
  }
});

test('1.9.4: POINTS_OF_RE accepts 1-2 digit numerators like 0/50,000 and 50/50,000', () => {
  const zero = core.parseResultValue('TimeGuessr #890 0/50,000');
  assert.ok(zero);
  assert.equal(zero.kind, 'points');
  assert.equal(zero.value, 0);
  assert.equal(zero.group, 'p:pts');

  const fifty = core.parseResultValue('TimeGuessr #891 50/50,000');
  assert.ok(fifty);
  assert.equal(fifty.kind, 'points');
  assert.equal(fifty.value, 50);
  assert.equal(fifty.group, 'p:pts');

  // Ordinary small fractions like dates or guess scores are unaffected.
  assert.equal(core.parseResultValue('Wordle 3/6').kind, 'guesses');
  assert.equal(core.parseResultValue('Played on 12/31'), null);
});

test('1.9.4: suggestResetTime succeeds across DST spring-forward and fall-back transitions', () => {
  const row = (n, iso) => ({ score: `Daily #${n}`, loggedAt: Date.parse(iso) });
  // America/New_York springs forward on 2026-03-08 at 02:00 EST (07:00Z):
  // midnight reset moves from 05:00Z (2026-03-08) to 04:00Z (2026-03-09), inverting constant-DAY_MS lo/hi.
  const springForward = [
    row(100, '2026-03-07T04:45:00Z'), // 23:45 EST Mar 6 (15m before EST midnight)
    row(101, '2026-03-07T05:15:00Z'), // 00:15 EST Mar 7
    row(102, '2026-03-08T05:15:00Z'), // 00:15 EST Mar 8 (before 2am spring-forward)
    row(102, '2026-03-09T03:45:00Z'), // 23:45 EDT Mar 8 (15m before EDT midnight)
    row(103, '2026-03-09T04:15:00Z'), // 00:15 EDT Mar 9 (inverts constant-DAY_MS lo/hi against Mar 7 04:45Z)
    row(104, '2026-03-10T04:20:00Z')  // 00:20 EDT Mar 10 (ensures >= 2 days span)
  ];
  assert.deepEqual(
    core.suggestResetTime(springForward, { resetTime: '00:00', resetZone: 'utc' }),
    { resetTime: '00:00', resetZone: 'America/New_York' }
  );

  // America/New_York falls back on 2026-11-01 at 02:00 EDT (06:00Z):
  // midnight reset moves from 04:00Z (2026-11-01) to 05:00Z (2026-11-02), widening constant-DAY_MS [lo, hi] > 90m.
  const fallBack = [
    row(200, '2026-10-31T03:30:00Z'), // 23:30 EDT Oct 30 (30m before EDT midnight)
    row(201, '2026-10-31T04:20:00Z'), // 00:20 EDT Oct 31
    row(202, '2026-11-01T04:20:00Z'), // 00:20 EDT Nov 1 (before 2am fall-back)
    row(202, '2026-11-02T04:30:00Z'), // 23:30 EST Nov 1 (30m before EST midnight)
    row(203, '2026-11-02T05:30:00Z')  // 00:30 EST Nov 2 (30m after EST midnight)
  ];
  assert.deepEqual(
    core.suggestResetTime(fallBack, { resetTime: '00:00', resetZone: 'utc' }),
    { resetTime: '00:00', resetZone: 'America/New_York' }
  );
});

test('1.9.4: achievementMetrics, scoreStats, personalBests, newRecords, secretMetrics, and periodRecap handle >100k rows without RangeError', () => {
  const N = 120000;
  const rows = new Array(N);
  for (let i = 0; i < N; i++) {
    rows[i] = {
      gameId: 'g1',
      gameName: 'Wordle',
      date: '2026-11-10',
      outcome: 'Completed',
      score: i === 50000 ? '2/6' : '4/6',
      streak: i === 75000 ? 42 : 1,
      timeMs: i === 60000 ? 15000 : 45000,
      loggedAt: Date.UTC(2026, 10, 10, 12, 0, 0)
    };
  }
  const games = [{ id: 'g1', name: 'Wordle', resetTime: '00:00', resetZone: 'utc', streak: 1, bestStreak: 10, dayHistory: {} }];

  const stats = core.scoreStats(rows);
  assert.equal(stats.won, N);
  assert.equal(stats.fastestMs, 15000);

  const pb = core.personalBests(rows, 42);
  assert.equal(pb.bestScore, '2/6');
  assert.equal(pb.fastestMs, 15000);

  const recs = core.newRecords(rows, { outcome: 'Completed', score: '1/6', timeMs: 10000, streak: 50 }, 42);
  assert.deepEqual(recs.map((r) => r.kind), ['score', 'time', 'streak']);

  const metrics = core.achievementMetrics(games, rows);
  assert.equal(metrics.solves, N);
  assert.equal(metrics.streak, 42);
  assert.equal(metrics.fastest, 15000);

  const secrets = core.secretMetrics(games, rows);
  assert.equal(secrets.deepDive, (N - 1) * 45000 + 15000);

  const recap = core.periodRecap(rows, '2026-11-01', '2026-11-30');
  assert.equal(recap.results, N);
  assert.equal(recap.bestStreak, 42);
});

test('1.9.4: periodRecap groups renamed games by gameId without splitting stats', () => {
  const logs = [
    { gameId: 'g-wordle', gameName: 'Wordle Old', date: '2026-11-09', outcome: 'Completed', score: '3/6', streak: 1 },
    { gameId: 'g-wordle', gameName: 'Wordle Old', date: '2026-11-10', outcome: 'Missed', score: '', streak: 0 },
    { gameId: 'g-wordle', gameName: 'Wordle Renamed', date: '2026-11-11', outcome: 'Completed', score: '2/6', streak: 1 }
  ];
  const r = core.periodRecap(logs, '2026-11-09', '2026-11-15');
  assert.equal(r.games, 1);
  assert.deepEqual(r.topGame, { name: 'Wordle Renamed', count: 3 });
  assert.deepEqual(r.bestGame, { name: 'Wordle Renamed', solved: 2, results: 3 });
});

test('THEME_PRESETS all produce valid dark and light theme tokens', () => {
  const keys = Object.keys(core.THEME_PRESETS);
  assert.ok(keys.length >= 11, `expected >= 11 presets, got ${keys.length}`);
  for (const k of keys) {
    const dark = core.themeTokens(core.THEME_PRESETS[k], false);
    const light = core.themeTokens(core.THEME_PRESETS[k], true);
    assert.ok(dark && /^#[0-9A-F]{6}$/.test(dark['--md-primary']), `valid dark primary for ${k}`);
    assert.ok(light && /^#[0-9A-F]{6}$/.test(light['--md-primary']), `valid light primary for ${k}`);
  }
});

test('pickDailyTheme is deterministic for a date and avoids repeating yesterday', () => {
  const pool = ['iris', ...Object.keys(core.THEME_PRESETS), 'gold', 'ruby'];
  assert.equal(core.pickDailyTheme('2026-11-22', pool), core.pickDailyTheme('2026-11-22', pool));
  let prev = null;
  const seen = new Set();
  for (let i = 0; i < 60; i++) {
    const k = core.addDaysToCycleKey('2026-11-01', i);
    const picked = core.pickDailyTheme(k, pool);
    assert.ok(pool.includes(picked));
    if (prev !== null) assert.notEqual(picked, prev, `repeated ${picked} on ${k}`);
    prev = picked;
    seen.add(picked);
  }
  assert.ok(seen.size >= 8, `expected variety across 60 days, got ${seen.size}`);
  assert.equal(core.pickDailyTheme('2026-11-22', []), 'iris');
  assert.equal(core.pickDailyTheme('2026-11-22', ['ocean']), 'ocean');
});

test('1.9.7: recomputeGameStatsFromHistory resets stale status to ready when today has no outcome', () => {
  inZone('UTC', () => {
    const now = new Date('2026-03-10T12:00:00Z');
    const game = {
      resetTime: '00:00', resetZone: 'utc', status: 'completed',
      dayHistory: { '2026-03-09': 'completed' }
    };
    core.recomputeGameStatsFromHistory(game, now);
    assert.equal(game.status, 'ready');
    assert.equal(game.streak, 1);

    game.status = 'missed';
    core.recomputeGameStatsFromHistory(game, now);
    assert.equal(game.status, 'ready');
  });
});

test('1.9.7: parseScore, parseResultValue, and isFailedShareResult handle large denominators, 0/N, dates, words/clues, and higher-is-better grids', () => {
  // Larger denominators (Sedecordle 18/21, Duotrigordle 35/37).
  assert.deepEqual(core.parseScore('Sedecordle #100 18/21'), { n: 18, max: 21, fail: false });
  assert.deepEqual(core.parseScore('Duotrigordle #100 35/37'), { n: 35, max: 37, fail: false });
  assert.equal(core.parseResultValue('Sedecordle #100 18/21').label, '18/21');
  assert.equal(core.parseResultValue('Duotrigordle #100 35/37').label, '35/37');
  assert.equal(core.isFailedShareResult('Sedecordle #100 18/21'), false);

  // Leading date patterns stripped before fraction/score matching; POINTS_OF_RE checked before parseScore.
  const tg = core.parseResultValue('TimeGuessr #540 38,456/50,000\nPlayed 11/13');
  assert.deepEqual([tg.kind, tg.label], ['points', '38,456 pts']);
  const mini = core.parseResultValue('Played 11/13 - Mini 0:42');
  assert.deepEqual([mini.kind, mini.label], ['time', '0:42']);
  const fullDate = core.parseResultValue('Played on 11/13/2026 - Mini 0:42');
  assert.deepEqual([fullDate.kind, fullDate.label], ['time', '0:42']);

  // COUNT_RE handles words and clues before GUESSED_IN_RE.
  const lb = core.parseResultValue('Letter Boxed\nSolved in 3 words');
  assert.deepEqual([lb.kind, lb.unit, lb.label], ['count', 'words', '3 words']);
  const pp = core.parseResultValue('Pinpoint #540\nSolved in 3 clues');
  assert.deepEqual([pp.kind, pp.unit, pp.label], ['count', 'clues', '3 clues']);

  // 0/N in ordinary guess-based games -> failed/missed (but 0/50,000 points is not).
  assert.deepEqual(core.parseScore('Wordle #1234 0/6'), { n: null, max: 6, fail: true });
  assert.equal(core.parseResultValue('Wordle #1234 0/6'), null);
  assert.equal(core.isFailedShareResult('Wordle #1234 0/6'), true);
  assert.equal(core.isFailedShareResult('TimeGuessr #890 0/50,000'), false);
  assert.equal(core.parseScore('TimeGuessr #890 0/50,000'), null);

  // Higher-is-better fraction games (Waffle, GeoGrid, PokeDoku, Immaculate Grid, Score: N/M).
  assert.deepEqual(core.parseScore('GeoGrid 🌍\nScore: 0/9'), { n: 0, max: 9, fail: false });
  assert.equal(core.isFailedShareResult('GeoGrid 🌍\nScore: 0/9'), false);
  const gg0 = core.parseResultValue('GeoGrid 🌍\nScore: 0/9');
  assert.deepEqual([gg0.kind, gg0.group, gg0.rank, gg0.label], ['points', 'hi:9', -0, '0/9']);
  const gg7 = core.parseResultValue('GeoGrid 🌍\nScore: 7/9');
  assert.deepEqual([gg7.kind, gg7.group, gg7.rank, gg7.label], ['points', 'hi:9', -7, '7/9']);
  assert.equal(core.personalBests([
    { outcome: 'Completed', score: 'GeoGrid 🌍\nScore: 4/9' },
    { outcome: 'Completed', score: 'GeoGrid 🌍\nScore: 8/9' }
  ], 0).bestScore, '8/9');
  assert.equal(core.personalBests([
    { outcome: 'Completed', score: '#waffle1390 2/5\nwafflegame.net' },
    { outcome: 'Completed', score: '#waffle1390 5/5\nwafflegame.net' }
  ], 0).bestScore, '5/5');
  assert.deepEqual(core.parseScore('#waffle1390 0/5\nwafflegame.net'), { n: 0, max: 5, fail: false });
  assert.equal(core.isFailedShareResult('#waffle1390 0/5\nwafflegame.net'), false);
  assert.equal(core.isFailedShareResult('#waffle1390 X/5'), true);

  // Localized and standard failure phrases.
  for (const phrase of [
    'Wordle #1200 You lost!',
    'Game over - Framed #900',
    'Wordle #1200 Perdiste',
    'Has perdido hoy',
    'Sutomo: perdu!',
    'Verloren heute',
    'Leider nicht erraten',
    'Hai perso',
    'Você não conseguiu'
  ]) {
    assert.equal(core.isFailedShareResult(phrase), true, phrase);
  }
  assert.equal(core.isFailedShareResult('Wordle #1200 3/6\n🟩🟩🟩🟩🟩'), false);
});

test('1.9.7: dominantScores breaks ties in favor of the most recent result', () => {
  // Chronological newest-first order in state.historyLogs.
  const rowsNewestFirst = [
    { outcome: 'Completed', date: '2026-11-12', loggedAt: 2000, score: 'Score: 850' },
    { outcome: 'Completed', date: '2026-11-11', loggedAt: 1000, score: 'Mini 1:05' }
  ];
  assert.equal(core.dominantScores(rowsNewestFirst).group, 'p:pts');

  // Even when passed oldest-first, date/loggedAt picks the genuinely most recent result.
  const rowsOldestFirst = [
    { outcome: 'Completed', date: '2026-11-11', loggedAt: 1000, score: 'Mini 1:05' },
    { outcome: 'Completed', date: '2026-11-12', loggedAt: 2000, score: 'Score: 850' }
  ];
  assert.equal(core.dominantScores(rowsOldestFirst).group, 'p:pts');

  // Ties without explicit dates still pick index 0 (newest-first).
  const rowsNoDate = [
    { outcome: 'Completed', score: 'Score: 850' },
    { outcome: 'Completed', score: 'Mini 1:05' }
  ];
  assert.equal(core.dominantScores(rowsNoDate).group, 'p:pts');
});

test('1.9.7: weekBounds returns null on malformed keys, CRLF + mentionsGameExplicitly, recheckChanges m./Daily Game', () => {
  assert.equal(core.weekBounds('bad'), null);
  assert.equal(core.weekBounds(''), null);
  assert.equal(core.weekBounds('2026-13-45'), null);
  assert.deepStrictEqual(core.weekBounds('2026-11-13'), { from: '2026-11-09', to: '2026-11-15' });

  // CRLF handling and mentionsGameExplicitly
  assert.equal(core.isStrictShareResult('Wordle 1,612 3/6\r\n\r\n⬛🟨⬛⬛⬛\r\n🟩🟩🟩🟩🟩', { name: 'Wordle', url: 'https://nytimes.com/games/wordle' }), true);
  assert.equal(core.mentionsGameExplicitly('Wordle 1,612 3/6\r\n🟩🟩🟩🟩🟩', 'Wordle', 'https://nytimes.com/games/wordle'), true);
  assert.equal(core.mentionsGameExplicitly('#512 3/6\r\n🟩🟩🟩🟩🟩', 'Wordle', 'https://nytimes.com/games/wordle'), false);

  // recheckChanges strips m. and ignores "Daily Game" fallback rename
  const games = [
    { id: 'a', name: 'My Puzzle', url: 'https://m.example.com/', icon: '🟩', desc: 'Old description.', resetTime: '00:00', resetZone: 'local', maxTries: 'Daily Puzzle', category: 'Custom Daily' }
  ];
  const parsed = (p) => Object.assign({ name: '', description: '', faviconUrl: '', resetTime: '00:00', resetZone: 'local', timeFound: false, zoneFound: false, metricType: '', par: 0, category: '' }, p);
  const res = core.recheckChanges(games, [
    { id: 'a', url: 'https://m.example.com/', finalUrl: 'https://www.example.com/', parsed: parsed({ name: 'Daily Game', description: 'Old description.' }) }
  ]);
  assert.deepStrictEqual(res, []);
});

test('1.9.7: recomputeLogStreaks and sortHistoryLogs recompute downstream streaks after past edits', () => {
  const game = {
    id: 'g1',
    name: 'Wordle',
    dayHistory: {
      '2026-11-10': 'completed',
      '2026-11-11': 'completed',
      '2026-11-12': 'completed',
      '2026-11-13': 'missed',
      '2026-11-14': 'completed'
    }
  };
  const logs = [
    { gameId: 'g1', date: '2026-11-12', outcome: 'Completed', streak: 1, loggedAt: 300 },
    { gameId: 'g1', date: '2026-11-10', outcome: 'Completed', streak: 1, loggedAt: 100 },
    { gameId: 'g1', date: '2026-11-14', outcome: 'Completed', streak: 99, loggedAt: 500 },
    { gameId: 'g1', date: '2026-11-11', outcome: 'Completed', streak: 0, loggedAt: 200 },
    { gameId: 'g1', date: '2026-11-13', outcome: 'Missed', streak: 3, loggedAt: 400 },
    { gameId: 'other', date: '2026-11-12', outcome: 'Completed', streak: 7, loggedAt: 250 }
  ];
  const sorted = core.recomputeLogStreaks(game, logs);
  assert.equal(sorted, logs);
  assert.deepEqual(logs.map((l) => `${l.gameId}:${l.date}:${l.streak}`), [
    'g1:2026-11-14:1',
    'g1:2026-11-13:0',
    'g1:2026-11-12:3',
    'other:2026-11-12:7',
    'g1:2026-11-11:2',
    'g1:2026-11-10:1'
  ]);
});

test('all regular and secret achievements use monochrome SVG icon keys (no emojis)', () => {
  for (const a of core.ACHIEVEMENTS.concat(core.SECRET_ACHIEVEMENTS)) {
    assert.match(a.icon, /^[a-zA-Z0-9]+$/, `Achievement ${a.id} must use an SVG icon key, got: ${a.icon}`);
  }
});

test('Farflung N/M km scores preserve km unit and space-separated game names match compound share headers', () => {
  const ff = 'Farflung #52 · 265/500 km*\nRare · Uncommon · Uncommon · Miss · Elusive\nhttps://farflung.game/s/mdccxn?e=52&w=4';
  assert.equal(core.isStrictShareResult(ff, { name: 'Farflung', url: 'https://farflung.game/' }), true);
  assert.equal(core.isStrictShareResult('Farflung #5 · 85/500 km\nRare · Miss · Miss · Miss · Miss', { name: 'Far Flung', url: 'https://farflung.game/' }), true);
  const rv = core.parseResultValue(ff);
  assert.deepEqual(rv, { kind: 'points', value: 265, unit: 'km', group: 'p:km', rank: -265, label: '265km' });
  const nin = '🎮 NintenDoku, Daily, Nov 26, 2026\n\n8/9, 587/1200 pts\n\n🟩🟩🟩\n🟩🟩🟩\n🟩⬜🟩';
  assert.equal(core.parseResultValue(nin).label, '587 pts');
  assert.equal(core.parseResultValue('TimeGuessr #400 38,412/50,000').label, '38,412 pts');
  // Non-daily modes (Unlimited, Practice, Replay, Archive, ∞) do not auto-log against a Daily game,
  // unless the user's game itself is an Unlimited/Practice game.
  assert.equal(core.isStrictShareResult('Farflung ∞ · 310/500 km\nRare · Farflung\nhttps://farflung.game', { name: 'Farflung', url: 'https://farflung.game/' }), false);
  assert.equal(core.isStrictShareResult('Farflung · Expedition #50 replay · unranked\n265 km\nhttps://farflung.game', { name: 'Farflung', url: 'https://farflung.game/' }), false);
  assert.equal(core.isStrictShareResult('🎮 NintenDoku, Unlimited\n\n8/9\n🟩🟩🟩\n🟩🟩🟩\n🟩⬜🟩', { name: 'Nintendoku', url: 'https://www.n-puzzle.com/en/nintendoku' }), false);
  assert.equal(core.isStrictShareResult('Wordle Unlimited 3/6\n⬜🟨🟩⬜⬜\n🟩🟩🟩🟩🟩', { name: 'Wordle Unlimited', url: 'https://wordleunlimited.org/' }), true);
});

test('recheckChanges prefers scraped targetFormat over generic metricType/par', () => {
  const games = [
    { id: 'g1', name: 'TimePhoto', url: 'https://timephoto.example/', icon: '', desc: 'Guess the year.', resetTime: '00:00', resetZone: 'local', maxTries: 'Daily Puzzle', category: 'Custom Daily' }
  ];
  const results = [
    {
      id: 'g1',
      url: 'https://timephoto.example/',
      finalUrl: 'https://timephoto.example/',
      parsed: {
        name: 'TimePhoto',
        description: 'Guess the year.',
        faviconUrl: '',
        resetTime: '06:00',
        resetZone: 'Europe/Berlin',
        timeFound: true,
        zoneFound: true,
        metricType: 'points',
        par: 50000,
        targetFormat: '50,000 points',
        category: 'Gaming & RPG'
      }
    }
  ];
  const out = core.recheckChanges(games, results, { isKnown: () => false, category: (c) => c });
  assert.equal(out.length, 1);
  assert.equal(out[0].changes.find((c) => c.field === 'maxTries').to, '50,000 points');
  assert.deepEqual(out[0].changes.find((c) => c.field === 'reset').to, { time: '06:00', zone: 'Europe/Berlin' });
  assert.equal(out[0].changes.find((c) => c.field === 'category').to, 'Gaming & RPG');
});

test('shareResultSignature & findDuplicateByResult detect duplicate games from result format and style without false positives', () => {
  const known = require(path.join(__dirname, '../../main/assets/known-games.js'));
  const games = [
    { id: 'w', name: 'Wordle', url: 'https://www.nytimes.com/games/wordle/index.html', maxTries: '6 guesses', totalPlayed: 40 },
    { id: 'conn', name: 'Connections', url: 'https://www.nytimes.com/games/connections', maxTries: '4 mistakes', totalPlayed: 25 },
    { id: 'globle', name: 'Globle', url: 'https://globle-game.com/game', maxTries: 'Daily Puzzle', totalPlayed: 18 },
    { id: 'lol-classic', name: 'LoLdle - Classic', url: 'https://loldle.net/classic', maxTries: 'Daily Puzzle', totalPlayed: 12 },
    { id: 'anon-main', name: 'Secret Grid', url: 'https://secretgrid.example/', maxTries: '6 guesses', totalPlayed: 10 }
  ];
  const logs = [
    { gameId: 'w', gameName: 'Wordle', date: '2026-11-26', outcome: 'Completed', score: 'Wordle 1,622 4/6\n⬛🟨⬛⬛🟩\n🟩🟩🟩🟩🟩' },
    { gameId: 'conn', gameName: 'Connections', date: '2026-11-26', outcome: 'Completed', score: 'Connections\nPuzzle #899\n🟨🟨🟨🟨\n🟩🟩🟩🟩\n🟦🟦🟦🟦\n🟪🟪🟪🟪' },
    { gameId: 'globle', gameName: 'Globle', date: '2026-11-26', outcome: 'Completed', score: '🌍 Nov 26, 2026 🌍\n🔥 4 | Avg. Guesses: 6.2\n🟨🟧🟥🟩 = 4' },
    { gameId: 'lol-classic', gameName: 'LoLdle - Classic', date: '2026-11-26', outcome: 'Completed', score: "I've guessed the #800 champion on #LoLdle (Classic) mode!\n🟩🟥🟩🟨🟩" },
    { gameId: 'anon-main', gameName: 'Secret Grid', date: '2026-11-26', outcome: 'Completed', score: 'Puzzle #849 4/6\n⬛🟨⬛⬛🟩\n🟩🟩🟩🟩🟩' }
  ];

  // 1. Embedded URL inside the result matches an existing game (including catalogue cross-domain aliases).
  const urlMirror = { id: 'new-url', name: 'Mystery Geo', url: 'https://custom-mirror.example/' };
  const hitUrl = core.findDuplicateByResult(
    urlMirror,
    '🌍 Nov 27, 2026 🌍\n🟧🟩 = 2\nhttps://globle-game.com',
    '2026-11-27',
    [...games, urlMirror],
    logs,
    { sameKnownGame: known.sameGame }
  );
  assert.ok(hitUrl);
  assert.equal(hitUrl.game.id, 'globle');
  assert.equal(hitUrl.reason, 'result-url');

  // 2. Brand / header + matching 5-wide BWG style catches a mirror with a completely different card title & URL.
  const wordleMirror = { id: 'new-w', name: 'Daily Five', url: 'https://dailyfive-mirror.example/' };
  const hitBrand = core.findDuplicateByResult(
    wordleMirror,
    'Wordle 1,623 3/6\n⬛🟩🟨⬛⬛\n🟩🟩🟩🟩🟩',
    '2026-11-27',
    [...games, wordleMirror],
    logs,
    { sameKnownGame: known.sameGame }
  );
  assert.ok(hitBrand);
  assert.equal(hitBrand.game.id, 'w');
  assert.equal(hitBrand.reason, 'result-brand');

  // 3. Pure format + visual style + distinctive skeleton matches even with no brand name or URL in the snippet.
  const globleClone = { id: 'new-g', name: 'World Map', url: 'https://map-mirror.example/' };
  const hitStyle = core.findDuplicateByResult(
    globleClone,
    '🌍 Nov 27, 2026 🌍\n🔥 5 | Avg. Guesses: 6.0\n🟨🟧🟩 = 3',
    '2026-11-27',
    [...games, globleClone],
    logs,
    { sameKnownGame: known.sameGame }
  );
  assert.ok(hitStyle);
  assert.equal(hitStyle.game.id, 'globle');
  assert.equal(hitStyle.reason, 'result-style');

  // 4. Minimal unnamed "Puzzle #N 3/6" matches when puzzle epoch aligns (850 on Nov 27 vs 849 on Nov 26),
  //    but does NOT match an unrelated 5x6 puzzle on a different puzzle counter (#12 on Nov 27).
  const anonMirror = { id: 'new-anon', name: 'Mirror Grid', url: 'https://mirrorgrid.example/' };
  const hitEpoch = core.findDuplicateByResult(
    anonMirror,
    'Puzzle #850 3/6\n⬛🟩🟨⬛⬛\n🟩🟩🟩🟩🟩',
    '2026-11-27',
    [...games, anonMirror],
    logs
  );
  assert.ok(hitEpoch);
  assert.equal(hitEpoch.game.id, 'anon-main');
  assert.equal(hitEpoch.reason, 'result-style');

  const diffEpochGame = { id: 'new-diff-epoch', name: 'Other Five', url: 'https://otherfive.example/' };
  assert.equal(
    core.findDuplicateByResult(diffEpochGame, 'Puzzle #12 3/6\n⬛🟩🟨⬛⬛\n🟩🟩🟩🟩🟩', '2026-11-27', [...games, diffEpochGame], logs),
    null
  );

  // 5. Distinct games with different grid styles, brands, or mode qualifiers do NOT trigger false positives.
  const nerdle = { id: 'new-nerdle', name: 'Nerdle', url: 'https://nerdlegame.com/' };
  assert.equal(
    core.findDuplicateByResult(nerdle, 'nerdlegame 1050 3/6\n⬛🟪🟩⬛🟪🟩⬛🟩\n🟩🟩🟩🟩🟩🟩🟩🟩', '2026-11-27', [...games, nerdle], logs),
    null
  );

  const phrazle = { id: 'new-phrazle', name: 'Phrazle', url: 'https://solitaired.com/phrazle' };
  assert.equal(
    core.findDuplicateByResult(phrazle, '#phrazle 980: 4/6\n⬜🟨⬜ 🟪⬜⬜⬜ 🟩🟩\n🟩🟩🟩 🟩🟩🟩🟩 🟩🟩', '2026-11-27', [...games, phrazle], logs),
    null
  );

  const connSports = { id: 'new-sports', name: 'Connections: Sports Edition', url: 'https://www.nytimes.com/athletic/connections-sports-edition' };
  assert.equal(
    core.findDuplicateByResult(connSports, 'Connections: Sports Edition\nPuzzle #42\n🟡🟡🟡🟡\n🟢🟢🟢🟢\n🔵🔵🔵🔵\n🟣🟣🟣🟣', '2026-11-27', [...games, connSports], logs),
    null
  );

  const lolQuote = { id: 'new-lol-quote', name: 'LoLdle - Quote', url: 'https://loldle.net/quote' };
  assert.equal(
    core.findDuplicateByResult(lolQuote, "I've guessed the #801 quote on #LoLdle (Quote) mode!", '2026-11-27', [...games, lolQuote], logs),
    null
  );

  // 6. Respects `notDuplicateOf` and skips established games that already have >3 scored history rows.
  const keptSeparate = { id: 'new-sep', name: 'Daily Five', url: 'https://sep.example/', notDuplicateOf: ['w'] };
  assert.equal(
    core.findDuplicateByResult(keptSeparate, 'Wordle 1,623 3/6\n⬛🟩🟨⬛⬛\n🟩🟩🟩🟩🟩', '2026-11-27', [...games, keptSeparate], logs),
    null
  );

  const establishedLogs = [
    ...logs,
    { gameId: 'est', date: '2026-11-23', score: 'Wordle 1,619 4/6\n🟩🟩🟩🟩🟩' },
    { gameId: 'est', date: '2026-11-24', score: 'Wordle 1,620 3/6\n🟩🟩🟩🟩🟩' },
    { gameId: 'est', date: '2026-11-25', score: 'Wordle 1,621 5/6\n🟩🟩🟩🟩🟩' },
    { gameId: 'est', date: '2026-11-26', score: 'Wordle 1,622 4/6\n🟩🟩🟩🟩🟩' }
  ];
  const established = { id: 'est', name: 'Established Copy', url: 'https://est.example/' };
  assert.equal(
    core.findDuplicateByResult(established, 'Wordle 1,623 3/6\n⬛🟩🟨⬛⬛\n🟩🟩🟩🟩🟩', '2026-11-27', [...games, established], establishedLogs),
    null
  );
});

test('hasLoggedResultForCycle and isCompletedWithLoggedResult distinguish completed-with-result from completed-without-result', () => {
  const readyGame = { id: 'g-ready', name: 'Wordle', status: 'ready', todayScore: '', lastCycleKey: '2026-11-27', dayHistory: {} };
  assert.equal(core.hasLoggedResultForCycle(readyGame, '2026-11-27', []), false);
  assert.equal(core.isCompletedWithLoggedResult(readyGame, '2026-11-27', []), false);

  // Marked completed with NO score text recorded: NOT completed-with-logged-result (player keeps Log button & return prompt).
  const completedNoScore = {
    id: 'g-no-score',
    name: 'Connections',
    status: 'completed',
    todayScore: '',
    lastCycleKey: '2026-11-27',
    dayHistory: { '2026-11-27': 'completed' }
  };
  const noScoreLogs = [{ gameId: 'g-no-score', gameName: 'Connections', date: '2026-11-27', outcome: 'Completed', score: '' }];
  assert.equal(core.hasLoggedResultForCycle(completedNoScore, '2026-11-27', noScoreLogs), false);
  assert.equal(core.isCompletedWithLoggedResult(completedNoScore, '2026-11-27', noScoreLogs), false);

  // Marked completed WITH a score recorded: completed-with-logged-result is true.
  const completedWithScore = {
    id: 'g-scored',
    name: 'Globle',
    status: 'completed',
    todayScore: '🌍 Nov 27, 2026 🌍\n🟧🟩 = 2',
    lastCycleKey: '2026-11-27',
    dayHistory: { '2026-11-27': 'completed' }
  };
  const scoredLogs = [{ gameId: 'g-scored', gameName: 'Globle', date: '2026-11-27', outcome: 'Completed', score: '🌍 Nov 27, 2026 🌍\n🟧🟩 = 2' }];
  assert.equal(core.hasLoggedResultForCycle(completedWithScore, '2026-11-27', scoredLogs), true);
  assert.equal(core.isCompletedWithLoggedResult(completedWithScore, '2026-11-27', scoredLogs), true);
  // Next day's cycle has no logged result yet.
  assert.equal(core.hasLoggedResultForCycle(completedWithScore, '2026-11-28', scoredLogs), false);
  assert.equal(core.isCompletedWithLoggedResult(completedWithScore, '2026-11-28', scoredLogs), false);

  // Missed with a failed share grid vs auto-marked missed placeholder.
  const missedWithResult = { id: 'g-miss-res', name: 'Wordle', status: 'missed', todayScore: '', lastCycleKey: '2026-11-27', dayHistory: { '2026-11-27': 'missed' } };
  const missedLogs = [{ gameId: 'g-miss-res', date: '2026-11-27', outcome: 'Missed', score: 'Wordle 1,623 X/6\n⬛⬛⬛⬛⬛' }];
  assert.equal(core.hasLoggedResultForCycle(missedWithResult, '2026-11-27', missedLogs), true);
  assert.equal(core.isCompletedWithLoggedResult(missedWithResult, '2026-11-27', missedLogs), false);

  const missedPlaceholderLogs = [{ gameId: 'g-miss-res', date: '2026-11-27', outcome: 'Missed', score: 'Auto-marked missed' }];
  assert.equal(core.hasLoggedResultForCycle(missedWithResult, '2026-11-27', missedPlaceholderLogs), false);

  const failedWithResult = { id: 'g-fail-res', name: 'Wordle', status: 'failed', todayScore: 'Wordle 1,623 X/6\n⬛⬛⬛⬛⬛', lastCycleKey: '2026-11-27', dayHistory: { '2026-11-27': 'failed' } };
  const failedLogs = [{ gameId: 'g-fail-res', date: '2026-11-27', outcome: 'Failed', score: 'Wordle 1,623 X/6\n⬛⬛⬛⬛⬛' }];
  assert.equal(core.hasLoggedResultForCycle(failedWithResult, '2026-11-27', failedLogs), true);
  assert.equal(core.isCompletedWithLoggedResult(failedWithResult, '2026-11-27', failedLogs), true);
  assert.equal(core.isCompletedWithLoggedResult(failedWithResult, '2026-11-28', failedLogs), false);

  const failedNoScore = { id: 'g-fail-noscore', name: 'Globle', status: 'failed', todayScore: '', lastCycleKey: '2026-11-27', dayHistory: { '2026-11-27': 'failed' } };
  const failedNoScoreLogs = [{ gameId: 'g-fail-noscore', date: '2026-11-27', outcome: 'Failed', score: '' }];
  assert.equal(core.hasLoggedResultForCycle(failedNoScore, '2026-11-27', failedNoScoreLogs), true);
  assert.equal(core.isCompletedWithLoggedResult(failedNoScore, '2026-11-27', failedNoScoreLogs), true);
  assert.equal(core.isCompletedWithLoggedResult(failedNoScore, '2026-11-28', failedNoScoreLogs), false);
});

test('failed vs missed: failed breaks streak and is not a win, while unfinished attempts remain ready until rollover marks them missed', () => {
  const now = new Date('2026-11-27T15:00:00Z');
  const cleaned = core.cleanDayHistory({
    '2026-11-24': 'completed',
    '2026-11-25': 'completed',
    '2026-11-26': 'missed',
    '2026-11-27': 'failed',
    '2026-11-28': 'bogus'
  });
  assert.deepEqual(cleaned, {
    '2026-11-24': 'completed',
    '2026-11-25': 'completed',
    '2026-11-26': 'missed',
    '2026-11-27': 'failed'
  });

  const counts = core.historyCounts(cleaned);
  assert.deepEqual(counts, { played: 4, won: 2, failed: 1, missed: 1, longestRun: 2 });

  // Failed today: breaks active streak to 0, does not increment totalWon, counts in totalPlayed.
  const failedToday = {
    id: 'wordle',
    name: 'Wordle',
    resetTime: '00:00',
    resetZone: 'UTC',
    status: 'failed',
    streak: 5,
    bestStreak: 2,
    dayHistory: Object.assign({}, cleaned)
  };
  core.recomputeGameStatsFromHistory(failedToday, now);
  assert.equal(failedToday.status, 'failed');
  assert.equal(failedToday.streak, 0);
  assert.equal(failedToday.bestStreak, 2);
  assert.equal(failedToday.totalWon, 2);
  assert.equal(failedToday.totalPlayed, 4);

  // Failed yesterday, not yet played today: streak is also 0 (broken by yesterday's loss).
  const failedYesterday = {
    id: 'connections',
    name: 'Connections',
    resetTime: '00:00',
    resetZone: 'UTC',
    status: 'ready',
    dayHistory: {
      '2026-11-24': 'completed',
      '2026-11-25': 'completed',
      '2026-11-26': 'failed'
    }
  };
  core.recomputeGameStatsFromHistory(failedYesterday, now);
  assert.equal(failedYesterday.status, 'ready');
  assert.equal(failedYesterday.streak, 0);
  assert.equal(failedYesterday.totalWon, 2);
  assert.equal(failedYesterday.totalPlayed, 3);

  // Started a game (playTime recorded) without finishing: stays 'ready' while live, then when rollover
  // records 'missed' for that unfinished day, stats count it as 'missed' (never 'failed') and break streak.
  const startedUnfinished = {
    id: 'globle',
    name: 'Globle',
    resetTime: '00:00',
    resetZone: 'UTC',
    status: 'ready',
    playTime: { key: '2026-11-27', ms: 42000 },
    dayHistory: { '2026-11-26': 'completed' }
  };
  core.recomputeGameStatsFromHistory(startedUnfinished, now);
  assert.equal(startedUnfinished.status, 'ready');
  assert.equal(startedUnfinished.streak, 1);
  // Simulate next-day rollover of an unfinished 'ready' cycle -> 'missed'.
  startedUnfinished.dayHistory['2026-11-27'] = 'missed';
  core.recomputeGameStatsFromHistory(startedUnfinished, new Date('2026-11-28T15:00:00Z'));
  assert.equal(startedUnfinished.streak, 0);
  assert.equal(core.historyCounts(startedUnfinished.dayHistory).missed, 1);
  assert.equal(core.historyCounts(startedUnfinished.dayHistory).failed, 0);

  // scoreStats tracks won, failed, and missed separately while winRate counts both failed & missed against wins.
  const stats = core.scoreStats([
    { gameId: 'wordle', date: '2026-11-24', outcome: 'Completed', score: 'Wordle 1,620 3/6' },
    { gameId: 'wordle', date: '2026-11-25', outcome: 'Completed', score: 'Wordle 1,621 4/6' },
    { gameId: 'wordle', date: '2026-11-26', outcome: 'Missed', score: 'Auto-marked missed' },
    { gameId: 'wordle', date: '2026-11-27', outcome: 'Failed', score: 'Wordle 1,623 X/6' }
  ]);
  assert.equal(stats.played, 4);
  assert.equal(stats.won, 2);
  assert.equal(stats.failed, 1);
  assert.equal(stats.missed, 1);
  assert.equal(stats.winRate, 50);

  // combinedShareText separates Failed and Missed cleanly and counts only 'completed' as solved.
  const sharedGrids = core.combinedShareText([
    { name: 'Globle', outcome: 'completed', text: '🌎 Nov 27, 2026 🌍\n🟧🟩 = 2' },
    { name: 'Wordle', outcome: 'failed', text: 'Wordle 1,623 X/6\n⬛⬛⬛⬛⬛' },
    { name: 'Connections', outcome: 'missed', text: '' }
  ], { dateLabel: 'Fri, Nov 27', total: 3 });
  assert.match(sharedGrids, /Dailies · Fri, Nov 27 — 1\/3 solved/);
  assert.match(sharedGrids, /✓ Globle/);
  assert.match(sharedGrids, /Wordle 1,623 X\/6/);
  assert.match(sharedGrids, /✗ Connections/);

  const sharedSummary = core.combinedShareText([
    { name: 'Globle', outcome: 'completed', text: '🌎 Nov 27, 2026 🌍\n🟧🟩 = 2' },
    { name: 'Wordle', outcome: 'failed', text: '' },
    { name: 'Connections', outcome: 'missed', text: '' }
  ], { dateLabel: 'Fri, Nov 27', total: 3, grids: false });
  assert.match(sharedSummary, /✗ Failed: Wordle/);
  assert.match(sharedSummary, /✗ Connections/);

  // Bouncing back after a 'failed' day counts as a bounce-back achievement metric just like after 'missed'.
  const metrics = core.achievementMetrics([{
    id: 'wordle',
    name: 'Wordle',
    resetTime: '00:00',
    resetZone: 'UTC',
    dayHistory: { '2026-11-26': 'failed', '2026-11-27': 'completed' }
  }], [], {}, now);
  assert.equal(metrics.bounces, 1);
});

test('spreadsheet score audit: higher-is-better N/M grids, Globle, keycap digits, top%, golf par, off-by, words found, and failed give-up shares', () => {
  // 1. Higher-is-better quiz/grid fractions: 8/9 beats 1/9, average is 4.5/9, and 1/9 never unlocks Hole in one / Clutch.
  const immac1 = '⚾️ Immaculate Grid 850 1/9:\nRarity: 712\n🟩⬜️⬜️\n⬜️⬜️⬜️\n⬜️⬜️⬜️';
  const immac8 = '⚾️ Immaculate Grid 851 8/9:\nRarity: 45\n🟩🟩🟩\n🟩🟩🟩\n🟩🟩⬜️';
  const v1 = core.parseResultValue(immac1);
  const v8 = core.parseResultValue(immac8);
  assert.equal(v1.label, '1/9');
  assert.equal(v8.label, '8/9');
  assert.ok(v8.rank < v1.rank, '8/9 should outrank 1/9');

  const immacRows = [
    { gameId: 'ig', gameName: 'Immaculate Grid', date: '2026-11-26', outcome: 'Completed', score: immac1 },
    { gameId: 'ig', gameName: 'Immaculate Grid', date: '2026-11-27', outcome: 'Completed', score: immac8 }
  ];
  assert.equal(core.personalBests(immacRows, 2).bestScore, '8/9');
  assert.equal(core.scoreStats(immacRows).avgText, '4.5/9');
  assert.equal(core.scoreStats(immacRows).avg, null);
  const ach = core.achievementMetrics([{ id: 'ig', name: 'Immaculate Grid' }], [
    ...immacRows,
    { gameId: 'ig', gameName: 'Immaculate Grid', date: '2026-11-28', outcome: 'Completed', score: '⚾️ Immaculate Grid 852 9/9:\n🟩🟩🟩\n🟩🟩🟩\n🟩🟩🟩' }
  ]);
  assert.equal(ach.holeInOne, 0);
  assert.equal(ach.lucky, 0);
  assert.equal(core.computeSecrets([{ id: 'ig', name: 'Immaculate Grid' }], Array(5).fill({
    gameId: 'ig', gameName: 'Immaculate Grid', date: '2026-11-28', outcome: 'Completed', score: '⚾️ Immaculate Grid 852 9/9:\n🟩🟩🟩\n🟩🟩🟩\n🟩🟩🟩'
  })).find((s) => s.id === 'clutch').earned, false);

  // Grid cell count matching max with greens === n (e.g. Statle 6/10) is recognized as higher-is-better.
  const statle6 = 'Statle #140\n6/10\n🟩🟥🟩🟩🟥🟩🟥🟩🟩🟥';
  const statle9 = 'Statle #141\n9/10\n🟩🟩🟩🟩🟥🟩🟩🟩🟩🟩';
  assert.ok(core.parseResultValue(statle9).rank < core.parseResultValue(statle6).rank);

  // 2. Globle "= N", Absurdle "N/∞", keycap digits, first try, out-of points, DABL sum.
  assert.equal(core.parseResultValue('🌎 Nov 27, 2026 🌍\n🟧🟨🟩 = 16\n#globle').label, '16 guesses');
  assert.equal(core.parseResultValue('Absurdle 5/∞\n⬜⬜⬜⬜⬜\n🟩🟩🟩🟩🟩').label, '5 guesses');
  assert.equal(core.parseResultValue('Woodle #1024 7️⃣ guesses').label, '7 guesses');
  assert.equal(core.parseResultValue('Solved on the first try!').label, '1 guesses');
  assert.equal(core.parseResultValue('Decade #41 — 5000 out of 5000').label, '5,000 pts');
  assert.equal(core.parseResultValue('DABL #12\n18, 18, 14 = 82').label, '82 pts');

  // 3. Glide "#40 / 54 moves" parses 54 moves rather than 40/54 guesses.
  assert.equal(core.parseScore('Glide #40 / 54 moves'), null);
  assert.equal(core.parseResultValue('Glide #40 / 54 moves').label, '54 moves');

  // 4. Word-hunt games ("Words: 18", "13 words found") rank higher as better, while Letter Boxed "Solved in 3 words" ranks lower as better.
  assert.ok(core.parseResultValue('Boggle Daily\nWords: 18').rank < core.parseResultValue('Boggle Daily\nWords: 9').rank);
  assert.ok(core.parseResultValue('Spellcheck\n15 words found').rank < core.parseResultValue('Spellcheck\n8 words found').rank);
  assert.ok(core.parseResultValue('Letter Boxed — Solved in 2 words').rank < core.parseResultValue('Letter Boxed — Solved in 4 words').rank);

  // 5. Top X%, golf par, off-by, and rarity rank lower as better; comparison blurbs are ignored on failed runs.
  assert.ok(core.parseResultValue('Yearbook #88 — top 6%').rank < core.parseResultValue('Yearbook #89 — top 42%').rank);
  assert.ok(core.parseResultValue('Coffee Golf — 2 under par').rank < core.parseResultValue('Coffee Golf — 3 over par').rank);
  assert.ok(core.parseResultValue('Estimatle #55 — off by 4').rank < core.parseResultValue('Estimatle #56 — off by 19').rank);
  assert.equal(core.isFailedShareResult('TubeCount #31\n🟥🟥🟥\nBetter than 17% of players'), true);
  assert.equal(core.parseResultValue('TubeCount #31\n🟥🟥🟥\nBetter than 17% of players'), null);
  assert.equal(core.isFailedShareResult('Redactle #912\nI gave up after 40 guesses · ⏱️ 2m52s'), true);
  assert.equal(core.parseResultValue('Redactle #912\nI gave up after 40 guesses · ⏱️ 2m52s'), null);
  assert.equal(core.isFailedShareResult('Vowelless #18 — 7/100\n🟨🟥🟥🟥'), false);
});




test('audit Step 3: Coffee Golf, Hints 0/3, Quordle/Octordle keycaps, Quizle 10/10, Bandle 1/6, GeoGrid/PokeDoku/Thrice/SpellingBee/BracketCity/Squaredle, PBs & recap', () => {
  // 1. Coffee Golf with 🟥 hole emoji and keycaps is NOT failed; strokes still parse.
  const cgText = 'Coffee Golf - Dec 3\n12 Strokes - Top 10%\n🟦🟩🟨🟥🟪\n2️⃣2️⃣3️⃣2️⃣3️⃣';
  assert.equal(core.isFailedShareResult(cgText), false);
  assert.deepEqual(core.parseResultValue(cgText).label, '12 strokes');
  assert.equal(core.isFailedShareResult('Daily Quordle 1389\n🟥🟥\n6️⃣4️⃣'), true);

  // 2. Flawless 0/M hints or mistakes counters are NOT failed, preserving actual solve times.
  const sudoku = 'Sudoku #42\n⏱️ 3:14\nHints: 0/3';
  assert.equal(core.isFailedShareResult(sudoku), false);
  assert.equal(core.parseScore(sudoku), null);
  assert.deepEqual(core.parseResultValue(sudoku).label, '3:14');
  assert.equal(core.isFailedShareResult('Connections #900\nMistakes: 0/4\n🟨🟨🟨🟨\n🟩🟩🟩🟩'), false);

  // 3. Quordle / Octordle keycaps do not concatenate into 2-digit points and rank lower-is-better.
  const q1 = core.parseResultValue('Daily Quordle 1389\n4️⃣5️⃣\n6️⃣7️⃣');
  const q2 = core.parseResultValue('Daily Quordle 1390\n2️⃣3️⃣\n4️⃣5️⃣');
  assert.equal(q1.kind, 'count');
  assert.equal(q1.label, '22 guesses');
  assert.ok(q2.rank < q1.rank, 'fewer total Quordle guesses rank better');

  const oct = core.parseResultValue('Daily Octordle #1400\n5️⃣7️⃣\n8️⃣9️⃣\n🔟4️⃣\n3️⃣6️⃣\nScore: 52');
  assert.equal(oct.kind, 'count');
  assert.equal(oct.label, '52 guesses');
  assert.ok(core.parseResultValue('Daily Octordle #1401\nScore: 44').rank < oct.rank);

  // 4. Higher-is-better fractions vs Bandle/Framed 1/6 hole-in-one.
  const q10 = core.parseResultValue('Quizle #50 10/10\n🟩🟩🟩🟩🟩🟩🟩🟩🟩🟩');
  const q9 = core.parseResultValue('Quizle #49 9/10\n🟩🟩🟩🟩🟩🟩🟩🟩🟩🟥');
  assert.equal(q10.group, 'hi:10');
  assert.ok(q10.rank < q9.rank, '10/10 quiz beats 9/10');
  const b1 = core.parseResultValue('Bandle #800 1/6\n🟩⬜⬜⬜⬜⬜');
  const b3 = core.parseResultValue('Bandle #801 3/6\n🟥🟥🟩⬜⬜⬜');
  assert.equal(b1.group, 'g6');
  assert.equal(b3.group, 'g6');
  assert.ok(b1.rank < b3.rank, '1/6 hole-in-one beats 3/6');
  assert.equal(core.parseResultValue('#waffle1390 5/5').group, 'hi:5');

  // 5. PokeDoku uniqueness, GeoGrid rank/rarity, Thrice arrow points, Spelling Bee vs Letter Boxed, Bracket City, Squaredle, Top 100%.
  const pd = core.parseResultValue('PokéDoku #400 9/9\nUniqueness: 312/900');
  assert.equal(pd.group, 'hi:9');
  assert.equal(pd.label, '9/9');

  const gg = core.parseResultValue('GeoGrid #100\nScore: 8/9\nRank: 1,204 / 9,872');
  assert.equal(gg.group, 'hi:9');
  assert.equal(gg.label, '8/9');
  const ggRar = core.parseResultValue('GeoGrid #100\nScore: 142.3');
  const ggRarBetter = core.parseResultValue('GeoGrid #101\nScore: 98.5');
  assert.equal(ggRar.unit, 'rarity');
  assert.ok(ggRarBetter.rank < ggRar.rank);
  const ggRankOnly = core.parseResultValue('GeoGrid #100\nRank: 1,204 / 9,872');
  assert.equal(ggRankOnly.unit, 'rank');
  assert.ok(core.parseResultValue('GeoGrid #101\nRank: 200 / 9,872').rank < ggRankOnly.rank);

  const thrice = core.parseResultValue('Thrice #123: 2/15 -> 15 pts');
  assert.equal(thrice.kind, 'points');
  assert.equal(thrice.label, '15 pts');

  const beeBoth = core.parseResultValue('Spelling Bee\nGenius · 184 pts · 31 words');
  assert.equal(beeBoth.label, '184 pts');
  const beeWords = core.parseResultValue('Spelling Bee\n31 words');
  const beeMore = core.parseResultValue('Spelling Bee\n45 words');
  assert.ok(beeMore.rank < beeWords.rank, 'more words beats fewer in Spelling Bee');
  assert.ok(core.parseResultValue('Letter Boxed\nSolved in 2 words').rank < core.parseResultValue('Letter Boxed\nSolved in 4 words').rank);

  assert.equal(core.parseResultValue('Bracket City — Wrong guesses: 2').label, '2 mistakes');
  assert.equal(core.parseResultValue('Squaredle — Solved the 11/13 puzzle in 1:42').label, '1:42');
  assert.equal(core.parseResultValue('TimeGuessr #900\nPinpoints: 42,100').label, '42,100 pts');
  assert.equal(core.parseResultValue('Top 100%').label, 'top 100%');

  // 6. Analytics: timeMs PBs in achievementMetrics, hi:M in learnScoreFormat & toughDays, Auto-marked missed in periodRecap, nonDaily in trackedDays.
  const metrics = core.achievementMetrics(
    [{ id: 'm', name: 'Mini', resetTime: '00:00', resetZone: 'utc' }],
    [
      { gameId: 'm', date: '2026-11-01', outcome: 'Completed', score: '', timeMs: 50000, loggedAt: 1000 },
      { gameId: 'm', date: '2026-11-02', outcome: 'Completed', score: '', timeMs: 32000, loggedAt: 2000 }
    ]
  );
  assert.equal(metrics.records, 1);

  assert.deepEqual(
    core.learnScoreFormat(['#waffle1 5/5', '#waffle2 4/5', '#waffle3 3/5'].map((s, i) => ({ score: s, loggedAt: i + 1 }))),
    { kind: 'points', label: 'Most points' }
  );

  const ggTough = core.toughDays([9, 8, 9, 8, 2, 9, 8, 9].map((n, i) => ({
    date: `2026-11-0${i + 1}`, outcome: 'Completed', score: `GeoGrid #${i} Score: ${n}/9`
  })));
  assert.deepEqual(ggTough.get('2026-11-05'), { label: '2/9', typical: '8.5/9' });

  const recap = core.periodRecap([
    { gameId: 'a', gameName: 'Wordle', date: '2026-11-10', outcome: 'Completed', score: 'Wordle 3/6' },
    { gameId: 'b', gameName: 'Mini', date: '2026-11-10', outcome: 'Missed', score: 'Auto-marked missed (daily reset occurred before completion)' },
    { gameId: 'b', gameName: 'Mini', date: '2026-11-11', outcome: 'Missed', score: 'Auto-marked missed (daily reset occurred before completion)' }
  ], '2026-11-09', '2026-11-15');
  assert.equal(recap.results, 1);
  assert.equal(recap.winRate, 100);
  assert.equal(recap.topGame.name, 'Wordle');

  const sweepMetrics = core.achievementMetrics([
    { id: 'd1', dayHistory: { '2026-11-01': 'completed' } },
    { id: 'd2', dayHistory: { '2026-11-01': 'completed' } },
    { id: 'd3', dayHistory: { '2026-11-01': 'completed' } },
    { id: 'nd', nonDaily: true, dayHistory: { '2026-11-01': 'missed' } }
  ], []);
  assert.equal(sweepMetrics.sweeps, 1);
  assert.equal(sweepMetrics.perfectDays, 1);
});

test('audit Step 4: duplicate detection handles f:M vs gM/hi:M, result-url brand/mode conflicts, contractions, and SEO tag clouds', () => {
  const games = [
    { id: 'w', name: 'Wordle', url: 'https://www.nytimes.com/games/wordle/index.html', maxTries: '6 guesses', totalPlayed: 30 },
    { id: 'waf', name: 'Waffle', url: 'https://wafflegame.net/daily', maxTries: '15 swaps', totalPlayed: 20 }
  ];
  const logs = [
    { gameId: 'w', gameName: 'Wordle', date: '2026-11-26', outcome: 'Completed', score: 'Wordle 1,622 X/6\n⬛⬛⬛⬛⬛\n⬛⬛⬛⬛⬛' },
    { gameId: 'waf', gameName: 'Waffle', date: '2026-11-26', outcome: 'Completed', score: '#waffle1390 5/5\nwafflegame.net' }
  ];

  // f:6 (failed X/6) matches g6 (solved 3/6) for same game format/style.
  const copyW = { id: 'new-w', name: 'Five Letters', url: 'https://fiveletters.example/' };
  const hitFailedToSolved = core.findDuplicateByResult(
    copyW,
    'Wordle 1,623 3/6\n⬛🟩🟨⬛⬛\n🟩🟩🟩🟩🟩',
    '2026-11-27',
    [...games, copyW],
    logs
  );
  assert.ok(hitFailedToSolved);
  assert.equal(hitFailedToSolved.game.id, 'w');

  // Deluxe Waffle on wafflegame.net does NOT result-url collide with Waffle.
  const deluxe = { id: 'new-deluxe', name: 'Deluxe Waffle', url: 'https://wafflegame.net/deluxe' };
  assert.equal(
    core.findDuplicateByResult(deluxe, 'Deluxe Waffle #100 5/5\nwafflegame.net', '2026-11-27', [...games, deluxe], logs),
    null
  );

  // Contractions ("couldn't ... today's") do not swallow the word in between as a quote when computing brandKey/skeleton.
  const sigC = core.shareResultSignature("Clues #10\nI couldn't solve today's board\n🟩🟩🟩🟩");
  assert.ok(!sigC.skeleton.includes('<quote>'), `contractions must not match as quote: ${sigC.skeleton}`);

  // Multi-hashtag SEO tag cloud does not inject bogus hashtags (#wordle) into signature hashtags.
  const sigSeo = core.shareResultSignature('Alpha #42 3/6\n🟩🟩🟩🟩🟩\n#wordle #daily #puzzle #wordgame');
  assert.deepEqual(sigSeo.hashtags, []);
  const seoGame = { id: 'new-alpha', name: 'Alpha', url: 'https://alpha.example/' };
  assert.equal(
    core.findDuplicateByResult(seoGame, 'Alpha #42 3/6\n🟩🟩🟩🟩🟩\n#wordle #daily #puzzle #wordgame', '2026-11-27', [...games, seoGame], logs),
    null
  );
});

test('audit Step 4b: findSameGame avoids hard-blocking distinct catalog entries with colliding names and expands GENERIC_NAME', () => {
  const known = require(path.join(__dirname, '../../main/assets/known-games.js'));
  const existing = [{ id: 'gg1', name: 'GeoGrid', url: 'https://www.geogridgame.com/' }];
  const res = core.findSameGame(
    { name: 'Geo Grid', url: 'https://geographygrid.com/' },
    existing,
    { sameKnownGame: known.sameGame, findKnownGame: known.find }
  );
  assert.ok(res);
  assert.equal(res.sure, false);
  assert.equal(core.gameNameKey('Sound'), '');
  assert.equal(core.gameNameKey('Tango'), '');
});

test('Minute Cryptic & multi-metric games: hints/guesses/points/strokes beat secondary timers, lower hints rank better, and quoted clues do not hijack parsing', () => {
  const known = require(path.join(__dirname, '../../main/assets/known-games.js'));
  const mcKnown = known.find('https://www.minutecryptic.com/');
  assert.ok(mcKnown);
  assert.equal(mcKnown.maxTries, 'Fewest hints');

  // 1. Standard Minute Cryptic shares (with and without timer enabled)
  const mcZeroWithTimer = [
    'Minute Cryptic - 8 December, 2026',
    '"Quickly wait 10 seconds in 3/4 time — game over!" (7)',
    '🟣🟣🟣🟣🟣🟣🟣',
    '🏆 0 hints – 2 under the community par (184,210 solvers so far). Time: 26s.',
    'https://www.minutecryptic.com/archive/2026-12-08?utm_source=share'
  ].join('\n');
  const mcOneWithTimer = [
    'Minute Cryptic - 7 December, 2026',
    '"Setter at 5:15 makes 20 points" (6)',
    '⚪️🟣🟣🟣🟣🟣',
    '🏆 1 hints – 1 under the community par (189,873 solvers so far). Time: 5m 10s.',
    'https://www.minutecryptic.com/archive/2026-12-07?utm_source=share'
  ].join('\n');
  const mcThreeEarlySolver = [
    'Minute Cryptic - 6 December, 2026',
    '"Early bird catches clue" (4, 4)',
    '🟡⚪️⚪️🟣🟣🟣🟣🟣',
    '🏆 3 hints – you’re an early solver! Community par unlocks soon. Time: 4m 02s.',
    'https://www.minutecryptic.com/?utm_source=share'
  ].join('\n');
  const mcMemberClue = [
    'Minute Cryptic (Member Clue) - 5 December, 2026',
    '" Cryptic member clue " (8)',
    '🟡⚪️⚪️🟣🟣🟣🟣🟣',
    'Hints: 1, Letters revealed: 2. Time: 3m 40s.',
    'https://www.minutecryptic.com/?utm_source=share'
  ].join('\n');
  const mcOfflineFallback = [
    'Minute Cryptic - 4 December, 2026',
    '"Offline solve with par summary" (5)',
    '⚪️🟡🟣🟣🟣',
    'I scored: 1 under par. Time: 2m 10s.',
    'https://www.minutecryptic.com/?utm_source=share'
  ].join('\n');

  // Quoted clue containing "game over!" / "3/4 time" / "10 seconds" must NOT trigger failure or fraction/time hijack.
  assert.equal(core.isFailedShareResult(mcZeroWithTimer), false);
  assert.equal(core.parseScore(mcZeroWithTimer), null);

  const v0 = core.parseResultValue(mcZeroWithTimer);
  const v1 = core.parseResultValue(mcOneWithTimer);
  const v3 = core.parseResultValue(mcThreeEarlySolver);
  const vMember = core.parseResultValue(mcMemberClue);
  const vOffline = core.parseResultValue(mcOfflineFallback);

  assert.deepEqual({ kind: v0.kind, n: v0.n, unit: v0.unit, label: v0.label }, { kind: 'count', n: 0, unit: 'hints', label: '0 hints' });
  assert.deepEqual({ kind: v1.kind, n: v1.n, unit: v1.unit, label: v1.label }, { kind: 'count', n: 1, unit: 'hints', label: '1 hints' });
  assert.deepEqual({ kind: v3.kind, n: v3.n, unit: v3.unit, label: v3.label }, { kind: 'count', n: 3, unit: 'hints', label: '3 hints' });
  assert.deepEqual({ kind: vMember.kind, n: vMember.n, unit: vMember.unit, label: vMember.label }, { kind: 'count', n: 3, unit: 'hints', label: '3 hints' });
  assert.deepEqual({ kind: vOffline.kind, n: vOffline.n, unit: vOffline.unit, label: vOffline.label }, { kind: 'count', n: 2, unit: 'hints', label: '2 hints' });
  assert.ok(v0.rank < v1.rank && v1.rank < vOffline.rank && vOffline.rank < v3.rank, 'fewer hints must rank strictly better');

  // Verify personalBests, scoreStats, learnScoreFormat, newRecords, and toughDays (including median = 0 hints)
  const mcGame = [{ id: 'mc', name: 'Minute Cryptic', url: 'https://www.minutecryptic.com' }];
  const mcRows = [
    { gameId: 'mc', gameName: 'Minute Cryptic', date: '2026-12-01', outcome: 'Completed', score: mcOneWithTimer, loggedAt: 1 },
    { gameId: 'mc', gameName: 'Minute Cryptic', date: '2026-12-02', outcome: 'Completed', score: mcZeroWithTimer, loggedAt: 2 },
    { gameId: 'mc', gameName: 'Minute Cryptic', date: '2026-12-03', outcome: 'Completed', score: mcZeroWithTimer, loggedAt: 3 },
    { gameId: 'mc', gameName: 'Minute Cryptic', date: '2026-12-04', outcome: 'Completed', score: mcZeroWithTimer, loggedAt: 4 },
    { gameId: 'mc', gameName: 'Minute Cryptic', date: '2026-12-05', outcome: 'Completed', score: mcThreeEarlySolver, loggedAt: 5 }
  ];
  const pbs = core.personalBests(mcRows, 5);
  assert.equal(pbs.bestScore, '0 hints');
  assert.equal(pbs.bestKind, 'count');
  const stats = core.scoreStats(mcRows);
  assert.equal(stats.scoreKind, 'count');
  assert.equal(stats.avgText, '0.8 hints');
  assert.deepEqual(core.newRecords([mcRows[0]], mcRows[1], 1), [{ kind: 'score', value: '0 hints' }]);
  assert.deepEqual(core.newRecords([mcRows[1]], mcRows[0], 1), []);
  assert.deepEqual(core.learnScoreFormat(mcRows), { kind: 'count', label: 'Fewest hints' });
  const tough = core.toughDays(mcRows);
  assert.equal(tough.has('2026-12-05'), true, '3 hints on a median-0 hints game should flag as a tough day');
  assert.equal(tough.get('2026-12-05').label, '3 hints');

  // 2. Other multi-metric games across the catalog
  // Redactle: guesses beat elapsed solve clock regardless of order
  assert.equal(core.parseResultValue('I solved Redactle #1045 in 62 guesses with an accuracy of 74.2% and a time of 00:14:23.').label, '62 guesses');
  assert.equal(core.parseResultValue('Redactle #1046\n⏱️ 2m 52s · Solved in 40 guesses').label, '40 guesses');

  // Time-primary games that mention optional hints AFTER the solve clock keep their time score
  const sq = core.parseResultValue("Solved today's Squaredle in 12:34 with 0 hints!");
  assert.equal(sq.kind, 'time');
  assert.equal(sq.label, '12:34');
  const sudoku = core.parseResultValue('Sudoku #42\n⏱️ 3:14\nHints: 0/3');
  assert.equal(sudoku.kind, 'time');
  assert.equal(sudoku.label, '3:14');

  // Points/Score + Time -> Points win (higher is better)
  const geo = core.parseResultValue('GeoGuessr Daily\n22,410 points · Time: 3:45');
  assert.equal(geo.kind, 'points');
  assert.equal(geo.value, 22410);
  const quiz = core.parseResultValue('Daily Quiz #88\nScore: 850\nTime: 1:12');
  assert.equal(quiz.kind, 'points');
  assert.equal(quiz.value, 850);

  // Hexcodle "Score: 87%" still parses as 87% (percentage), not raw 87 pts
  const hex = core.parseResultValue('Hexcodle #200\nScore: 87%');
  assert.equal(hex.kind, 'points');
  assert.equal(hex.unit, '%');
  assert.equal(hex.label, '87%');

  // Golf strokes / relative par + Time
  assert.equal(core.parseResultValue('Putt Day #19\n3 strokes · Time: 0:28').label, '3 strokes');
  assert.equal(core.parseResultValue('Daily Golf #12\n2 under par · Time: 1:05').label, '-2 par');

  // Steps / Words found / Off-by + Time
  assert.equal(core.parseResultValue('Weaver #410\n4 steps (0:38)').label, '4 steps');
  assert.equal(core.parseResultValue('Spellcheck #77\n15 words found in 2:00').label, '15 words');
  assert.equal(core.parseResultValue('Estimatle #33\noff by 4 (0:32)').label, 'off by 4');

  // N/M points parses numerator N (not denominator M), while "2/15 -> 15 pts" still parses 15 pts
  const thrice = core.parseResultValue('Thrice Game #510 → 12/15 points!');
  assert.equal(thrice.kind, 'points');
  assert.equal(thrice.value, 12);
  assert.equal(thrice.label, '12 pts');
  const separatePts = core.parseResultValue('Round #9\n2/15 -> 120 pts');
  assert.equal(separatePts.kind, 'points');
  assert.equal(separatePts.value, 120);

  // Decade tokens ("80s", "1990s") and currency millions ("$12m") must NOT be misread as elapsed time
  assert.equal(core.parseResultValue('Heardle 80s #120\n🔊🟩⬜⬜⬜⬜'), null);
  assert.equal(core.parseResultValue('Movie Trivia (1990s Edition)\nSolved!'), null);
  assert.equal(core.parseResultValue('Box Office Game\nGuessed with $12m budget clue!'), null);

  // Reference stats ("Avg. Guesses", "Par: 3 hints") do not shadow the player's actual score
  assert.equal(core.parseResultValue('Puzzle #12\nAvg. Guesses: 8.5'), null);
  assert.equal(core.parseResultValue('Cryptic #12\nPar: 3 hints · Solved with 1 hints').label, '1 hints');
});

test('NYT Account Syncing: URL matching, Eastern evening cycle mapping, and existing-log preservation', () => {
  assert.equal(core.NYT_SYNC_GAMES.length, 8);
  assert.equal(core.matchNytSyncKey('https://www.nytimes.com/games/wordle/index.html'), 'wordle');
  assert.equal(core.matchNytSyncKey('nytimes.com/crosswords/game/mini'), 'mini');
  assert.equal(core.matchNytSyncKey('https://www.nytimes.com/crosswords/game/midi'), 'midi');
  assert.equal(core.matchNytSyncKey('https://www.nytimes.com/crosswords/game/midi/2026/12/10'), 'midi');
  assert.equal(core.matchNytSyncKey('https://www.nytimes.com/crosswords/game/daily/'), 'crossword');
  assert.equal(core.matchNytSyncKey('https://www.nytimes.com/puzzles/spelling-bee'), 'spelling_bee');
  assert.equal(core.matchNytSyncKey('https://www.nytimes.com/puzzles/sudoku/medium'), 'sudoku');
  assert.equal(core.matchNytSyncKey('https://www.nytimes.com/puzzles/letter-boxed'), null);
  assert.equal(core.matchNytSyncKey('https://example.com/games/wordle'), null);

  // Friday's Mini and Midi (printDate = 2026-12-11) release Thursday 22:00 America/New_York -> cycleKey = 2026-12-10
  assert.equal(
    core.nytPrintDateToCycleKey('mini', '2026-12-11', '22:00', 'America/New_York'),
    '2026-12-10'
  );
  assert.equal(
    core.nytPrintDateToCycleKey('midi', '2026-12-11', '22:00', 'America/New_York'),
    '2026-12-10'
  );
  // Spelling Bee (03:00 America/New_York) keeps 2026-12-11
  assert.equal(
    core.nytPrintDateToCycleKey('spelling_bee', '2026-12-11', '03:00', 'America/New_York'),
    '2026-12-11'
  );
  // Wordle (00:00 local) keeps 2026-12-11
  assert.equal(
    core.nytPrintDateToCycleKey('wordle', '2026-12-11', '00:00', 'local'),
    '2026-12-11'
  );

  // Merge behavior:
  // - 2026-12-08 already Completed manually -> preserved untouched
  // - 2026-12-09 auto-marked missed -> upgraded to Completed and streak rescued!
  // - 2026-12-10 (today) unlogged -> marked Completed for today + streak = 3
  // - 2026-12-12 (future cycle ahead of refDate) -> ignored so tomorrow isn't pre-logged early
  const refDate = new Date('2026-12-11T04:00:00Z'); // Thursday 11:00 PM ET (live Mini cycleKey = 2026-12-10, printDate = 2026-12-11)
  const miniGame = {
    id: 'nyt-mini',
    name: 'Mini Crossword',
    url: 'https://www.nytimes.com/crosswords/game/mini',
    icon: '',
    resetTime: '22:00',
    resetZone: 'America/New_York',
    status: 'ready',
    todayScore: '',
    lastCycleKey: '2026-12-10',
    dayHistory: {
      '2026-12-08': 'completed',
      '2026-12-09': 'missed'
    },
    streak: 0,
    bestStreak: 1,
    totalPlayed: 2,
    totalWon: 1,
    statsBaseline: { played: 0, won: 0, best: 0 }
  };
  const historyLogs = [
    {
      date: '2026-12-09',
      gameId: 'nyt-mini',
      gameName: 'Mini Crossword',
      outcome: 'Missed',
      score: 'Auto-marked missed (daily reset occurred before completion)',
      streak: 0
    },
    {
      date: '2026-12-08',
      gameId: 'nyt-mini',
      gameName: 'Mini Crossword',
      outcome: 'Completed',
      score: 'My custom manual Mini note · 0:39',
      streak: 1
    }
  ];

  const incoming = [
    { nytKey: 'mini', printDate: '2026-12-09', outcome: 'Completed', score: 'Mini Crossword (2026-12-09) · 1:10', timeMs: 70000 }, // -> cycle 2026-12-08 (already logged!)
    { nytKey: 'mini', printDate: '2026-12-10', outcome: 'Completed', score: 'Mini Crossword (2026-12-10) · 0:52', timeMs: 52000 }, // -> cycle 2026-12-09 (upgrades auto-missed!)
    { nytKey: 'mini', printDate: '2026-12-11', outcome: 'Completed', score: 'Mini Crossword (2026-12-11) · 0:41', timeMs: 41000 }, // -> cycle 2026-12-10 (today!)
    { nytKey: 'mini', printDate: '2026-12-13', outcome: 'Completed', score: 'Mini Crossword (2026-12-13) · 0:55', timeMs: 55000 }  // -> cycle 2026-12-12 (future -> skipped)
  ];

  const merged = core.mergeNytSyncedRecords([miniGame], historyLogs, incoming, {
    refDate,
    selectedKeys: ['mini']
  });

  assert.equal(merged.addedCount, 2);
  assert.deepEqual(merged.updatedTodayGames, ['Mini Crossword']);
  assert.equal(miniGame.status, 'completed');
  assert.equal(miniGame.todayScore, 'Mini Crossword (2026-12-11) · 0:41');
  assert.equal(miniGame.streak, 3);
  assert.equal(miniGame.bestStreak, 3);
  assert.equal(miniGame.dayHistory['2026-12-12'], undefined);

  // Manual 2026-12-08 entry was preserved untouched
  const row08 = historyLogs.find((r) => r.date === '2026-12-08');
  assert.equal(row08.score, 'My custom manual Mini note · 0:39');

  // Auto-missed 2026-12-09 entry was upgraded in place
  const row09 = historyLogs.find((r) => r.date === '2026-12-09');
  assert.equal(row09.outcome, 'Completed');
  assert.equal(row09.score, 'Mini Crossword (2026-12-10) · 0:52');
  assert.equal(row09.streak, 2);

  // Today's 2026-12-10 entry was inserted with streak 3 and timeMs 41000
  const row10 = historyLogs.find((r) => r.date === '2026-12-10');
  assert.equal(row10.outcome, 'Completed');
  assert.equal(row10.timeMs, 41000);
  assert.equal(row10.streak, 3);
});

test('1.14.3: Connections mistakes (0-3 completed, 4 failed) and Strands lightbulb hints (fewer is better)', () => {
  const known = require(path.join(__dirname, '../../main/assets/known-games.js'));
  assert.equal(known.find('https://www.nytimes.com/games/connections').maxTries, 'Fewest mistakes');
  assert.equal(known.find('https://www.nytimes.com/athletic/connections-sports-edition').maxTries, 'Fewest mistakes');
  assert.equal(known.find('https://www.nytimes.com/games/strands').maxTries, 'Fewest hints');

  // Connections: 0, 1, 2, 3 mistakes -> Completed with mistakes count; 4 mistakes -> Failed
  const conn0 = 'Connections\nPuzzle #912\n🟨🟨🟨🟨\n🟩🟩🟩🟩\n🟦🟦🟦🟦\n🟪🟪🟪🟪';
  const conn1 = 'Connections\nPuzzle #913\n🟨🟨🟨🟩\n🟨🟨🟨🟨\n🟩🟩🟩🟩\n🟦🟦🟦🟦\n🟪🟪🟪🟪';
  const conn3 = 'Connections\nPuzzle #914\n🟨🟨🟨🟩\n🟦🟦🟪🟦\n🟩🟨🟩🟩\n🟨🟨🟨🟨\n🟩🟩🟩🟩\n🟦🟦🟦🟦\n🟪🟪🟪🟪';
  const connFail4 = 'Connections\nPuzzle #915\n🟨🟨🟨🟩\n🟦🟦🟪🟦\n🟩🟨🟩🟩\n🟪🟪🟦🟪';
  const connFailWithSolved = 'Connections\nPuzzle #916\n🟨🟨🟨🟨\n🟩🟩🟩🟩\n🟦🟦🟪🟦\n🟦🟪🟦🟦\n🟪🟪🟦🟪\n🟦🟦🟪🟪';

  assert.equal(core.isFailedShareResult(conn0), false);
  assert.equal(core.isFailedShareResult(conn1), false);
  assert.equal(core.isFailedShareResult(conn3), false);
  assert.equal(core.isFailedShareResult(connFail4), true);
  assert.equal(core.isFailedShareResult(connFailWithSolved), true);
  assert.equal(core.isFailedShareResult('Connections\nPuzzle #917\n4 mistakes'), true);
  assert.equal(core.isFailedShareResult('Connections #917\nMistakes: 4/4'), true);

  assert.deepEqual(core.parseResultValue(conn0), { kind: 'count', n: 0, unit: 'mistakes', group: 'c:mistakes', rank: 0, label: '0 mistakes' });
  assert.deepEqual(core.parseResultValue(conn1), { kind: 'count', n: 1, unit: 'mistakes', group: 'c:mistakes', rank: 1, label: '1 mistakes' });
  assert.deepEqual(core.parseResultValue(conn3), { kind: 'count', n: 3, unit: 'mistakes', group: 'c:mistakes', rank: 3, label: '3 mistakes' });
  assert.equal(core.parseResultValue(connFail4), null);
  assert.equal(core.parseResultValue(connFailWithSolved), null);
  assert.deepEqual(
    core.parseResultValue('Connections #900\nMistakes: 2/4\n🟨🟨🟨🟨\n🟩🟩🟩🟩'),
    { kind: 'count', n: 2, unit: 'mistakes', group: 'c:mistakes', rank: 2, label: '2 mistakes' }
  );

  // Connections: Sports Edition (circle rows)
  const sports1 = 'Connections: Sports Edition\nPuzzle #80\n🟡🟡🟢🟡\n🟡🟡🟡🟡\n🟢🟢🟢🟢\n🔵🔵🔵🔵\n🟣🟣🟣🟣';
  const sportsFail = 'Connections: Sports Edition\nPuzzle #81\n🟡🟡🟢🟡\n🟢🔵🟢🟢\n🔵🟣🔵🔵\n🟣🟡🟣🟣';
  assert.equal(core.isFailedShareResult(sports1), false);
  assert.deepEqual(core.parseResultValue(sports1), { kind: 'count', n: 1, unit: 'mistakes', group: 'c:mistakes', rank: 1, label: '1 mistakes' });
  assert.equal(core.isFailedShareResult(sportsFail), true);
  assert.equal(core.parseResultValue(sportsFail), null);

  // Connections stats, personal bests, new records & learned format (fewer mistakes is better)
  const connRows = [
    { date: '2026-12-08', outcome: 'Completed', score: conn3 },
    { date: '2026-12-09', outcome: 'Failed', score: connFail4 },
    { date: '2026-12-10', outcome: 'Completed', score: conn1 }
  ];
  const connStats = core.scoreStats(connRows);
  assert.equal(connStats.played, 3);
  assert.equal(connStats.won, 2);
  assert.equal(connStats.failed, 1);
  assert.equal(connStats.max, null);
  assert.equal(connStats.avgText, '2 mistakes');
  assert.equal(core.personalBests(connRows, 2).bestScore, '1 mistakes');
  assert.deepEqual(core.newRecords(connRows, { outcome: 'Completed', score: conn0 }, 2).map((r) => r.value), ['0 mistakes']);
  assert.deepEqual(core.learnScoreFormat(connRows), { kind: 'count', label: 'Fewest mistakes' });

  // Strands: counts 💡 lightbulbs in grid while ignoring quoted clues (fewer hints is better)
  const strands0 = 'Strands #281\n“Bright idea 💡 3/4”\n🟡🔵🔵🔵\n🔵🔵🔵';
  const strands1 = 'Strands #282\n“All aboard!”\n🔵💡🔵🟡\n🔵🔵🔵';
  const strands3 = 'Strands #283\n“On the move”\n💡🔵💡🔵\n💡🟡🔵🔵';
  assert.deepEqual(core.parseResultValue(strands0), { kind: 'count', n: 0, unit: 'hints', group: 'c:hints', rank: 0, label: '0 hints' });
  assert.deepEqual(core.parseResultValue(strands1), { kind: 'count', n: 1, unit: 'hints', group: 'c:hints', rank: 1, label: '1 hints' });
  assert.deepEqual(core.parseResultValue(strands3), { kind: 'count', n: 3, unit: 'hints', group: 'c:hints', rank: 3, label: '3 hints' });

  const strandsRows = [
    { date: '2026-12-08', outcome: 'Completed', score: strands3 },
    { date: '2026-12-09', outcome: 'Completed', score: strands1 }
  ];
  assert.equal(core.scoreStats(strandsRows).avgText, '2 hints');
  assert.equal(core.personalBests(strandsRows, 2).bestScore, '1 hints');
  assert.deepEqual(core.newRecords(strandsRows, { outcome: 'Completed', score: strands0 }, 2).map((r) => r.value), ['0 hints']);
  assert.deepEqual(
    core.learnScoreFormat([...strandsRows, { date: '2026-12-10', outcome: 'Completed', score: strands0 }]),
    { kind: 'count', label: 'Fewest hints' }
  );

  // 1.16.6: nested straight quotes inside curly-quoted Strands theme lines (“"3/4" time”, “"Game over"”)
  const strandsNestedQuotes = 'Strands #284\n“"3/4" time & "Game over" 💡”\n🔵💡🔵🟡\n🔵🔵🔵';
  assert.deepEqual(core.parseResultValue(strandsNestedQuotes), { kind: 'count', n: 1, unit: 'hints', group: 'c:hints', rank: 1, label: '1 hints' });
  assert.equal(core.isFailedShareResult(strandsNestedQuotes), false);
});

test('1.16.9: scoreStats preserves dominant non-guesses avgText and mergeNytSyncedRecords keeps historical loggedAt + early weekend Crosswords', () => {
  // Time-dominant game with 2 stray fraction notes must keep time avgText and not set guesses avg/max
  const mixedTimeRows = [
    { date: '2026-12-01', outcome: 'Completed', score: 'Solved in 1:00' },
    { date: '2026-12-02', outcome: 'Completed', score: 'Solved in 2:00' },
    { date: '2026-12-03', outcome: 'Completed', score: 'Solved in 1:30' },
    { date: '2026-12-04', outcome: 'Completed', score: '1/2' },
    { date: '2026-12-05', outcome: 'Completed', score: '2/2' }
  ];
  const st = core.scoreStats(mixedTimeRows);
  assert.equal(st.scoreKind, 'time');
  assert.equal(st.avgText, '1:30');
  assert.equal(st.avg, null);
  assert.equal(st.max, null);

  // Saturday 7:30 PM ET (00:30Z Sunday Dec 20, 2026): Sunday's Mini (printDate 2026-12-20 -> cycleKey 2026-12-19)
  // publishes 4 hours before the 10:00 PM ET cycle rollover (liveCycleKey is still 2026-12-18).
  const satEveningEt = new Date('2026-12-20T00:30:00Z');
  const games = [
    {
      id: 'mini1',
      name: 'The Mini Crossword',
      url: 'https://www.nytimes.com/crosswords/game/mini',
      resetTime: '22:00',
      resetZone: 'America/New_York',
      status: 'completed',
      lastCycleKey: '2026-12-18',
      dayHistory: { '2026-12-18': 'completed' }
    },
    {
      id: 'w1',
      name: 'Wordle',
      url: 'https://www.nytimes.com/games/wordle/index.html',
      resetTime: '00:00',
      resetZone: 'local',
      status: 'ready',
      lastCycleKey: '2026-12-19',
      dayHistory: {}
    }
  ];
  const logs = [];
  const histEpochSec = Math.floor(Date.parse('2026-12-18T14:20:00Z') / 1000);
  const satEpochSec = Math.floor(satEveningEt.getTime() / 1000);
  const res = core.mergeNytSyncedRecords(
    games,
    logs,
    [
      { nytKey: 'mini', printDate: '2026-12-20', outcome: 'Completed', score: '0:42', timeMs: 42000, timestampSec: satEpochSec },
      { nytKey: 'wordle', printDate: '2026-12-18', outcome: 'Completed', score: 'Wordle 3/6', timestampSec: histEpochSec }
    ],
    { refDate: satEveningEt }
  );
  assert.equal(res.addedCount, 2);
  assert.equal(games[0].dayHistory['2026-12-19'], 'completed');
  const wordleHistLog = logs.find((l) => l.gameId === 'w1' && l.date === '2026-12-18');
  assert.ok(wordleHistLog, 'historical Wordle row created');
  assert.equal(wordleHistLog.loggedAt, histEpochSec * 1000, 'historical loggedAt preserved');
});

test("Today's results anchor to the user's current local calendar day when a game resets early to tomorrow", () => {
  // Monday 2026-12-21 at 9:00 PM PST (2026-12-22T05:00:00Z): UTC games already rolled over to 2026-12-22,
  // and NYT Crosswords (22:00 America/New_York = 7:00 PM PST) already rolled over to Tuesday's puzzle (cycle 2026-12-21).
  const mon9pmPst = new Date('2026-12-22T05:00:00Z');
  const laZone = 'America/Los_Angeles';

  assert.equal(core.getCycleDateKey('00:00', 'utc', mon9pmPst), '2026-12-22');
  assert.equal(core.getTodayResultCycleKey('00:00', 'utc', mon9pmPst, laZone), '2026-12-21');

  assert.equal(core.getCycleDateKey('22:00', 'America/New_York', mon9pmPst), '2026-12-21');
  assert.equal(core.getTodayResultCycleKey('22:00', 'America/New_York', mon9pmPst, laZone), '2026-12-20');

  // Morning reset (Spelling Bee 03:00 America/New_York): at 9:00 PM PST (midnight Tue ET, before 03:00 ET), still 2026-12-21.
  assert.equal(core.getTodayResultCycleKey('03:00', 'America/New_York', mon9pmPst, laZone), '2026-12-21');

  const logs = [
    { gameId: 'utc-both', date: '2026-12-21', outcome: 'Completed', score: 'Farflung #51 — 120 km' },
    { gameId: 'utc-both', date: '2026-12-22', outcome: 'Completed', score: 'Farflung #52 — 45 km' },
    { gameId: 'utc-morning-only', date: '2026-12-21', outcome: 'Completed', score: 'Globle 2026-12-21 — 4 guesses' },
    { gameId: 'utc-tomorrow-only', date: '2026-12-22', outcome: 'Completed', score: 'Worldle #999 2/6' },
    { gameId: 'nyt-mini', date: '2026-12-20', outcome: 'Completed', score: 'Mini Crossword (Mon) · 0:38' },
    { gameId: 'nyt-mini', date: '2026-12-21', outcome: 'Completed', score: 'Mini Crossword (Tue) · 0:51' }
  ];
  const findRow = (g, date) => logs.find((l) => l.gameId === g.id && l.date === date) || null;

  // 1. User solved today's UTC game AND already solved tomorrow's UTC game after the 4 PM PST reset:
  //    Today's copy must use today's (#51) result, not tomorrow's (#52).
  const bothPlayed = core.resolveTodayResultEntry({
    id: 'utc-both', name: 'Farflung', url: 'https://farflung.gg',
    resetTime: '00:00', resetZone: 'utc', status: 'completed',
    todayScore: 'Farflung #52 — 45 km',
    dayHistory: { '2026-12-21': 'completed', '2026-12-22': 'completed' }
  }, findRow, mon9pmPst, laZone);
  assert.ok(bothPlayed);
  assert.equal(bothPlayed.cycleKey, '2026-12-21');
  assert.equal(bothPlayed.outcome, 'completed');
  assert.equal(bothPlayed.text, 'Farflung #51 — 120 km');

  // 2. User solved today's UTC game earlier today, and hasn't played tomorrow's puzzle yet (status rolled to 'ready'):
  //    Today's result remains available until local midnight.
  const morningOnly = core.resolveTodayResultEntry({
    id: 'utc-morning-only', name: 'Globle', url: 'https://globle-game.com',
    resetTime: '00:00', resetZone: 'utc', status: 'ready',
    todayScore: '',
    dayHistory: { '2026-12-21': 'completed' }
  }, findRow, mon9pmPst, laZone);
  assert.ok(morningOnly);
  assert.equal(morningOnly.outcome, 'completed');
  assert.equal(morningOnly.text, 'Globle 2026-12-21 — 4 guesses');

  // 3. Game added tonight after UTC rollover and played for tomorrow only: not included in today's results.
  const tomorrowOnly = core.resolveTodayResultEntry({
    id: 'utc-tomorrow-only', name: 'Worldle', url: 'https://worldle.teuteuf.fr',
    resetTime: '00:00', resetZone: 'utc', status: 'completed',
    todayScore: 'Worldle #999 2/6',
    dayHistory: { '2026-12-22': 'completed' }
  }, findRow, mon9pmPst, laZone);
  assert.equal(tomorrowOnly, null);

  // 4. Evening-reset NYT Mini Crossword solved for Monday AND solved early for Tuesday at 9 PM PST Monday:
  //    Uses Monday's result (cycle 2026-12-20), never Tuesday's (cycle 2026-12-21).
  const miniEntry = core.resolveTodayResultEntry({
    id: 'nyt-mini', name: 'Mini Crossword', url: 'https://www.nytimes.com/crosswords/game/mini',
    resetTime: '22:00', resetZone: 'America/New_York', status: 'completed',
    todayScore: 'Mini Crossword (Tue) · 0:51',
    dayHistory: { '2026-12-20': 'completed', '2026-12-21': 'completed' }
  }, findRow, mon9pmPst, laZone);
  assert.ok(miniEntry);
  assert.equal(miniEntry.cycleKey, '2026-12-20');
  assert.equal(miniEntry.text, 'Mini Crossword (Mon) · 0:38');
});

test('regression: scoreStatsAndBests, NYT Sudoku early rollover & updatedTodayOutcomes, and strict infinity round', () => {
  // scoreStatsAndBests returns consistent stats & bests for mixed timed guess rows.
  const sb = core.scoreStatsAndBests([
    { outcome: 'Completed', score: 'Wordle 100 3/6', timeMs: 45000 },
    { outcome: 'Completed', score: 'Wordle 101 2/6', timeMs: 30000 },
    { outcome: 'Failed', score: 'Wordle 102 X/6', timeMs: 0 }
  ], 5);
  assert.equal(sb.stats.won, 2);
  assert.equal(sb.stats.failed, 1);
  assert.equal(sb.stats.avg, 2.5);
  assert.equal(sb.stats.fastestMs, 30000);
  assert.equal(sb.bests.bestStreak, 5);

  // mergeNytSyncedRecords allows evening Sudoku early rollover (next day printDate) and records updatedTodayOutcomes.
  const games = [
    {
      id: 'nyt-sudoku',
      name: 'NYT Sudoku',
      url: 'https://www.nytimes.com/puzzles/sudoku/hard',
      resetTime: '22:00',
      resetZone: 'America/New_York',
      status: 'ready',
      dayHistory: {}
    }
  ];
  const logs = [];
  const refDate = new Date('2026-12-22T02:30:00Z'); // 21:30 EST Dec 21 -> live cycle 2026-12-20; Dec 22 printDate -> 2026-12-21
  const res = core.mergeNytSyncedRecords(games, logs, [
    { nytKey: 'sudoku', printDate: '2026-12-22', outcome: 'Completed', score: 'NYT Sudoku (2026-12-22) · Hard · 5:00', timeMs: 300000, timestampSec: 1797906000 }
  ], { refDate, selectedKeys: ['sudoku'] });
  assert.equal(res.addedCount, 1);
  assert.ok(Array.isArray(res.updatedTodayOutcomes));

  // STRICT_INFINITY_ROUND_RE rejects endless/infinity mode shares unless the game name contains ∞.
  assert.equal(core.isStrictShareResult('Wordle \u221E 3/6\n🟩🟩🟩🟩🟩', { name: 'Wordle', url: 'https://www.nytimes.com/games/wordle' }), false);
  assert.equal(core.isStrictShareResult('Wordle \u221E 3/6\n🟩🟩🟩🟩🟩', { name: 'Wordle \u221E', url: 'https://example.com/' }), true);
});

