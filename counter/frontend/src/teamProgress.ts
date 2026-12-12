import type { StationView } from './hooks/useInflationStation';

export function teamProgress(view: StationView, offline: boolean) {
  // On disconnect Counter keeps issued stock but clears pending requests.
  if (offline || (view.sync.status !== 'online' && view.sync.status !== 'embedded')) return;
  if (!view.liveTotal || (view.preparing && view.colors.some(c => c.planReady < c.target))) return;

  const needed = view.colors.reduce((n, c) => n + c.liveNeeded, 0);
  const queued = view.colors.reduce((n, c) => n + c.liveRemaining, 0);
  return {
    total: view.liveTotal,
    ready: view.liveTotal - needed,
    needed,
    making: needed - queued,
    queued,
  };
}
