import { db } from './storage.js';

const CHUNK_INTERVAL = 4000;
const now = () => performance.now();
const isoNow = () => new Date().toISOString();
const makeId = () => globalThis.crypto?.randomUUID?.()
  || `rec-${Date.now()}-${Math.random().toString(36).slice(2, 10)}`;

function friendlyError(error) {
  switch (error?.name) {
    case 'NotAllowedError':
    case 'PermissionDeniedError':
      return '未获得麦克风权限。请在浏览器的网站设置中允许使用麦克风，再开始录音。';
    case 'NotFoundError':
    case 'DevicesNotFoundError':
      return '没有找到可用的麦克风，请检查手机的麦克风或耳机连接。';
    case 'NotReadableError':
    case 'TrackStartError':
      return '麦克风暂时无法使用，可能正被通话或其他应用占用。';
    case 'SecurityError':
      return '浏览器阻止了麦克风访问，请通过 HTTPS 打开并允许麦克风权限。';
    case 'NotSupportedError':
      return '当前浏览器不支持这种录音格式，请使用支持录音的安卓 Chrome 浏览器。';
    case 'QuotaExceededError':
      return '设备存储空间不足，录音无法继续保存。请导出已有录音并腾出空间。';
    case 'AbortError':
      return '麦克风启动被中断，请检查其他应用是否正在使用麦克风后重试。';
    default:
      return error?.message || '录音发生错误，请重新尝试。';
  }
}

/** Records one talk at a time. Audio stays in IndexedDB, in ordered chunks. */
export class MeetingRecorder extends EventTarget {
  constructor() {
    super();
    this._state = 'idle';
    this._record = null;
    this._recorder = null;
    this._stream = null;
    this._starting = false;
    this._stopping = false;
    this._stopPromise = null;
    this._operationPromise = null;
    this._writeQueue = Promise.resolve();
    this._storageError = null;
    this._error = null;
    this._warnings = new Map();
    this._lastSavedAt = null;
    this._elapsedBase = 0;
    this._segmentStarted = null;
    this._chunkIndex = 0;
    this._savedChunks = 0;
    this._savedDurationMs = 0;
    this._timer = null;
    this._level = 0;
    this._audioContext = null;
    this._source = null;
    this._analyser = null;
    this._sampleData = null;
    this._wakeLock = null;
    this._wakeLockRequest = null;
    this._trackListeners = [];
    this._recorderStarted = false;
    this._nativeStopped = false;
    this._nativeStopPromise = null;
    this._resolveNativeStop = null;
    this._hiddenDuringRecording = false;
    this._disposed = false;

    this._beforeUnload = (event) => {
      if (!this.snapshot().active && !this._starting) return;
      this._requestFlush();
      event.preventDefault();
      event.returnValue = '';
    };
    this._visibilityChange = () => this._onVisibilityChange();
    this._pageHide = () => {
      if (!this.snapshot().active) return;
      this._warn('background', '页面已离开前台，安卓可能中断录音。请保持页面打开，并在返回后检查录音。');
      this._requestFlush();
    };
    this._freeze = () => {
      if (!this.snapshot().active) return;
      this._hiddenDuringRecording = true;
      this._warn('background', '浏览器可能已冻结页面，后台录音无法保证连续，请返回后回听检查。');
      this._requestFlush();
    };
    globalThis.addEventListener?.('beforeunload', this._beforeUnload);
    globalThis.addEventListener?.('pagehide', this._pageHide);
    globalThis.document?.addEventListener('visibilitychange', this._visibilityChange);
    globalThis.document?.addEventListener('freeze', this._freeze);
  }

  snapshot() {
    return {
      active: this._state !== 'idle',
      state: this._state,
      id: this._record?.id || null,
      meetingId: this._record?.meetingId || null,
      talkId: this._record?.talkId || null,
      elapsedMs: Math.round(this._elapsed()),
      level: this._state === 'recording' ? this._level : 0,
      lastSavedAt: this._lastSavedAt,
      ...(this._error ? { error: this._error } : {}),
      ...(this._warnings.size ? { warning: [...this._warnings.values()].join(' ') } : {}),
    };
  }

