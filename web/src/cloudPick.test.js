import { test } from 'node:test'
import assert from 'node:assert/strict'
import { PICKED_ALL, PICKED_NONE, PICKED_SOME, pickAll, pickedState, toggleAll } from './cloudPick.js'

const clouds = (...ids) => ids.map((id) => ({ id }))

test('nothing, some and everything picked are told apart', () => {
  const providers = clouds('a', 'b', 'c')
  assert.equal(pickedState(providers, []), PICKED_NONE)
  assert.equal(pickedState(providers, ['b']), PICKED_SOME)
  assert.equal(pickedState(providers, ['c', 'a', 'b']), PICKED_ALL)
})

test('an id that is no longer offered does not count as picked', () => {
  const providers = clouds('a', 'b')
  assert.equal(pickedState(providers, ['gone']), PICKED_NONE)
  assert.equal(pickedState(providers, ['gone', 'a']), PICKED_SOME)
})

test('a selection at the cap is everything there is room for', () => {
  const providers = clouds('a', 'b', 'c')
  assert.equal(pickedState(providers, ['a', 'b'], 2), PICKED_ALL)
  assert.equal(pickedState(providers, ['a'], 2), PICKED_SOME)
})

test('no clouds at all is nothing picked', () => {
  assert.equal(pickedState([], []), PICKED_NONE)
  assert.deepEqual(pickAll([], []), [])
})

test('picking all keeps what was picked in place and adds the rest in list order', () => {
  const providers = clouds('a', 'b', 'c', 'd')
  assert.deepEqual(pickAll(providers, []), ['a', 'b', 'c', 'd'])
  assert.deepEqual(pickAll(providers, ['c', 'a']), ['c', 'a', 'b', 'd'])
})

test('picking all stops at the cap', () => {
  const providers = clouds('a', 'b', 'c', 'd')
  assert.deepEqual(pickAll(providers, ['d'], 3), ['d', 'a', 'b'])
  assert.deepEqual(pickAll(providers, ['d', 'c', 'b'], 3), ['d', 'c', 'b'])
})

test('picking all does not change the selection it was given', () => {
  const selected = ['b']
  pickAll(clouds('a', 'b'), selected)
  assert.deepEqual(selected, ['b'])
})

test('the row fills a list that is not full and clears one that is', () => {
  const providers = clouds('a', 'b', 'c')
  assert.deepEqual(toggleAll(providers, []), ['a', 'b', 'c'])
  assert.deepEqual(toggleAll(providers, ['b']), ['b', 'a', 'c'])
  assert.deepEqual(toggleAll(providers, ['b', 'a', 'c']), [])
})
