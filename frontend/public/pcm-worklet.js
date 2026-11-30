// Downsamples the microphone to 16 kHz mono and posts 100 ms frames (1600 samples,
// signed 16-bit) to the main thread. While `muted` is true the frames are all zeros,
// because the server needs a continuous stream to detect the end of an utterance.
const TARGET_RATE = 16000;
const FRAME_SAMPLES = 1600;

class PcmProcessor extends AudioWorkletProcessor {
  constructor() {
    super();
    this.ratio = sampleRate / TARGET_RATE;
    this.acc = 0;
    this.count = 0;
    this.phase = 0;
    this.buf = new Int16Array(FRAME_SAMPLES);
    this.len = 0;
    this.sumSq = 0;
    this.muted = false;
    this.port.onmessage = (e) => {
      if (typeof e.data.muted === 'boolean') this.muted = e.data.muted;
    };
  }

  process(inputs) {
    const channel = inputs[0] && inputs[0][0];
    if (!channel) return true;
    for (let i = 0; i < channel.length; i++) {
      this.acc += channel[i];
      this.count++;
      this.phase += 1;
      if (this.phase >= this.ratio) {
        const v = Math.max(-1, Math.min(1, this.acc / this.count));
        this.acc = 0;
        this.count = 0;
        this.phase -= this.ratio;
        const s = v < 0 ? v * 0x8000 : v * 0x7fff;
        this.sumSq += s * s;
        this.buf[this.len++] = this.muted ? 0 : s;
        if (this.len === FRAME_SAMPLES) {
          const level = Math.sqrt(this.sumSq / FRAME_SAMPLES) / 32768;
          this.port.postMessage({ frame: this.buf.buffer, level }, [this.buf.buffer]);
          this.buf = new Int16Array(FRAME_SAMPLES);
          this.len = 0;
          this.sumSq = 0;
        }
      }
    }
    return true;
  }
}

registerProcessor('pcm-processor', PcmProcessor);
