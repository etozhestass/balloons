import assert from 'node:assert/strict';
import test from 'node:test';
import { canReduceStock } from '../src/sync.ts';

test('corrections are local during preparation before the first sync', () => {
  for (const status of ['embedded', 'standalone', 'waiting']) {
    assert.equal(canReduceStock({ status, pending: false, linked: false }), true);
  }
});

test('linked stations must be online and have no pending correction to reduce stock', () => {
  for (const status of ['offline', 'conflict', 'waiting']) {
    assert.equal(canReduceStock({ status, pending: false, linked: true }), false);
  }
  assert.equal(canReduceStock({ status: 'online', pending: true, linked: true }), false);
  assert.equal(canReduceStock({ status: 'online', pending: false, linked: true }), true);
});
