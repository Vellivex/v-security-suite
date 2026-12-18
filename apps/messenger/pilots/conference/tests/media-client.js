// Synthetic voices and camera frames for the private conference capacity test.
const { Room, RoomEvent, Track, BaseKeyProvider, createKeyMaterialFromBuffer } = window.LivekitClient;

class ParticipantKeys extends BaseKeyProvider {
    constructor() {
        super({ sharedKey: false, ratchetWindowSize: 0, failureTolerance: -1 });
    }
    async load(ring) {
        for (const [source, value] of Object.entries(ring)) {
            const bytes = Uint8Array.from(atob(value), ch => ch.charCodeAt(0));
            if (bytes.length !== 16) throw Error('Unexpected key length');
            try {
                const material = await createKeyMaterialFromBuffer(bytes.buffer);
                this.onSetEncryptionKey(material, source, 3);
            } finally { bytes.fill(0); }
        }
        if (this.getKeys().length !== 20) throw Error('Missing sender key');
    }
}

// Only record enums and counts for diagnostics. SDP, IP addresses and credentials stay private.
window.iceDiagnostics = [];
const sessions = new Set();
// Pin the synthetic test's network profile at the browser boundary for every
// transport, including those recreated when a contender retries admission.
let fixtureRelay;
function fixtureOptions(value) {
    if (!fixtureRelay) return value;
    return { ...value, iceServers: [fixtureRelay], iceTransportPolicy: 'relay' };
}
window.RTCPeerConnection = class extends RTCPeerConnection {
    constructor(...options) {
        super(fixtureOptions(options[0]));
        sessions.add(this);
        const record = { ice: this.iceConnectionState, gathering: this.iceGatheringState, local: 0, remote: 0, localTypes: [], remoteTypes: [], successfulPairs: 0 };
        window.iceDiagnostics.push(record);
        this.safeCounts = record;
        this.addEventListener('iceconnectionstatechange', async () => {
            record.ice = this.iceConnectionState;
            const stats = await this.getStats().catch(() => null);
            if (stats) record.successfulPairs = [...stats.values()].filter(entry =>
                entry.type === 'candidate-pair' && entry.state === 'succeeded').length;
        });
        this.addEventListener('icegatheringstatechange', () => { record.gathering = this.iceGatheringState; });
        this.addEventListener('icecandidate', event => {
            if (event.candidate?.type) {
                record.local++;
                const kind = event.candidate.type + '/' + event.candidate.protocol;
                if (!record.localTypes.includes(kind)) record.localTypes.push(kind);
            }
        });
        this.addEventListener('signalingstatechange', () => {
            if (this.remoteDescription) record.remote = Math.max(record.remote, (this.remoteDescription.sdp.match(/^a=candidate:/gm) || []).length);
        });
    }

    setConfiguration(value) {
        return super.setConfiguration(fixtureOptions(value));
    }

    addIceCandidate(candidate) {
        if (candidate?.candidate) {
            this.safeCounts.remote++;
            const parsed = new RTCIceCandidate(candidate);
            const kind = parsed.type + '/' + parsed.protocol;
            if (!this.safeCounts.remoteTypes.includes(kind)) this.safeCounts.remoteTypes.push(kind);
        }
        return super.addIceCandidate(candidate);
    }
};

// The first five bands identify the source's seat, numbered 1 through 20.
// The sixth alternates so a frozen image cannot count as moving video.
function drawMarker(context, seat, frame) {
    const code = seat | ((Math.floor(frame / 3) % 2) << 5);
    for (let bit = 0; bit < 6; bit++) {
        context.fillStyle = code & (1 << bit) ? '#eeeeee' : '#101010';
        context.fillRect(bit * 16, 0, 16, 64);
    }
}

function readMarker(context, image) {
    context.drawImage(image, 0, 0, 96, 64);
    const pixels = context.getImageData(0, 32, 96, 1).data;
    let code = 0;
    for (let bit = 0; bit < 6; bit++) {
        const value = pixels[(bit * 16 + 8) * 4];
        if (value >= 80 && value <= 175) return null;
        if (value > 175) code |= 1 << bit;
    }
    const seat = code & 31;
    if (seat < 1 || seat > 20) return null;
    return { seat, phase: code >> 5 };
}