  async start({ meetingId, talkId } = {}) {
    if (this._disposed) throw new Error('录音器已关闭，请刷新页面后重试。');
    if (this._starting || this._state !== 'idle') throw new Error('已有录音正在进行或保存，请先结束当前录音。');
    this._error = null;
    this._warnings.clear();
    this._lastSavedAt = null;
    this._emit();
    if (!globalThis.isSecureContext) {
      this._error = '录音需要安全连接。请通过 HTTPS 打开此应用；手机直接访问 HTTP 地址无法使用麦克风。';
      this._emit();
      throw new Error(this._error);
    }
    if (!globalThis.navigator?.mediaDevices?.getUserMedia || !globalThis.MediaRecorder) {
      this._error = '当前浏览器不支持网页录音，请使用支持麦克风录音的安卓 Chrome 浏览器。';
      this._emit();
      throw new Error(this._error);
    }
    if (!meetingId || !talkId) throw new Error('请先选择会议和报告，再开始录音。');

    this._starting = true;
    this._storageError = null;
    this._writeQueue = Promise.resolve();
    this._stopPromise = null;
    this._operationPromise = null;
    this._elapsedBase = 0;
    this._segmentStarted = null;
    this._chunkIndex = 0;
    this._savedChunks = 0;
    this._savedDurationMs = 0;
    this._level = 0;
    this._recorderStarted = false;
    this._nativeStopped = false;
    this._hiddenDuringRecording = false;

    try {
      await db.init();
      this._stream = await navigator.mediaDevices.getUserMedia({
        audio: { echoCancellation: true, noiseSuppression: true, autoGainControl: true },
        video: false,
      });
      if (this._disposed) throw new Error('录音器已关闭，麦克风启动已取消。');
      const mime = this._chooseMime();
      this._recorder = mime
        ? new MediaRecorder(this._stream, { mimeType: mime })
        : new MediaRecorder(this._stream);
      this._record = {
        id: makeId(),
        meetingId,
        talkId,
        name: `会议录音 ${new Date().toLocaleString('zh-CN')}`,
        mime: this._recorder.mimeType || mime || 'audio/webm',
        startedAt: isoNow(),
        endedAt: null,
        durationMs: 0,
        status: 'recording',
        chunkCount: 0,
        updatedAt: isoNow(),
      };
      // Refuse to record if the initial metadata cannot be stored.
      await db.put('recordings', { ...this._record });
      this._installRecorderEvents();
      this._installTrackEvents();
      const started = new Promise((resolve, reject) => {
        const recorder = this._recorder;
        const onStart = () => { cleanup(); resolve(); };
        const onError = (event) => { cleanup(); reject(event.error || new Error('录音启动失败。')); };
        const cleanup = () => {
          recorder.removeEventListener('start', onStart);
          recorder.removeEventListener('error', onError);
        };
        recorder.addEventListener('start', onStart, { once: true });
        recorder.addEventListener('error', onError, { once: true });
      });
      this._recorder.start(CHUNK_INTERVAL);
      this._recorderStarted = true;
      await started;
      this._starting = false;
      if (this._state === 'recording') {
        this._startMeter();
        this._timer = setInterval(() => {
          this._readLevel();
          this._emit();
        }, 1000);
        this._acquireWakeLock();
        if (document.visibilityState === 'hidden') this._onVisibilityChange();
      }
      return this.snapshot();
    } catch (error) {
      this._starting = false;
      this._error ||= friendlyError(error);
      if (this._recorderStarted) {
        await this.stop('interrupted');
      } else {
        if (this._record) {
          const failedRecord = {
            ...this._record, status: 'interrupted', endedAt: isoNow(), updatedAt: isoNow(),
          };
          try { await db.put('recordings', failedRecord); } catch { /* Original failure remains visible. */ }
        }
        await this._releaseResources();
        this._state = 'idle';
        this._record = null;
        this._emit();
      }
      throw new Error(this._error || friendlyError(error));
    }
  }

  async pause() {
    if (this._operationPromise) await this._operationPromise;
    if (this._state === 'paused') return this.snapshot();
    if (this._state !== 'recording' || !this._recorder) return this.snapshot();
    this._operationPromise = this._changeRecorderState('pause', () => {
      this._requestFlush();
      this._recorder.pause();
    });
    try {
      await this._operationPromise;
      await this._writeQueue;
      return this.snapshot();
    } finally {
      this._operationPromise = null;
    }
  }

  async resume() {
    if (this._operationPromise) await this._operationPromise;
    if (this._state === 'recording') return this.snapshot();
    if (this._state !== 'paused' || !this._recorder) return this.snapshot();
    this._operationPromise = this._changeRecorderState('resume', () => this._recorder.resume());
    try {
      await this._operationPromise;
      await this._writeQueue;
      return this.snapshot();
    } finally {
      this._operationPromise = null;
    }
  }

