import { PartialAnswer } from "./partial-answer.js";

export interface ScanWindow { since: number; until: number; limit: number }
export interface ScanState {
  pending: ScanWindow[]; incompleteBuckets: number; startedAt: number;
  /** When the last scan that reached its end began, in seconds. */
  completedAt?: number;
}
interface TimedEvent { id: string; created_at: number }

const PAGE = 256;
/** Relays that answer with fewer events than this have nothing more; no relay caps lower. */
const FULL_ANSWER = 32;
/** Messages carry a time up to two days in the past (NIP-59); the rest allows for clocks that disagree. */
export const BACKDATED_SECS = 2 * 86400 + 2 * 3600;

/** Where the next scan has to begin so that nothing sent since the last complete one is missed. */
export function scanStart(earliest: number, state: ScanState | undefined, nowSecs: number): number {
  const completed = state?.completedAt;
  return completed && completed <= nowSecs + 600 ? Math.max(earliest, completed - BACKDATED_SECS) : earliest;
}

/**
 * Read a time span from the newest event to the oldest, page by page, nothing twice. An answer that
 * breaks off is used as far as it came, because relays send the newest first. Saturated seconds are
 * reported, never skipped as complete.
 */
export async function scanHistory<T extends TimedEvent>(options: {
  since: number; until: number; state?: ScanState; budget?: number; nowSecs?: number;
  query: (window: ScanWindow) => Promise<T[]>;
  checkpoint: (state: ScanState) => Promise<void>;
  consume?: (events: T[]) => Promise<void>;
  retainEvents?: boolean;
}): Promise<{ events: T[]; state: ScanState; complete: boolean }> {
  const state: ScanState = options.state?.pending.length
    ? structuredClone(options.state)
    : { pending: [{ since: options.since, until: options.until, limit: PAGE }], incompleteBuckets: 0,
        startedAt: options.nowSecs ?? options.until, completedAt: options.state?.completedAt };
  const found = new Map<string, T>();
  let retainedBytes = 0;
  let brokenOff = false;
  for (let step = 0; step < (options.budget ?? 8) && state.pending.length && !brokenOff; step++) {
    const window = state.pending[0]!;
    let events: T[];
    try {
      events = await options.query(window); // failed reads retain the window
    } catch (error) {
      if (!(error instanceof PartialAnswer) || !error.events.length) throw error;
      events = error.events as unknown as T[];
      brokenOff = true;
    }
    if (options.retainEvents !== false) for (const event of events) {
      if (event.created_at < window.since || event.created_at > window.until || found.has(event.id)) continue;
      retainedBytes += new TextEncoder().encode(JSON.stringify(event)).length;
      if (found.size >= 4096 || retainedBytes > 8 * 1024 * 1024) throw new Error("history collection budget exceeded");
      found.set(event.id, event);
    }
    await options.consume?.(events); // durable effects precede coverage advancement
    const oldest = events.reduce((time, event) => Math.min(time, event.created_at), window.until);
    if (brokenOff) {
      state.pending[0] = { ...window, until: Math.max(window.since, oldest) };
    } else {
      state.pending.shift();
      if (events.length >= Math.min(FULL_ANSWER, window.limit)) {
        if (oldest < window.until) state.pending.unshift({ ...window, until: Math.max(window.since, oldest) });
        else if (window.limit < 4096 && events.length >= window.limit) {
          state.pending.unshift({ ...window, limit: Math.min(4096, window.limit * 4) });
        } else {
          state.incompleteBuckets++;
          if (window.since < oldest) state.pending.unshift({ since: window.since, until: oldest - 1, limit: PAGE });
        }
      }
    }
    if (!state.pending.length) state.completedAt = Math.max(state.completedAt ?? 0, state.startedAt);
    await options.checkpoint(structuredClone(state));
  }
  return { events: [...found.values()], state, complete: state.pending.length === 0 && state.incompleteBuckets === 0 };
}
