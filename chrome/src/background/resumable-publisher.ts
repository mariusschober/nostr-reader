export interface FragmentOutcome { state: string; at: number }
export interface PublicationSnapshot {
  relays: string[];
  payloadCount: number;
  progress: Record<string, Record<string, FragmentOutcome>>;
}

export const MANIFEST_REFRESH_MILLIS = 24 * 3_600_000;

/** Executes the production publication loop; all durable mutations are supplied
 * as short guarded transactions. No state lock spans a network operation. */
export async function publishFragments(options: {
  snapshot: PublicationSnapshot;
  current: () => Promise<boolean>;
  send: (index: number, relay: string) => Promise<FragmentOutcome>;
  checkpoint: (index: number, relay: string, outcome: FragmentOutcome) => Promise<boolean>;
  now?: () => number;
  /** Explicit receipt recovery needs fresh authenticated demand, not payload replay. */
  refreshManifest?: boolean;
  /** Max concurrent fragments in flight per relay (default 1; production uses 4). */
  concurrency?: number;
}): Promise<boolean> {
  const now = options.now ?? Date.now;
  const maxInFlight = Math.max(1, Math.floor(options.concurrency ?? 1));
  // Each relay advances independently. A slow redundant manifest must not
  // prevent the healthy quorum from receiving the document's later chunks.
  const results = await Promise.all(options.snapshot.relays.map(async relay => {
    const dueIndices: number[] = [];
    for (let index = 0; index < options.snapshot.payloadCount; index++) {
      const previous = options.snapshot.progress[String(index)]?.[relay];
      // A relay that accepted a piece has it. Only the manifest goes out again, once a day while no
      // receipt comes: that is enough to make the phone repeat a receipt that got lost.
      if (previous?.state === "OK_TRUE" &&
        !(index === 0 && (options.refreshManifest || now() - previous.at >= MANIFEST_REFRESH_MILLIS))) continue;
      dueIndices.push(index);
    }
    if (!dueIndices.length) return await options.current();
    let cursor = 0;
    let ok = true;
    const workerCount = Math.min(maxInFlight, dueIndices.length);
    await Promise.all(Array.from({ length: workerCount }, async () => {
      while (ok) {
        const nextPos = cursor++;
        if (nextPos >= dueIndices.length) return;
        const index = dueIndices[nextPos]!;
        if (!await options.current()) { ok = false; return; }
        const outcome = await options.send(index, relay);
        if (!await options.checkpoint(index, relay, outcome)) { ok = false; return; }
      }
    }));
    return ok;
  }));
  return results.every(Boolean) && await options.current();
}