// Keep report IDs, SSRCs and connection references inside this synthetic browser.
// A stats ID is local to one peer connection. Remote reports, header counters
// and retransmission sub-counters are not additional payload streams.
async function localRtpSnapshot() {
    const result = new Map();
    for (const pc of sessions) {
        if (pc.connectionState === 'closed') continue;
        const start = performance.now();
        const stats = await pc.getStats();
        const end = performance.now();
        const rows = new Map();
        for (const s of stats.values()) {
            if (s.type !== 'inbound-rtp' && s.type !== 'outbound-rtp') continue;
            const incoming = s.type === 'inbound-rtp';
            const bytes = incoming ? s.bytesReceived : s.bytesSent;
            if (!['video', 'audio'].includes(s.kind) || typeof s.id !== 'string' || !s.id ||
                rows.has(s.id) || !Number.isSafeInteger(s.ssrc) || s.ssrc < 0 ||
                !Number.isSafeInteger(bytes) || bytes < 0 || !Number.isFinite(s.timestamp)) {
                throw Error('Invalid local RTP stats');
            }
            rows.set(s.id, { field: s.kind + (incoming ? '_rx' : '_tx'),
                ssrc: s.ssrc, bytes, stamp: s.timestamp });
        }
        if (rows.size) result.set(pc, { start, end, rows });
    }
    return result;
}

function rtpWindow(first, last) {
    if (!first?.size || last.size !== first.size) throw Error('RTP transport changed');
    const totals = {};
    for (const key of ['audio_rx', 'audio_tx', 'video_rx', 'video_tx']) {
        totals[key] = { bytes: 0, bps: 0, activeReports: 0 };
    }
    let minMs = Infinity, maxMs = 0;
    for (const [pc, current] of last) {
        const prior = first.get(pc);
        if (!prior || current.rows.size !== prior.rows.size) throw Error('RTP stream set changed');
        for (const [id, row] of current.rows) {
            const was = prior.rows.get(id);
            if (!was || was.field !== row.field || was.ssrc !== row.ssrc || row.bytes < was.bytes) {
                throw Error('RTP stream changed or counter reset');
            }
            // RTCStats timestamps are milliseconds. Check each report against the
            // page's monotonic clock with a small allowance for cached stats.
            const ms = row.stamp - was.stamp;
            if (!(ms >= 9000 && ms <= 30000 && ms >= current.start - prior.end - 500 &&
                ms <= current.end - prior.start + 500)) throw Error('Invalid RTP sample interval');
            const delta = row.bytes - was.bytes;
            if (!delta) continue;
            minMs = Math.min(minMs, ms);
            maxMs = Math.max(maxMs, ms);
            const total = totals[row.field];
            total.bytes += delta;
            total.bps += delta * 8000 / ms;
            total.activeReports++;
        }
    }
    if (!Object.values(totals).every(x => x.activeReports > 0 && Number.isSafeInteger(x.bytes))) {
        throw Error('A browser RTP direction did not progress');
    }
    return { minMs, maxMs, totals };
}

class TestPhone {
    async beginPayloadWindow() {
        if (!this.room.isE2EEEnabled) throw Error('Missing media encryption');
        this.payloadStart = await localRtpSnapshot();
    }

    async finishPayloadWindow() {
        const first = this.payloadStart;
        this.payloadStart = null;
        if (!this.room.isE2EEEnabled) throw Error('Missing media encryption');
        return rtpWindow(first, await localRtpSnapshot());
    }

    async receivedMediaBytes() {
        // Codec loss concealment can play synthetic audio after transport loss.
        // Count actual received media here instead of decoder output.
        let bytes = 0;
        for (const pc of sessions) {
            if (pc.connectionState === 'closed') continue;
            const stats = await pc.getStats();
            for (const s of stats.values()) {
                if (s.type === 'inbound-rtp') bytes += s.bytesReceived || 0;
            }
        }
        return bytes;
    }