  async stop(reason = 'complete') {
    if (this._stopPromise) return this._stopPromise;
    if (!this._record) return null;
    this._stopPromise = this._finishStop(reason);
    return this._stopPromise;
  }

  async _finishStop(reason) {
    this._stopping = true;
    this._freezeElapsed();
    this._state = 'saving';
    this._level = 0;
    this._emit();
    if (this._timer) clearInterval(this._timer);
    this._timer = null;
    this._releaseWakeLock();
    let finalRecord;
    let slowSaveTimer;
    try {
      if (this._recorderStarted && !this._nativeStopped) {
        slowSaveTimer = setTimeout(() => {
          this._warn('saving', '浏览器正在结束录音，请保持页面打开，等待最后一段音频保存完成。');
        }, 6000);
        if (this._recorder.state !== 'inactive') {
          try { this._recorder.stop(); }
          catch (error) {
            this._error ||= friendlyError(error);
            reason = 'interrupted';
          }
        }
        // The stop event is delivered AFTER the final dataavailable event.
        // Never declare idle while the final blob is still being delivered.
        await this._nativeStopPromise;
      }
      await this._writeQueue;
      const interrupted = reason !== 'complete' || Boolean(this._storageError) || Boolean(this._error);
      finalRecord = {
        ...this._record,
        status: interrupted ? 'interrupted' : 'complete',
        endedAt: isoNow(),
        updatedAt: isoNow(),
        durationMs: this._storageError ? this._savedDurationMs : Math.round(this._elapsedBase),
        chunkCount: this._savedChunks,
      };
      if (!this._savedChunks) {
        finalRecord.status = 'interrupted';
        this._error ||= '本次没有保存到可播放的音频片段，请检查麦克风后重新录音。';
      }
      try {
        await db.put('recordings', finalRecord);
      } catch (error) {
        this._onStorageFailure(error);
        finalRecord.status = 'interrupted';
      }
      return finalRecord;
    } finally {
      clearTimeout(slowSaveTimer);
      this._warnings.delete('saving');
      await this._releaseResources();
      this._record = null;
      this._state = 'idle';
      this._elapsedBase = 0;
      this._segmentStarted = null;
      this._starting = false;
      this._stopping = false;
      this._emit();
    }
  }

  async recoverInterrupted() {
    await db.init();
    const records = await db.all('recordings');
    const stale = records.filter((record) => ['recording', 'paused'].includes(record.status)
      && record.id !== this._record?.id);
    if (!stale.length) return [];
    const chunks = await db.all('chunks');
    const counts = new Map();
    for (const chunk of chunks) {
      if (chunk.blob?.size > 0) counts.set(chunk.recordingId, (counts.get(chunk.recordingId) || 0) + 1);
    }
    const recovered = [];
    for (const record of stale) {
      const updated = {
        ...record,
        status: 'interrupted',
        endedAt: record.endedAt || record.updatedAt || isoNow(),
        updatedAt: isoNow(),
        durationMs: Number.isFinite(record.durationMs) ? record.durationMs : 0,
        chunkCount: counts.get(record.id) || 0,
      };
      await db.put('recordings', updated);
      recovered.push(updated);
    }
    return recovered;
  }

  async dispose() {
    this._disposed = true;
    await this.stop('interrupted');
    await this._releaseResources();
    globalThis.removeEventListener?.('beforeunload', this._beforeUnload);
    globalThis.removeEventListener?.('pagehide', this._pageHide);
    globalThis.document?.removeEventListener('visibilitychange', this._visibilityChange);
    globalThis.document?.removeEventListener('freeze', this._freeze);
  }

  _chooseMime() {
    if (!MediaRecorder.isTypeSupported) return '';
    return ['audio/webm;codecs=opus', 'audio/webm', 'audio/mp4', 'audio/ogg;codecs=opus']
      .find((mime) => MediaRecorder.isTypeSupported(mime)) || '';
  }

