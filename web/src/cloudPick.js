/* Picking every cloud at once.

   The picker's rows are ticked one at a time, which is the right grain for
   three clouds and a chore for eleven. These are the two questions the
   "select all" row above them asks, kept apart from the row so they can be
   answered without a browser.

   `providers` is the list as the picker shows it, `selected` the ids already
   picked in the order they were picked, and `cap` how many may be picked. */

export const PICKED_NONE = 'none'
export const PICKED_SOME = 'some'
export const PICKED_ALL = 'all'

/* How much of what could be picked is picked. "All" is every cloud there is
   room for: with more clouds than the cap allows, a full selection is all of
   them that a file can go to, and the row should say so rather than sit
   forever half ticked. */
export function pickedState(providers, selected, cap = providers.length) {
  const offered = new Set(providers.map((p) => p.id))
  const picked = selected.filter((id) => offered.has(id)).length
  if (picked === 0) return PICKED_NONE
  return picked >= Math.min(providers.length, cap) ? PICKED_ALL : PICKED_SOME
}

/* Every cloud, up to the cap. What was already picked keeps its place — a
   cloud's place is its shard number — and the rest follow in the order the
   list shows them. */
export function pickAll(providers, selected, cap = providers.length) {
  const out = selected.slice(0, cap)
  const have = new Set(out)
  for (const { id } of providers) {
    if (out.length >= cap) break
    if (!have.has(id)) out.push(id)
  }
  return out
}

/* What a click on the row does: everything, unless everything is already
   picked, in which case nothing. A half-picked list fills rather than clears,
   because filling loses no choice that clearing would have kept. */
export function toggleAll(providers, selected, cap = providers.length) {
  return pickedState(providers, selected, cap) === PICKED_ALL
    ? []
    : pickAll(providers, selected, cap)
}
