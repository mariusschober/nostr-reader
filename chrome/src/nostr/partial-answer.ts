/** A relay stopped in the middle of its answer. What it sent until then is valid and kept. */
export class PartialAnswer extends Error {
  constructor(readonly events: Array<{ id: string; created_at: number }>, message: string) { super(message); }
}
