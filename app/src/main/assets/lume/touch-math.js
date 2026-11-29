/* Pure coordinate and viewport scaling math for Lume mobile playground. */
(function (global) {
  function logicalScreenForShape(shape) {
    return shape === 'round' ? { w: 466, h: 466 } : { w: 480, h: 480 };
  }

  function computeScale(wrapWidth, logicalWidth) {
    const w = Number(wrapWidth);
    const lw = Number(logicalWidth);
    if (!Number.isFinite(w) || !Number.isFinite(lw) || w <= 0 || lw <= 0) {
      return 1;
    }
    return w / lw;
  }

  function mapClientToLogical(clientX, clientY, rect, logicalScreen) {
    const lw = logicalScreen && Number(logicalScreen.w) > 0 ? Number(logicalScreen.w) : 480;
    const lh = logicalScreen && Number(logicalScreen.h) > 0 ? Number(logicalScreen.h) : 480;
    if (!rect || !(rect.width > 0) || !(rect.height > 0)) {
      return { x: 0, y: 0, scaleX: 1, scaleY: 1 };
    }
    const scaleX = rect.width / lw;
    const scaleY = rect.height / lh;
    const x = (Number(clientX) - Number(rect.left)) / scaleX;
    const y = (Number(clientY) - Number(rect.top)) / scaleY;
    return { x, y, scaleX, scaleY };
  }

  const api = {
    logicalScreenForShape,
    computeScale,
    mapClientToLogical,
  };

  global.LumeTouchMath = api;
  if (typeof module !== 'undefined' && module.exports) {
    module.exports = api;
  }
})(typeof window === 'undefined' ? globalThis : window);
