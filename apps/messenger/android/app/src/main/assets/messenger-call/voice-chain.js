// SPDX-License-Identifier: GPL-3.0-or-later
'use strict';

// Local microphone input only. Never hand a caller the original track as
// a recovery path. Each application owns, mutes and stops its input clone.
window.VellivexVoiceChain = async (original, effect, muted, failed, packagedModule) => {
  if (original.kind !== 'audio' || original.readyState !== 'live' ||
      !['Lower','Higher','Deep','Bright'].includes(effect) || typeof failed !== 'function') throw Error();
  const input = original.clone();
  let context, node, source, output, track, closed = false;
  function close() {
    if (closed) return;
    closed = true;
    input.stop();
    if (node) {
      node.port.postMessage('close');
      node.port.close();
      node.disconnect();
    }
    source?.disconnect();
    output?.stream.getTracks().forEach(t => t.stop());
    if (context && context.state !== 'closed') context.close().catch(() => {});
  }
  function failure() { if (!closed) { close(); failed(); } }
  function mute(value) {
    if (closed) return;
    if (value) track.enabled = false;
    input.enabled = !value;
    node.port.postMessage(value ? 'mute' : 'resume');
    if (!value) track.enabled = true;
  }
  try {
    input.enabled = !muted;
    input.onended = failure;
    context = new AudioContext({latencyHint:'interactive'});
    if (packagedModule === '/element-call/vellivex-voice-processor.js') {
      await context.audioWorklet.addModule(packagedModule);
    } else {
      if (!window.VellivexVoiceSource || packagedModule !== undefined) throw Error();
      const url = URL.createObjectURL(new Blob([window.VellivexVoiceSource],{type:'application/javascript'}));
      try { await context.audioWorklet.addModule(url); }
      finally { URL.revokeObjectURL(url); }
    }
    if (closed) throw Error();
    source = context.createMediaStreamSource(new MediaStream([input]));
    node = new AudioWorkletNode(context,'vellivex-pitch',{
      numberOfInputs:1, numberOfOutputs:1, outputChannelCount:[1],
      channelCount:1, channelCountMode:'explicit', processorOptions:{effect,muted}
    });
    node.onprocessorerror = failure;
    output = context.createMediaStreamDestination();
    track = output.stream.getAudioTracks()[0];
    if (track.readyState !== 'live' || track === original || input === track) throw Error();
    track.enabled = !muted;
    track.onended = failure;
    source.connect(node).connect(output);
    await context.resume();
    if (context.state !== 'running' || closed) throw Error();
    context.onstatechange = () => { if (!closed && context.state !== 'running') failure(); };
    return {track,mute,close};
  } catch (error) { close(); throw error; }
};
