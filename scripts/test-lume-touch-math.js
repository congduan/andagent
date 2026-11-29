#!/usr/bin/env node
'use strict';

const assert = require('node:assert/strict');
const path = require('node:path');

const touchMath = require(path.resolve(__dirname, '../app/src/main/assets/lume/touch-math.js'));

function approxEqual(actual, expected, eps = 1e-6, label = '') {
  assert.ok(
    Math.abs(actual - expected) <= eps,
    `${label}: expected ${expected} (+/-${eps}), got ${actual}`
  );
}

let passed = 0;
function test(name, fn) {
  fn();
  passed += 1;
  console.log(`PASS ${name}`);
}

test('logicalScreenForShape returns 480x480 for square and 466x466 for round', () => {
  assert.deepEqual(touchMath.logicalScreenForShape('square'), { w: 480, h: 480 });
  assert.deepEqual(touchMath.logicalScreenForShape('round'), { w: 466, h: 466 });
  assert.deepEqual(touchMath.logicalScreenForShape('unknown'), { w: 480, h: 480 });
});

test('computeScale shrinks proportionally on narrow mobile viewports (<480px)', () => {
  // 375px viewport with 24px total outer padding + 24px panel padding => 327px wrap width
  approxEqual(touchMath.computeScale(327, 480), 327 / 480, 1e-9, '375px square scale');
  // 412px viewport (Pixel 7) => 364px wrap width
  approxEqual(touchMath.computeScale(364, 480), 364 / 480, 1e-9, '412px square scale');
  approxEqual(touchMath.computeScale(364, 466), 364 / 466, 1e-9, '412px round scale');
  // Full native width => 1.0
  approxEqual(touchMath.computeScale(480, 480), 1, 1e-9, '480px native scale');
  approxEqual(touchMath.computeScale(466, 466), 1, 1e-9, '466px native round scale');
});

test('computeScale guards zero, negative, and NaN inputs', () => {
  assert.equal(touchMath.computeScale(0, 480), 1);
  assert.equal(touchMath.computeScale(-10, 480), 1);
  assert.equal(touchMath.computeScale(360, 0), 1);
  assert.equal(touchMath.computeScale(NaN, 480), 1);
  assert.equal(touchMath.computeScale(360, Infinity), 1);
});

test('mapClientToLogical maps center and corners on 375px mobile viewport (square 480)', () => {
  const rect = { left: 24, top: 80, width: 327, height: 327 };
  const screen = touchMath.logicalScreenForShape('square');

  const topLeft = touchMath.mapClientToLogical(24, 80, rect, screen);
  approxEqual(topLeft.x, 0, 1e-6, 'topLeft.x');
  approxEqual(topLeft.y, 0, 1e-6, 'topLeft.y');

  const center = touchMath.mapClientToLogical(24 + 327 / 2, 80 + 327 / 2, rect, screen);
  approxEqual(center.x, 240, 1e-6, 'center.x');
  approxEqual(center.y, 240, 1e-6, 'center.y');

  const bottomRight = touchMath.mapClientToLogical(24 + 327, 80 + 327, rect, screen);
  approxEqual(bottomRight.x, 480, 1e-6, 'bottomRight.x');
  approxEqual(bottomRight.y, 480, 1e-6, 'bottomRight.y');
});

test('mapClientToLogical maps coordinates on 412px Pixel 7 viewport (round 466)', () => {
  const rect = { left: 24, top: 76, width: 364, height: 364 };
  const screen = touchMath.logicalScreenForShape('round');

  const center = touchMath.mapClientToLogical(24 + 182, 76 + 182, rect, screen);
  approxEqual(center.x, 233, 1e-6, 'round center.x');
  approxEqual(center.y, 233, 1e-6, 'round center.y');
  approxEqual(center.scaleX, 364 / 466, 1e-9, 'round scaleX');
  approxEqual(center.scaleY, 364 / 466, 1e-9, 'round scaleY');

  // Swipe delta: 100 CSS px right on 364px-wide wrap => 100 * (466 / 364) logical px
  const p0 = touchMath.mapClientToLogical(100, 200, rect, screen);
  const p1 = touchMath.mapClientToLogical(200, 200, rect, screen);
  approxEqual(p1.x - p0.x, (100 * 466) / 364, 1e-6, 'round swipe dx');
  approxEqual(p1.y - p0.y, 0, 1e-6, 'round swipe dy');
});

test('mapClientToLogical handles zero-sized rect safely without NaN', () => {
  const res = touchMath.mapClientToLogical(50, 50, { left: 0, top: 0, width: 0, height: 0 }, { w: 480, h: 480 });
  assert.deepEqual(res, { x: 0, y: 0, scaleX: 1, scaleY: 1 });
  assert.ok(Number.isFinite(res.x) && Number.isFinite(res.y));
});

console.log(`ALL ${passed} touch-math tests PASSED`);