  _installRecorderEvents() {
    const recorder = this._recorder;
    this._nativeStopPromise = new Promise((resolve) => { this._resolveNativeStop = resolve; });
    recorder.addEventListener('start', () => {
      if (!this._record || this._stopping) return;
      this._record.startedAt = isoNow();
      this._segmentStarted = now();
      this._state = 'recording';
      this._queueMetadata();
      this._emit();
    });
    recorder.addEventListener('pause', () => {
      if (!this._record || this._stopping) return;
      this._freezeElapsed();
      this._state = 'paused';
      this._record.status = 'paused';
      this._level = 0;
      this._releaseWakeLock();
      this._queueMetadata();
      this._emit();
    });
    recorder.addEventListener('resume', () => {
      if (!this._record || this._stopping) return;
      this._segmentStarted = now();
      this._state = 'recording';
      this._record.status = 'recording';
      this._queueMetadata();
      this._acquireWakeLock();
      this._emit();
    });
    recorder.addEventListener('dataavailable', (event) => {
      if (!event.data?.size || !this._record || this._storageError) return;
      const recordingId = this._record.id;
      const index = this._chunkIndex++;
      // Sampling here keeps the saved prefix's duration independent of slow writes.
      const durationMs = Math.round(this._elapsed());
      const capturedAt = isoNow();
      const chunk = { id: `${recordingId}-${index}`, recordingId, index, blob: event.data };
      this._queueWrite(async () => {
        const savedRecord = {
          ...this._record,
          durationMs,
          chunkCount: this._savedChunks + 1,
          updatedAt: capturedAt,
        };
        await db.batch([
          { store: 'chunks', type: 'put', value: chunk },
          { store: 'recordings', type: 'put', value: savedRecord },
        ]);
        this._savedChunks += 1;
        this._savedDurationMs = durationMs;
        this._record.durationMs = savedRecord.durationMs;
        this._record.chunkCount = this._savedChunks;
        this._record.updatedAt = savedRecord.updatedAt;
        this._lastSavedAt = isoNow();
        this._emit();
      });
    });
    recorder.addEventListener('error', (event) => {
      this._error = `录音已中断：${friendlyError(event.error)}`;
      this._emit();
      this.stop('interrupted').catch(() => {});
    });
    recorder.addEventListener('stop', () => {
      this._nativeStopped = true;
      this._resolveNativeStop?.();
      if (!this._stopping && this._record) {
        this._warn('interrupted', '浏览器已停止麦克风录音，已保存的片段会保留。');
        this.stop('interrupted').catch(() => {});
      }
    });
  }

  _installTrackEvents() {
    for (const track of this._stream.getAudioTracks()) {
      const onEnded = () => this._interrupt('麦克风连接已结束，录音已中断，已保存的片段会保留。');
      const onMute = () => this._interrupt('麦克风已被系统暂停，录音已中断，已保存的片段会保留。');
      track.addEventListener('ended', onEnded);
      track.addEventListener('mute', onMute);
      this._trackListeners.push([track, 'ended', onEnded], [track, 'mute', onMute]);
    }
  }

  _interrupt(message) {
    if (!this._record || this._stopping) return;
    this._error = message;
    this._emit();
    this.stop('interrupted').catch(() => {});
  }

  _queueWrite(operation) {
    this._writeQueue = this._writeQueue.then(() => {
      // A MediaRecorder fragment may depend on every fragment before it. Once a
      // transaction fails, never commit later queued fragments and create a gap.
      if (this._storageError) return;
      return operation();
    }).catch((error) => {
      this._onStorageFailure(error);
    });
    return this._writeQueue;
  }

  _queueMetadata() {
    return this._queueWrite(() => this._saveMetadata());
  }

  async _saveMetadata() {
    if (!this._record) return;
    this._record.durationMs = this._savedDurationMs;
    this._record.chunkCount = this._savedChunks;
    this._record.updatedAt = isoNow();
    await db.put('recordings', { ...this._record });
  }

  _onStorageFailure(error) {
    this._storageError ||= error;
    this._error = `录音保存失败：${friendlyError(error)} 已保存的音频片段会保留；未保存的内容可能丢失。`;
    this._emit();
    if (this._record && !this._stopping) {
      queueMicrotask(() => this.stop('interrupted').catch(() => {}));
    }
  }

  _changeRecorderState(eventName, action) {
    const recorder = this._recorder;
    return new Promise((resolve, reject) => {
      const cleanup = () => {
        recorder.removeEventListener(eventName, onEvent);
        recorder.removeEventListener('stop', onStop);
        recorder.removeEventListener('error', onError);
      };
      const onEvent = () => { cleanup(); resolve(); };
      const onStop = () => { cleanup(); resolve(); };
      const onError = (event) => { cleanup(); reject(new Error(friendlyError(event.error))); };
      recorder.addEventListener(eventName, onEvent, { once: true });
      recorder.addEventListener('stop', onStop, { once: true });
      recorder.addEventListener('error', onError, { once: true });
      try { action(); } catch (error) { cleanup(); reject(new Error(friendlyError(error))); }
    });
  }

