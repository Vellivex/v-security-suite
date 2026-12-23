'use strict';
// Enable only on the packaged conference page for an opted-in video call.
// Preserve the camera, audio and all mandatory constraints requested by the widget.
(() => {
  const media = navigator.mediaDevices;
  const capture = media?.getUserMedia;
  if (typeof capture !== 'function') return;
  function limited(value, goal, ceiling) {
    const input = typeof value === 'number' ? {ideal:value} : value || {};
    if (input.exact !== undefined || input.min > ceiling) return value;
    const max = Math.min(input.max ?? ceiling, ceiling);
    const ideal = Math.max(input.min ?? 0, Math.min(input.ideal ?? goal, goal, max));
    return {...input,ideal,max};
  }
  try {
    media.getUserMedia = function(request) {
      if (!request?.video) return capture.call(this,request);
      const video = request.video === true ? {} : request.video;
      return capture.call(this,{...request,video:{...video,
        width:limited(video.width,320,384),height:limited(video.height,240,288),
        frameRate:limited(video.frameRate,10,12)}});
    };
  } catch { /* A read-only WebView retains the widget's native capture settings. */ }
})();
