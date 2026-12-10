import {Pcm16k} from './resamplePcm.js'
import * as store from './workStore.js'

/** A bounded lease controls sensors independently from the user's explicit sharing intent. */
export class StudentCapture {
  constructor({actor, event, csrf, onStatus}) {
    Object.assign(this, {actor, event, csrf, onStatus})
    this.running = false
    this.requested = false
    this.sequence = 0
    this.boot = crypto.randomUUID()
    this.pendingWrite = Promise.resolve()
    this.writes = []
    this.writing = false
    this.generation = 0
    this.sensorGeneration = 0
    this.renewing = false
  }

  async start(share) {
    if (this.requested || this.writes.length || document.hidden) throw Error('foreground_required')
    this.share = share
    this.requested = true
    this.generation++
    this.visibility = () => { if (document.hidden) this.stop('browser_background') }
    document.addEventListener('visibilitychange', this.visibility)
    this.timer = setInterval(() => this.tick(), 1000)
    this.renewTimer = setInterval(() => this.renew(), 3000)
    await this.renew()
  }

  async renew() {
    if (!this.requested || this.renewing) return
    this.renewing = true
    const generation = this.generation
    const started = performance.now()
    try {
      const feed = await store.request('/api/work/events/' + this.event + '/shares/' + this.share.id + '/feed/?' + new URLSearchParams({boot:this.boot, mono:String(Math.floor(started))}),
        this.actor, this.csrf)
      if (generation !== this.generation || !this.requested) return
      if (!feed.allowed) { this.stop(feed.reason || 'server_stopped'); return }
      const duration = Date.parse(feed.capture_until) - Date.parse(feed.server_time)
      if (!Number.isFinite(duration) || duration <= 0 || duration > 10000) {
        this.stop('invalid_server_lease')
        return
      }
      this.clock = feed.student_clock ? {ticket:feed.student_clock, rtt_ms:Math.ceil(performance.now()-started)} : null
      this.clockStart = Math.floor(started)
      this.deadline = started + duration
      if (performance.now() >= this.deadline) { this.pause('delayed_lease'); return }
      if (!this.running && !document.hidden) await this.openSensors()
    } catch (error) {
      if (generation !== this.generation || !this.requested) return
      const retryable = !error.status || [408,425,429].includes(error.status) || error.status >= 500 && error.status !== 507
      if (!retryable) { this.stop('server_request_denied'); return }
      if (!this.deadline || performance.now() >= this.deadline) this.pause('grant_expired')
      else this.onStatus('연결 재확인 중 · 현재 허용 만료까지 ' + Math.ceil((this.deadline-performance.now())/1000) + '초')
    } finally { this.renewing = false }
  }

  async openSensors() {
    if (!this.requested || this.running || this.opening || document.hidden || performance.now() >= this.deadline) return
    this.opening = true
    this.running = true
    const sensor = ++this.sensorGeneration
    try {
      if (this.share.channels.includes('location')) {
        this.gps = navigator.geolocation.watchPosition(
          position => {
            if (!this.running || sensor !== this.sensorGeneration) return
            const age = Date.now() - position.timestamp
            if (!(age >= 0 && age <= 10000)) return
            this.record('location', {lat:position.coords.latitude,lon:position.coords.longitude,
              accuracy_m:position.coords.accuracy},new Date(position.timestamp).toISOString(),Math.floor(performance.now()-age))
          },
          error => { if (error.code===1) this.stop('location_permission_denied'); else this.onStatus('위치 측정 대기') },
          {enableHighAccuracy:true,maximumAge:0,timeout:10000})
      }
      if (this.share.channels.includes('audio')) {
        const stream = await navigator.mediaDevices.getUserMedia({audio:true,video:false})
        if (!this.requested || !this.running || sensor !== this.sensorGeneration || performance.now() >= this.deadline) {
          stream.getTracks().forEach(track=>track.stop())
          return
        }
        this.stream = stream
        try { this.audio = new AudioContext({sampleRate:16000}) }
        catch (error) {
          if (error.name !== 'NotSupportedError') throw error
          this.audio = new AudioContext()
        }
        const converter = new Pcm16k(this.audio.sampleRate)
        this.source = this.audio.createMediaStreamSource(stream)
        this.processor = this.audio.createScriptProcessor(2048,1,1)
        this.mute = this.audio.createGain()
        this.mute.gain.value = 0
        this.source.connect(this.processor)
        this.processor.connect(this.mute)
        this.mute.connect(this.audio.destination)
        this.processor.onaudioprocess = event => {
          if (!this.running || sensor !== this.sensorGeneration) return
          const input=converter.convert(event.inputBuffer.getChannelData(0))
          if (!input.length) return
          const pcm=new Uint8Array(input.length*2)
          const view=new DataView(pcm.buffer)
          for(let i=0;i<input.length;i++){
            const sample=Math.max(-1,Math.min(1,input[i]))
            view.setInt16(i*2,sample<0?sample*32768:sample*32767,true)
          }
          let raw=''
          for(const value of pcm)raw+=String.fromCharCode(value)
          this.record('audio',{codec:'pcm_s16le',sample_rate:16000,channels:1,
            pcm:btoa(raw),presentation_time_us:Math.floor(performance.now()*1000),origin:'phone_microphone'})
        }
      }
      this.onStatus('공유 중 · 화면을 유지해 주세요')
    } catch (error) {
      this.stop('sensor_start_failed')
      this.onStatus('센서 시작 확인 필요 · '+error.name)
    } finally { this.opening = false }
  }