  _requestFlush() {
    if (!this._recorder || this._recorder.state === 'inactive') return;
    try { this._recorder.requestData(); } catch { /* stop() still emits the final data. */ }
  }

  _elapsed() {
    return this._elapsedBase + (this._segmentStarted === null ? 0 : Math.max(0, now() - this._segmentStarted));
  }

  _freezeElapsed() {
    this._elapsedBase = this._elapsed();
    this._segmentStarted = null;
  }

  _startMeter() {
    try {
      const AudioContextClass = globalThis.AudioContext || globalThis.webkitAudioContext;
      if (!AudioContextClass) return;
      this._audioContext = new AudioContextClass();
      this._source = this._audioContext.createMediaStreamSource(this._stream);
      this._analyser = this._audioContext.createAnalyser();
      this._analyser.fftSize = 256;
      this._sampleData = new Uint8Array(this._analyser.fftSize);
      this._source.connect(this._analyser);
      this._audioContext.resume().catch(() => {});
    } catch { /* Level display is optional; recording itself remains available. */ }
  }

  _readLevel() {
    if (this._state !== 'recording' || !this._analyser || !this._sampleData) {
      this._level = 0;
      return;
    }
    try {
      this._analyser.getByteTimeDomainData(this._sampleData);
      let squareSum = 0;
      for (const value of this._sampleData) squareSum += ((value - 128) / 128) ** 2;
      this._level = Math.min(1, Math.sqrt(squareSum / this._sampleData.length) * 3);
    } catch { this._level = 0; }
  }

  async _acquireWakeLock() {
    if (this._state !== 'recording' || document.visibilityState === 'hidden' || this._wakeLock || this._wakeLockRequest) return;
    if (!navigator.wakeLock?.request) {
      this._warn('wakelock', '此浏览器无法保持屏幕常亮，请手动保持屏幕点亮，避免锁屏中断录音。');
      return;
    }
    try {
      this._wakeLockRequest = navigator.wakeLock.request('screen');
      const lock = await this._wakeLockRequest;
      if (this._state !== 'recording' || document.visibilityState === 'hidden') {
        await lock.release();
        return;
      }
      this._wakeLock = lock;
      this._warnings.delete('wakelock');
      lock.addEventListener('release', () => {
        if (this._wakeLock === lock) this._wakeLock = null;
        if (this._state === 'recording' && document.visibilityState === 'visible') {
          this._warn('wakelock', '屏幕常亮已失效，请避免锁屏，并检查手机是否开启了省电模式。');
        }
      }, { once: true });
      this._emit();
    } catch {
      if (this._state === 'recording') this._warn('wakelock', '无法保持屏幕常亮，请避免锁屏，并检查手机的省电设置。');
    } finally {
      this._wakeLockRequest = null;
    }
  }

  async _releaseWakeLock() {
    const lock = this._wakeLock;
    this._wakeLock = null;
    if (lock) {
      try { await lock.release(); } catch { /* Already released by the browser. */ }
    }
  }

  _onVisibilityChange() {
    if (!this.snapshot().active) return;
    if (document.visibilityState === 'hidden') {
      if (this._state === 'recording') {
        this._hiddenDuringRecording = true;
        this._warn('background', '页面已转入后台，安卓可能暂停麦克风；锁屏录音无法保证连续，请尽量保持页面在前台。');
        this._requestFlush();
      }
    } else {
      if (this._hiddenDuringRecording) {
        this._warn('background', '已返回页面。刚才的锁屏或后台录音可能有中断，时间标记也可能偏移，请回听确认。');
      }
      if (this._state === 'recording') this._acquireWakeLock();
    }
  }

  async _releaseResources() {
    if (this._timer) clearInterval(this._timer);
    this._timer = null;
    for (const [track, name, handler] of this._trackListeners) track.removeEventListener(name, handler);
    this._trackListeners = [];
    for (const track of this._stream?.getTracks() || []) track.stop();
    this._stream = null;
    this._recorder = null;
    this._source?.disconnect();
    this._source = null;
    this._analyser = null;
    this._sampleData = null;
    if (this._audioContext) {
      try { await this._audioContext.close(); } catch { /* Context may already be closed. */ }
    }
    this._audioContext = null;
    await this._releaseWakeLock();
    this._level = 0;
  }

  _warn(key, message) {
    this._warnings.set(key, message);
    this._emit();
  }

  _emit() {
    this.dispatchEvent(new Event('change'));
  }
}
