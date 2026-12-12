export interface SyncStatus {
  status: 'embedded' | 'standalone' | 'waiting' | 'online' | 'offline' | 'conflict'
  lastSyncMs: number | null
  pending: boolean
  linked: boolean
}

// Before Balloons has ever received stock, all corrections are local.
export function canReduceStock(sync: SyncStatus) {
  return sync.status === 'embedded' || (!sync.pending && (!sync.linked || sync.status === 'online'));
}