  record(kind,payload,observed=new Date().toISOString(),mono=Math.floor(performance.now())){
    if(!this.running)return
    if(performance.now()>=this.deadline){this.pause('grant_expired');return}
    if (this.clock && mono < this.clockStart + this.clock.rtt_ms) return
    const packet={request_id:crypto.randomUUID(),session_id:this.share.id,boot_id:this.boot,
      sequence:this.sequence++,monotonic_ms:mono,observed_at:observed,kind,payload,...(this.clock?{clock:this.clock}:{})}
    this.writes.push(packet)
    this.flushWrites()
    if(this.writes.length>=64)this.stop('local_storage_backlog')
  }

  flushWrites(){
    if(this.writing||!this.writes.length)return this.pendingWrite
    this.writing=true
    this.pendingWrite=(async()=>{
      while(this.writes.length){
        const group=this.writes.slice(0,16)
        try{
          await store.preservePackets(this.actor,this.event,group[0].session_id,group)
        }catch(error){
          this.stop('local_storage_error')
          this.onStatus('기기 저장 실패 · 화면 유지 필요 · 임시 대기 '+this.writes.length+'건')
          break
        }
        this.writes.splice(0,group.length)
      }
    })().finally(()=>{this.writing=false})
    return this.pendingWrite
  }

  async tick(){
    if(!this.requested)return
    if(!this.deadline||performance.now()>=this.deadline)this.pause('grant_expired')
    if(this.sending)return
    this.sending=true
    try{
      await store.sendPending(this.actor,this.event,this.csrf,this.share.id)
      const status=await store.packetStatus(this.actor,this.event,this.share.id)
      if(this.requested)this.onStatus((this.running?'공유 중':'일시 중지 · 재연결 대기')+' · 원본 '+status.total+' · 미확인 '+status.pending.length+' · 개별 확인 필요 '+status.suspect)
    }catch(error){if(this.requested)this.onStatus('전송 대조 대기 · 원본 보존')}
    finally{this.sending=false}
  }

  pause(reason){
    this.running=false
    this.sensorGeneration++
    if(this.gps!==undefined){navigator.geolocation.clearWatch(this.gps);this.gps=undefined}
    this.stream?.getTracks().forEach(track=>track.stop())
    this.stream=null
    this.processor?.disconnect();this.processor=null
    this.source?.disconnect();this.source=null
    this.audio?.close().catch(()=>{});this.audio=null
    this.onStatus('일시 중지 · '+reason+' · 같은 공유의 서버 허용 재확인 중')
  }

  stop(reason='student_stop'){
    this.requested=false
    this.generation++
    clearInterval(this.timer);clearInterval(this.renewTimer)
    document.removeEventListener('visibilitychange',this.visibility)
    this.pause(reason)
    this.onStatus('수집 중지 · '+reason+' · 미확인 원본 보존')
  }
}

