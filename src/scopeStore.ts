export type ScopeSelection = { gameId?: number; environmentId?: number };
let selection: ScopeSelection = {};
export function getScopeSelection(): ScopeSelection {
  return selection;
}
export function setScopeSelection(next: ScopeSelection) {
  selection = next;
}
