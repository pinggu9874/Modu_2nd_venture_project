/** Area averaging uses integer phase units, including across callback boundaries. */
export class Pcm16k {
  constructor(inputRate) {
    if (!Number.isInteger(inputRate) || inputRate < 16000 || inputRate > 192000)
      throw Error('unsupported_microphone_sample_rate')
    this.inputRate = inputRate
    this.weight = 0
    this.total = 0
  }
  convert(input) {
    if (this.inputRate === 16000) return input
    const output = new Float32Array(Math.floor((this.weight + input.length * 16000) / this.inputRate))
    let n = 0
    for (const sample of input) {
      let remaining = 16000
      while (remaining > 0) {
        const used = Math.min(this.inputRate - this.weight, remaining)
        this.total += sample * used
        this.weight += used
        remaining -= used
        if (this.weight === this.inputRate) {
          output[n++] = this.total / this.inputRate
          this.weight = 0
          this.total = 0
        }
      }
    }
    return output
  }
}