    async selectedRelays() {
        const chosen = [];
        // A sampled in-progress check must finish on the same selected pair.
        // Keep these handles in this browser only, and only until confirmation.
        const outstanding = this.pendingRelayChecks || new Map();
        const pending = new Map();
        for (const pc of sessions) {
            if (pc.connectionState === 'closed') continue;
            const stats = await pc.getStats();
            for (const transport of stats.values()) {
                if (transport.type !== 'transport' || !transport.selectedCandidatePairId) continue;
                const pair = stats.get(transport.selectedCandidatePairId);
                const local = stats.get(pair?.localCandidateId);
                if (pc.getConfiguration().iceTransportPolicy !== 'relay') throw Error('Direct connection policy');
                if (local?.candidateType !== 'relay') throw Error('Local candidate type ' + local?.candidateType);
                if (!['udp', 'tcp'].includes(local.relayProtocol)) throw Error('Missing relay transport');
                const previous = outstanding.get(pc);
                if (previous?.has(transport.id)) {
                    if (previous.get(transport.id) !== transport.selectedCandidatePairId) {
                        throw Error('Selected relay pair replaced before confirmation');
                    }
                    previous.delete(transport.id);
                    if (!previous.size) outstanding.delete(pc);
                }
                // ICE checks can be in progress at any sampling point. Inspect all
                // the other routes now, even if this one needs another observation.
                if (pair.state === 'in-progress') {
                    if (!pending.has(pc)) pending.set(pc, new Map());
                    pending.get(pc).set(transport.id, transport.selectedCandidatePairId);
                }
                else if (pair.state !== 'succeeded') throw Error('Pair state ' + pair.state);
                chosen.push(local.relayProtocol);
            }
        }
        if (outstanding.size) throw Error('Selected relay pair disappeared before confirmation');
        if (chosen.length === 0) throw Error('No selected media connection');
        if (window.iceDiagnostics.some(d => d.localTypes.some(t => !t.startsWith('relay/')))) {
            throw Error('A non-relay local candidate was emitted');
        }
        this.pendingRelayChecks = pending;
        return { chosen, checking: pending.size > 0 };
    }

    async join(url, token, relay) {
        fixtureRelay = relay;
        this.keyProvider = new ParticipantKeys();
        this.worker = new Worker('/worker.js');
        this.room = new Room({
            adaptiveStream: false,
            dynacast: false,
            e2ee: { keyProvider: this.keyProvider, worker: this.worker },
        });
        this.sinks = [];
        this.views = new Map();
        const probe = document.createElement('canvas');
        probe.width = 96;
        probe.height = 64;
        this.reader = probe.getContext('2d', { willReadFrequently: true });
        this.room.on(RoomEvent.TrackSubscribed, (track, publication, participant) => {
            const element = track.attach();
            element.autoplay = true;
            element.volume = 0.01;
            document.body.append(element);
            this.sinks.push(element);
            if (track.kind === Track.Kind.Video) this.views.set(participant.identity, { element, track, publication });
        });
        this.room.on(RoomEvent.TrackUnsubscribed, (track, publication, participant) => {
            if (this.views.get(participant.identity)?.track === track) this.views.delete(participant.identity);
            for (const element of track.detach()) {
                this.sinks = this.sinks.filter(sink => sink !== element);
                element.remove();
            }
        });
        await this.room.setE2EEEnabled(true);
        // No direct candidate may be emitted during a relay-only test.
        const rtcConfig = relay ? { iceServers: [relay], iceTransportPolicy: 'relay' } : { iceServers: [] };
        await this.room.connect(url, token, { autoSubscribe: false, rtcConfig });
        if (!this.room.localParticipant.isE2EEEnabled) throw Error('E2EE was not enabled');
    }

    selectSpeakers(videoPeer) {
        this.videoPeer = videoPeer;
        const choose = (publication, participant) => {
            if (publication.kind === Track.Kind.Audio || participant.identity === this.videoPeer) {
                publication.setSubscribed(true);
            }
        };
        this.room.on(RoomEvent.TrackPublished, choose);
        for (const participant of this.room.remoteParticipants.values()) {
            for (const publication of participant.trackPublications.values()) choose(publication, participant);
        }
    }

    switchCamera(peer) {
        const previous = this.videoPeer;
        this.videoPeer = peer;
        if (previous === peer) return;
        for (const participant of this.room.remoteParticipants.values()) {
            if (participant.identity !== peer && participant.identity !== previous) continue;
            for (const pub of participant.trackPublications.values()) {
                if (pub.kind === Track.Kind.Video) pub.setSubscribed(participant.identity === peer);
            }
        }
    }

    cameraMarker() {
        const view = this.views.get(this.videoPeer);
        if (!view || view.publication.track !== view.track || view.element.readyState < 2) return null;
        if (!view.publication.isEncrypted || !this.room.isE2EEEnabled) throw Error('Unexpected clear camera');
        return readMarker(this.reader, view.element);
    }

