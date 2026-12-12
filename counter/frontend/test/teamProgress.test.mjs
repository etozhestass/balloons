import assert from 'node:assert/strict';
import test from 'node:test';
import { teamProgress } from '../src/teamProgress.ts';

const view = {
  preparing: true,
  sync: { status: 'online' },
  liveTotal: 766,
  unassigned: 3,
  colors: [
    { planReady: 300, target: 300, liveNeeded: 0, liveRemaining: 0 },
    { planReady: 0, target: 0, liveNeeded: 466, liveRemaining: 456 },
  ],
};

test('the last confirmation switches from plan to team demand, losses can reopen the plan', () => {
  const incomplete = { ...view, colors: [{ ...view.colors[0], planReady: 299 }, view.colors[1]] };
  assert.equal(teamProgress(incomplete, false), undefined);
  assert.deepEqual(teamProgress(view, false), { ready: 300, total: 766, needed: 466, making: 10, queued: 456 });
  assert.equal(teamProgress(incomplete, false), undefined);
});

test('new orders, assignments and partial confirmations recalculate from the latest snapshot', () => {
  const progress = (liveNeeded, liveRemaining) => teamProgress({
    ...view, liveTotal: 770, colors: [view.colors[0], { ...view.colors[1], liveNeeded, liveRemaining }],
  }, false);
  assert.deepEqual(progress(470, 460), { ready: 300, total: 770, needed: 470, making: 10, queued: 460 });
  assert.deepEqual(progress(470, 450), { ready: 300, total: 770, needed: 470, making: 20, queued: 450 });
  assert.deepEqual(progress(465, 450), { ready: 305, total: 770, needed: 465, making: 15, queued: 450 });
  assert.deepEqual(progress(0, 0), { ready: 770, total: 770, needed: 0, making: 0, queued: 0 });
});

test('show only current, colored demand, including embedded mode and manually ended plans', () => {
  assert.equal(teamProgress({ ...view, liveTotal: 0 }, false), undefined);
  assert.equal(teamProgress(view, true), undefined);
  for (const status of ['offline', 'waiting', 'conflict', 'standalone']) {
    assert.equal(teamProgress({ ...view, sync: { status } }, false), undefined);
  }
  const embedded = { ...view, preparing: false, sync: { status: 'embedded' } };
  assert.deepEqual(teamProgress(embedded, false), teamProgress(view, false));
});
