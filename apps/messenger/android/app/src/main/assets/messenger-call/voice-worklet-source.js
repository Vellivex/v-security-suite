// SPDX-License-Identifier: GPL-3.0-or-later
// Bundled locally so the worklet never makes an independent fetch.
'use strict';
window.VellivexVoiceSource = String.raw`// SPDX-License-Identifier: GPL-3.0-or-later
'use strict';
// Same two crossfaded variable delays as MessengerVoicePitch.kt.
// One instance per live track. The input is interleaved, normalized PCM.
class MessengerVoicePitch {
  constructor(effect, rate, channels = 1) {
    if (!["Lower", "Higher", "Deep", "Bright"].includes(effect) ||
        !Number.isInteger(rate) || rate < 8000 || rate > 96000 ||
        (channels !== 1 && channels !== 2)) throw new Error("Unsupported voice effect")
    this.channels = channels
    this.step = {Lower:4, Higher:-5, Deep:7, Bright:-9}[effect]
    const half = Math.floor(rate * 16 / 1000)
    this.span = 2 * half * 20
    this.frames = 2 * half + 2
    this.memory = new Float32Array(this.frames * channels)
    this.cursor = 0
    this.phase = 0
  }
  sample(delay, channel) {
    let point = this.cursor - 1 - Math.floor(delay / 20)
    if (point < 0) point += this.frames
    const earlier = point === 0 ? this.frames - 1 : point - 1
    const a = this.memory[point * this.channels + channel]
    const b = this.memory[earlier * this.channels + channel]
    return a + (b - a) * (delay % 20) / 20
  }
  process(pcm, count = pcm.length) {
    if (!this.memory || !(pcm instanceof Float32Array) || !Number.isInteger(count) ||
        count < 0 || count > pcm.length || count % this.channels !== 0)
      throw new Error("Invalid voice buffer")
    let offset = 0
    while (offset < count) {
      const opposite = (this.phase + this.span / 2) % this.span
      const t = 2 * Math.min(this.phase, this.span - this.phase) / this.span
      const weight = t * t * (3 - 2 * t)
      for (let channel = 0; channel < this.channels; channel++) {
        const input = pcm[offset]
        if (!Number.isFinite(input)) throw new Error("Invalid voice sample")
        this.memory[this.cursor * this.channels + channel] = Math.min(1, Math.max(-1, input))
        const a = this.sample(this.phase, channel)
        const b = this.sample(opposite, channel)
        pcm[offset++] = b + weight * (a - b)
      }
      this.cursor = (this.cursor + 1) % this.frames
      this.phase = (this.phase + this.step + this.span) % this.span
    }
    return pcm
  }
  close() {
    if (this.memory) this.memory.fill(0)
    this.memory = null
  }
}

class VellivexVoiceProcessor extends AudioWorkletProcessor {
  constructor(options) {
    super();
    const {effect,muted} = options.processorOptions;
    this.effect = effect;
    this.muted = muted;
    this.pitch = new MessengerVoicePitch(effect,sampleRate);
    this.port.onmessage = ({data}) => {
      if (this.done) return;
      this.muted = data !== 'resume';
      this.pitch.close();
      if (data === 'close') this.done = true;
      else this.pitch = new MessengerVoicePitch(this.effect,sampleRate);
    };
  }
  process(inputs,outputs) {
    const out = outputs[0][0];
    out.fill(0);
    if (this.done) return false;
    const mic = inputs[0][0];
    if (!this.muted && mic && mic.length === out.length) {
      // Process a private scratch copy. If the worklet fails, the output
      // buffer never contains an unmodified microphone frame.
      if (this.frame?.length !== mic.length) this.frame = new Float32Array(mic.length);
      this.frame.set(mic);
      try { this.pitch.process(this.frame); out.set(this.frame); }
      finally { this.frame.fill(0); }
    }
    return true;
  }
}
registerProcessor('vellivex-pitch', VellivexVoiceProcessor);
`;