    async microphone(index) {
        this.audio = new AudioContext();
        await this.audio.resume();
        this.oscillator = this.audio.createOscillator();
        this.oscillator.frequency.value = 260 + 13 * index;
        this.sourceGain = this.audio.createGain();
        this.sourceGain.gain.value = 0.18;
        const destination = this.audio.createMediaStreamDestination();
        this.oscillator.connect(this.sourceGain).connect(destination);
        this.level = this.audio.createAnalyser();
        this.sourceGain.connect(this.level);
        this.oscillator.start();
        this.microphoneTrack = destination.stream.getAudioTracks()[0];
        const publication = await this.room.localParticipant.publishTrack(this.microphoneTrack, {
            source: Track.Source.Microphone, dtx: false, red: false,
        });
        if (!publication.isEncrypted) throw Error('Cleartext microphone');
        this.microphonePublication = publication;
    }

    async camera(index) {
        const canvas = document.createElement('canvas');
        canvas.width = 96;
        canvas.height = 64;
        const context = canvas.getContext('2d');
        let frame = 0;
        const draw = () => {
            drawMarker(context, index + 1, frame++);
        };
        draw();
        this.drawTimer = setInterval(draw, 200);
        this.cameraTrack = canvas.captureStream(5).getVideoTracks()[0];
        const publication = await this.room.localParticipant.publishTrack(this.cameraTrack, {
            source: Track.Source.Camera, simulcast: false, videoCodec: 'vp8',
        });
        if (!publication.isEncrypted) throw Error('Cleartext camera');
    }

    async outgoingAudio() {
        const wave = new Float32Array(this.level.fftSize);
        this.level.getFloatTimeDomainData(wave);
        const sender = this.microphonePublication.track.sender;
        const stats = await sender.getStats();
        const sending = [...stats.values()].some(item =>
            item.type === 'outbound-rtp' && item.kind === 'audio' && item.packetsSent > 0);
        return { running: this.audio.state === 'running', nonSilent: wave.some(sample => Math.abs(sample) > .05), sending };
    }

    setTalking(talking) {
        this.sourceGain.gain.value = talking ? 0.18 : 0;
    }

    // Use the SDK's microphone control. The underlying test oscillator stays live.
    async muteMicrophone(muted) {
        const pub = this.microphonePublication;
        if (!pub?.track || !pub.isEncrypted || !this.room.isE2EEEnabled) throw Error('Missing encrypted input');
        if (muted) await pub.track.mute();
        else await pub.track.unmute();
        if (pub.track.isMuted !== muted || pub.track.mediaStreamTrack.enabled !== !muted) {
            throw Error('Local capture did not follow the microphone command');
        }
        if (this.sourceGain.gain.value < .1 || this.audio.state !== 'running') {
            throw Error('The synthetic test source stopped unexpectedly');
        }
    }

    peerMuted(id) {
        const participant = this.room.remoteParticipants.get(id);
        if (!participant || !this.room.isE2EEEnabled) return null;
        const mic = [...participant.trackPublications.values()].find(p => p.source === Track.Source.Microphone);
        if (!mic?.track) return null;
        if (!mic.isEncrypted) throw Error('Expected an encrypted microphone');
        return mic.isMuted;
    }

    async decoded() {
        const audio = [];
        const cameras = [];
        const counts = { announced: 0, subscribed: 0, packets: 0, samples: 0, energy: 0 };
        for (const participant of this.room.remoteParticipants.values()) {
            for (const pub of participant.trackPublications.values()) {
                if (pub.kind === Track.Kind.Audio) counts.announced++;
                if (!pub.track) continue;
                if (pub.kind === Track.Kind.Audio) counts.subscribed++;
                if (!pub.isEncrypted || !this.room.isE2EEEnabled) throw Error('Unexpected unencrypted track');
                const stats = await pub.track.getRTCStatsReport();
                for (const report of stats?.values() || []) {
                    if (report.type !== 'inbound-rtp' || !(report.packetsReceived > 0)) continue;
                    if (report.kind === 'audio') {
                        counts.packets++;
                        if (report.totalSamplesReceived > 0) counts.samples++;
                        if (report.totalAudioEnergy > 0) counts.energy++;
                        audio.push([participant.identity, report.totalSamplesReceived || 0, report.totalAudioEnergy || 0]);
                    }
                    if (report.kind === 'video' && report.framesDecoded > 0) cameras.push(participant.identity);
                }
            }
        }
        return { audio, cameras, counts };
    }

    async hangup() {
        this.pendingRelayChecks = null;
        this.payloadStart = null;
        await this.room?.disconnect();
        this.oscillator?.stop();
        this.microphoneTrack?.stop();
        this.cameraTrack?.stop();
        clearInterval(this.drawTimer);
        await this.audio?.close();
        this.worker?.terminate();
        for (const element of this.sinks || []) element.remove();
    }
}

window.phone = new TestPhone();
