import Foundation
import WebRTC
import CoreVideo

struct ICEEntry: Codable {
    let urls: [String]
    let username: String?
    let credential: String?
}
struct SignalCandidate: Codable {
    let sdp: String
    let sdpMLineIndex: Int32
    let sdpMid: String?
}
struct SignalState: Decodable {
    let slot: Int
    let epoch: Int
    let viewer: Bool
    let publisherOnline: Bool
    let offer: String?
    let answer: String?
    let candidates: [SignalCandidate]
    let iceServers: [ICEEntry]
    let relayAvailable: Bool
}
// A single serial queue owns all peer and negotiation state. Media has a one-frame queue.
final class LivePeer: NSObject, RTCPeerConnectionDelegate {
    private static let factory: RTCPeerConnectionFactory = {
        RTCInitializeSSL()
        let encoder = RTCDefaultVideoEncoderFactory()
        return RTCPeerConnectionFactory(encoderFactory: encoder, decoderFactory: RTCDefaultVideoDecoderFactory())
    }()
    private static let sourceLock = NSLock()
    private static var sharedSource: RTCVideoSource?
    private static var sharedCapturer: RTCVideoCapturer?
    private static var sharedTrack: RTCVideoTrack?
    private static var lastTimestampNs: Int64 = 0

    static func pushFrame(_ buffer: CVPixelBuffer, timeNs: Int64) {
        sourceLock.lock()
        guard let source = sharedSource, let cap = sharedCapturer else {
            sourceLock.unlock()
            return
        }
        // Enforce strictly monotonic timestamps so syncTimer heartbeat & live capture never collide
        let safeNs = max(timeNs, lastTimestampNs + 1_000_000)
        lastTimestampNs = safeNs
        sourceLock.unlock()
        source.capturer(cap, didCapture: RTCVideoFrame(buffer: RTCCVPixelBuffer(pixelBuffer: buffer), rotation: ._0, timeStampNs: safeNs))
    }

    static func resetSharedSource() {
        sourceLock.lock()
        sharedTrack = nil
        sharedCapturer = nil
        sharedSource = nil
        lastTimestampNs = 0
        sourceLock.unlock()
    }
    let slot: Int
    let publisher: Bool
    var onStatus: ((String) -> Void)?
    var onTrack: ((RTCVideoTrack) -> Void)?
    var onEnded: (() -> Void)?
    var onStats: ((String) -> Void)?
    private let queue = DispatchQueue(label: "nb.live.peer", qos: .userInitiated)
    private let stateLock = NSLock()
    private var _hasActiveViewer = false
    var hasActiveViewer: Bool {
        stateLock.lock(); defer { stateLock.unlock() }
        return _hasActiveViewer
    }
    private func setHasActiveViewer(_ value: Bool) {
        stateLock.lock(); _hasActiveViewer = value; stateLock.unlock()
    }
    private var lastPollAt = Date.distantPast
    private let mediaLock = NSLock()
    private var mediaPending = false
    private var pc: RTCPeerConnection?
    private var source: RTCVideoSource?
    private var capturer: RTCVideoCapturer?
    private var track: RTCVideoTrack?
    private var sender: RTCRtpSender?
    private let endpoint: URL
    private let wsEndpoint: URL?
    private let credential: String
    private let fps: Int
    private let maxBitrate: Int
    private let session: URLSession
    private var wsTask: URLSessionWebSocketTask?
    private var wsConnected = false
    private var lastWsPing = Date.distantPast
    private var lastWsAttempt = Date.distantPast
    private var timer: DispatchSourceTimer?
    private var stopped = false
    private var epoch = -1
    private var lastState: SignalState?
    private var remoteReady = false
    private var negotiating = false
    private var candidateIndex = 0
    private var pollBusy = false
    private var initialOperation: String?
    private var signalSuccess = Date()
    private var stateStarted = Date()
    private var lastReset = Date.distantPast
    private var lastStats = Date.distantPast
    private var badSince: Date?
    private var relayAvailable = false
    private var operations: [[String: Any]] = []
    private var posting = false
    private var forceRelay: Bool
    private(set) var viewerName: String = ""
    init(server: String, roomID: String, credential: String, publisher: Bool, viewerName: String = "", slot: Int? = nil, fps: Int = 30, maxBitrate: Int = 1200000, forceRelay: Bool = false) {
        self.slot = slot ?? 0
        self.viewerName = viewerName.trimmingCharacters(in: .whitespacesAndNewlines)
        var components=URLComponents(string:"\(server)/api/rooms/\(roomID)/rtc")!
        if let slot=slot {components.queryItems=[URLQueryItem(name:"slot",value:String(slot))]}
        self.endpoint = components.url!
        var wsComp = URLComponents(string: "\(server)/ws/rooms/\(roomID)")
        if wsComp?.scheme == "https" { wsComp?.scheme = "wss" }
        else if wsComp?.scheme == "http" { wsComp?.scheme = "ws" }
        var wsQuery = [URLQueryItem(name: "role", value: "rtc")]
        if let slot = slot { wsQuery.append(URLQueryItem(name: "slot", value: String(slot))) }
        wsComp?.queryItems = wsQuery
        self.wsEndpoint = wsComp?.url
        self.credential = credential; self.publisher = publisher; self.fps = fps; self.maxBitrate = maxBitrate; self.forceRelay = forceRelay
        let config = URLSessionConfiguration.default
        config.timeoutIntervalForRequest = 8; config.timeoutIntervalForResource = 12
        self.session = URLSession(configuration: config)
        super.init()
    }
    func start() {
        queue.async {
            guard self.timer == nil, !self.stopped else { return }
            self.remoteLog("LivePeer start() slot: \(self.slot)")
            self.initialOperation = self.publisher ? "reset" : "join"
            self.connectWebSocket()
            let t = DispatchSource.makeTimerSource(queue: self.queue)
            t.schedule(deadline: .now() + .milliseconds(400), repeating: .seconds(1))
            t.setEventHandler { [weak self] in self?.tick() }; self.timer = t; t.resume()
        }
    }
    private func connectWebSocket() {
        guard !stopped, wsTask == nil, let url = wsEndpoint else { return }
        lastWsAttempt = Date()
        var req = URLRequest(url: url)
        req.setValue("Bearer \(credential)", forHTTPHeaderField: "Authorization")
        let task = session.webSocketTask(with: req)
        wsTask = task
        wsConnected = true
        lastWsPing = Date()
        task.resume()
        receiveWebSocket(task)
        if let op = initialOperation {
            var dict: [String: Any] = ["op": op]
            if op == "join" && !viewerName.isEmpty { dict["name"] = viewerName }
            wsSendJSON(dict, on: task)
        }
    }
    private func wsSendJSON(_ payload: [String: Any], on task: URLSessionWebSocketTask) {
        guard let data = try? JSONSerialization.data(withJSONObject: payload),
              let text = String(data: data, encoding: .utf8) else { return }
        task.send(.string(text)) { [weak self, weak task] error in
            guard let self = self, let task = task else { return }
            if error != nil {
                self.queue.async { self.dropWebSocket(task) }
            }
        }
    }
    private func dropWebSocket(_ task: URLSessionWebSocketTask?) {
        guard let task = task, wsTask === task else { return }
        wsTask = nil
        wsConnected = false
        task.cancel(with: .goingAway, reason: nil)
    }
    private func receiveWebSocket(_ task: URLSessionWebSocketTask) {
        task.receive { [weak self, weak task] result in
            guard let self = self, let task = task else { return }
            self.queue.async {
                guard !self.stopped, self.wsTask === task else { return }
                switch result {
                case .failure:
                    self.dropWebSocket(task)
                case .success(let message):
                    if case .string(let text) = message {
                        self.handleWebSocketText(text)
                    } else if case .data(let data) = message, let text = String(data: data, encoding: .utf8) {
                        self.handleWebSocketText(text)
                    }
                    self.receiveWebSocket(task)
                }
            }
        }
    }
    private func handleWebSocketText(_ text: String) {
        guard let raw = text.data(using: .utf8),
              let obj = try? JSONSerialization.jsonObject(with: raw) as? [String: Any],
              let type = obj["type"] as? String else { return }
        if type == "pong" {
            self.signalSuccess = Date()
            return
        }
        if type == "closed" {
            self.report("Phòng đã đóng hoặc quyền kết nối hết hạn.")
            self.shutdown()
            self.onEnded?()
            return
        }
        if type == "error" {
            let status = obj["status"] as? Int ?? 400
            if status == 401 || status == 404 {
                self.report("Phòng đã đóng hoặc quyền kết nối hết hạn.")
                self.shutdown()
                self.onEnded?()
            } else if status == 409 && !self.publisher {
                self.initialOperation = "join"
                if let task = self.wsTask {
                    var dict: [String: Any] = ["op": "join"]
                    if !self.viewerName.isEmpty { dict["name"] = self.viewerName }
                    self.wsSendJSON(dict, on: task)
                }
            }
            return
        }
        if type == "state", let stateObj = obj["data"],
           let stateData = try? JSONSerialization.data(withJSONObject: stateObj),
           let state = try? JSONDecoder().decode(SignalState.self, from: stateData) {
            self.initialOperation = nil
            self.signalSuccess = Date()
            self.relayAvailable = state.relayAvailable
            self.setHasActiveViewer(state.viewer)
            self.apply(state)
        }
    }
    private func checkICEHealth() {
        if self.publisher, hasActiveViewer, let peer = self.pc {
            let iceState = peer.iceConnectionState
            let isFailed = (iceState == .failed)
            let isDisconnected = (iceState == .disconnected)
            let waitingTooLong = iceState != .connected && iceState != .completed && Date().timeIntervalSince(self.stateStarted) > 25

            if isFailed || isDisconnected || waitingTooLong {
                if self.badSince == nil { self.badSince = Date() }
                let badDuration = Date().timeIntervalSince(self.badSince!)
                let shouldReset = (isFailed && badDuration > 6) || (isDisconnected && badDuration > 14) || (waitingTooLong && badDuration > 12)
                if shouldReset && Date().timeIntervalSince(self.lastReset) > 18 {
                    self.lastReset = Date(); self.badSince = nil; self.initialOperation = "reset"
                    if self.wsConnected, let task = self.wsTask {
                        self.wsSendJSON(["op": "reset"], on: task)
                    }
                    self.remoteLog("LivePeer resetting \(self.endpoint.query ?? "slot") due to persistent broken connection (state: \(iceState.rawValue), bad: \(Int(badDuration))s)")
                    self.report(self.relayAvailable ? "Đang kết nối lại đường truyền…" : "Đang thử lại kết nối…")
                }
            } else if iceState == .connected || iceState == .completed {
                self.badSince = nil
            }
        } else if !self.publisher, let peer = self.pc {
            let iceState = peer.iceConnectionState
            if iceState == .failed {
                if self.badSince == nil { self.badSince = Date() }
                if Date().timeIntervalSince(self.badSince!) > 8 && Date().timeIntervalSince(self.lastReset) > 15 {
                    self.lastReset = Date(); self.badSince = nil; self.initialOperation = "join"
                    if self.wsConnected, let task = self.wsTask {
                        var dict: [String: Any] = ["op": "join"]
                        if !self.viewerName.isEmpty { dict["name"] = self.viewerName }
                        self.wsSendJSON(dict, on: task)
                    }
                    self.report("Đang kết nối lại luồng video...")
                }
            } else if iceState == .connected || iceState == .completed {
                self.badSince = nil
            }
        }
    }
    private func report(_ text: String) { onStatus?(text) }
    private func remoteLog(_ text: String) {
        NSLog("[LivePeer] %@", text)
        guard let host = endpoint.host, let url = URL(string: "https://\(host)/api/broadcast/log") else { return }
        var r = URLRequest(url: url)
        r.httpMethod = "POST"
        r.timeoutInterval = 8
        r.setValue("application/json", forHTTPHeaderField: "Content-Type")
        r.httpBody = try? JSONSerialization.data(withJSONObject: ["source": "PEER_\(publisher ? "PUB" : "VIEW")_slot=\(slot)", "msg": text])
        session.dataTask(with: r) { _, _, _ in }.resume()
    }
    private func request(_ payload: [String: Any]?, completion: @escaping (Int, Data?) -> Void) {
        var r = URLRequest(url: endpoint); r.setValue("Bearer \(credential)", forHTTPHeaderField: "Authorization")
        if let payload = payload { r.httpMethod = "POST"; r.httpBody = try? JSONSerialization.data(withJSONObject: payload); r.setValue("application/json", forHTTPHeaderField: "Content-Type") }
        session.dataTask(with: r) { [weak self] data, response, _ in
            guard let self = self else { return }
            self.queue.async { if !self.stopped { completion((response as? HTTPURLResponse)?.statusCode ?? 0, data) } }
        }.resume()
    }
    private func tick() {
        guard !stopped else { return }
        if !self.publisher && Date().timeIntervalSince(self.lastStats) > 3 {
            self.lastStats = Date()
            self.readStats()
        }
        checkICEHealth()

        // WebSocket active mode: zero HTTP polling! Just send a tiny keepalive ping every 10s.
        if wsConnected, let task = wsTask {
            if let op = initialOperation {
                var dict: [String: Any] = ["op": op]
                if op == "join" && !viewerName.isEmpty { dict["name"] = viewerName }
                wsSendJSON(dict, on: task)
            } else if Date().timeIntervalSince(lastWsPing) >= 10 {
                lastWsPing = Date()
                wsSendJSON(["op": "ping"], on: task)
            }
            if Date().timeIntervalSince(signalSuccess) > 38 {
                dropWebSocket(task)
            }
            return
        }

        // Periodically try upgrading back to WebSocket if previously disconnected
        if wsTask == nil && Date().timeIntervalSince(lastWsAttempt) >= 8 {
            connectWebSocket()
        }

        // HTTP Fallback mode (only active if WebSocket is unavailable)
        let peerConnected: Bool = {
            guard let pc = self.pc else { return false }
            return pc.iceConnectionState == .connected || pc.iceConnectionState == .completed
        }()
        if !peerConnected && Date().timeIntervalSince(signalSuccess) > 20 {
            report("Đang kết nối lại máy chủ...")
            self.initialOperation = self.publisher ? "reset" : "join"
        }
        flushOperations()
        guard !pollBusy else { return }

        let desiredInterval: TimeInterval = (initialOperation != nil || (hasActiveViewer && !peerConnected)) ? 1.0 : 3.0
        guard Date().timeIntervalSince(lastPollAt) >= desiredInterval else { return }
        lastPollAt = Date()
        pollBusy = true
        let op = initialOperation
        var opPayload: [String: Any]? = nil
        if let op = op {
            var dict: [String: Any] = ["op": op]
            if op == "join" && !viewerName.isEmpty {
                dict["name"] = viewerName
            }
            opPayload = dict
        }
        request(opPayload) { [weak self] code, data in
            guard let self = self else { return }; self.pollBusy = false
            if code == 401 || code == 404 { self.report("Phòng đã đóng hoặc quyền kết nối hết hạn."); self.shutdown(); self.onEnded?(); return }
            guard code == 200, let data = data, let state = try? JSONDecoder().decode(SignalState.self, from: data) else {
                if code == 409 && !self.publisher { self.initialOperation = "join"; self.report("Phòng đang có người xem, hoặc đang ghép nối lại.") }
                else { self.report("Đang nối lại máy chủ…") }; return
            }
            self.initialOperation = nil; self.signalSuccess = Date(); self.relayAvailable = state.relayAvailable
            self.setHasActiveViewer(state.viewer)
            self.apply(state)
        }
    }
    private func send(_ payload: [String: Any]) {
        if wsConnected, let task = wsTask {
            wsSendJSON(payload, on: task)
            return
        }
        guard operations.count < 100 else { report("Quá nhiều tín hiệu; hãy kết nối lại."); return }
        operations.append(payload); flushOperations()
    }
    private func flushOperations() {
        guard !posting, !operations.isEmpty, !stopped else { return }
        posting=true
        let first=operations[0]
        request(first) { [weak self] code, _ in
            guard let self=self else{return};self.posting=false
            // The generation may have changed while the request was running.
            if let old=first["epoch"] as? Int, old != self.epoch { self.flushOperations();return }
            if code==200 || code==409 || code==400 || code==403 || code==429 {
                if !self.operations.isEmpty {self.operations.removeFirst()}
                if code != 200 {self.report("Đang đồng bộ phiên (HTTP \(code))")}
            }
            if code==401 || code==404 {self.shutdown();self.onEnded?();return}
            // Retry transient errors on the next timer tick, not in a tight loop.
            if code==200 {self.flushOperations()}
        }
    }
    private func drainCandidates(from state: SignalState, peer: RTCPeerConnection) {
        guard remoteReady, state.epoch == epoch else { return }
        while candidateIndex < state.candidates.count {
            let c = state.candidates[candidateIndex]; candidateIndex += 1
            peer.add(RTCIceCandidate(sdp: c.sdp, sdpMLineIndex: c.sdpMLineIndex, sdpMid: c.sdpMid)) { _ in }
        }
    }
    private func apply(_ state: SignalState) {
        if state.epoch != epoch {
            pc?.delegate=nil;pc?.close();pc=nil;source=nil;capturer=nil;track=nil;sender=nil
            epoch=state.epoch;lastState=nil;remoteReady=false;negotiating=false;candidateIndex=0;operations=[]
            stateStarted=Date()
            if state.viewer { buildPeer(state.iceServers) }
        } else if state.viewer && pc == nil {
            buildPeer(state.iceServers)
        }
        lastState = state
        guard state.viewer else { report("Đã ghép nối • Chờ người xem mở link");return }
        guard let pc=pc else {return}
        if publisher {
            if state.offer == nil && !negotiating {
                if let sdp = pc.localDescription?.sdp {
                    let finalSDP = Self.reorderSDPCodecs(sdp, preferVP8: false)
                    remoteLog("Resending local offer to server (epoch \(self.epoch))...")
                    self.send(["op": "offer", "epoch": self.epoch, "sdp": finalSDP])
                } else {
                    remoteLog("Generating new local offer (epoch \(self.epoch))...")
                    makeLocalDescription(offer: true, peer: pc)
                }
            }
            if let answer = state.answer, !remoteReady, !negotiating {
                remoteLog("Received answer from viewer! Setting remote description...")
                setRemote(answer, type: .answer, peer: pc)
            }
        } else if let offer = state.offer, !remoteReady, !negotiating {
            setRemote(offer, type: .offer, peer: pc)
        }
        drainCandidates(from: state, peer: pc)
    }
    private func buildPeer(_ entries: [ICEEntry]) {
        let config=RTCConfiguration();config.sdpSemantics = .unifiedPlan
        config.continualGatheringPolicy = .gatherContinually;config.bundlePolicy = .maxBundle
        config.iceTransportPolicy = forceRelay ? .relay : .all
        config.iceServers=entries.map { RTCIceServer(urlStrings:$0.urls,username:$0.username,credential:$0.credential) }
        let constraints=RTCMediaConstraints(mandatoryConstraints:nil,optionalConstraints:nil)
        guard let peer=Self.factory.peerConnection(with:config,constraints:constraints,delegate:self) else {report("Không tạo được WebRTC.");return}
        pc=peer
        if publisher {
            Self.sourceLock.lock()
            if Self.sharedSource == nil {
                // Use real-time video pacer (forScreenCast: false) so keyframe bursts never stall FPS to 0
                let src = Self.factory.videoSource(forScreenCast: false)
                Self.sharedSource = src
                Self.sharedCapturer = RTCVideoCapturer(delegate: src)
            }
            let src = Self.sharedSource!
            Self.sourceLock.unlock()
            let video = Self.factory.videoTrack(with: src, trackId: "nb-map-video-\(slot)")
            track = video
            sender = peer.add(video, streamIds: ["nb-map"])
            tuneSender()
        }
        report("Đang kết nối video trực tiếp…")
    }
    private func tuneSender() {
        guard let sender=sender else{return}
        let p=sender.parameters
        for e in p.encodings {e.maxBitrateBps=NSNumber(value:maxBitrate);e.maxFramerate=NSNumber(value:fps)}
        sender.parameters=p
    }
    private func makeLocalDescription(offer:Bool,peer:RTCPeerConnection) {
        negotiating=true
        let constraints=RTCMediaConstraints(mandatoryConstraints:["OfferToReceiveAudio":"false","OfferToReceiveVideo":publisher ? "false":"true"],optionalConstraints:nil)
        let callback: (RTCSessionDescription?, Error?) -> Void = { [weak self, weak peer] sdp,error in
            guard let self=self,let peer=peer else{return}
            self.queue.async {
                guard self.pc === peer,!self.stopped else{return}
                guard error==nil,let sdp=sdp else{self.negotiating=false;self.report("Không tạo được mô tả video.");return}
                
                peer.setLocalDescription(sdp) { [weak self,weak peer] error in
                    guard let self=self,let peer=peer else{return}
                    self.queue.async {
                        guard self.pc === peer,!self.stopped else{return};self.negotiating=false
                        if let error = error {
                            self.remoteLog("setLocalDescription failed: \(error.localizedDescription)")
                            self.report("Lỗi thiết lập video cục bộ.")
                            return
                        }
                        self.tuneSender()
                        let finalSDP: String
                        if self.publisher && offer {
                            // Prefer hardware H.264 (Apple VideoToolbox) on all slots for zero CPU heat & lag.
                            // VP8 remains in SDP as automatic fallback if a client lacks H.264.
                            finalSDP = Self.reorderSDPCodecs(sdp.sdp, preferVP8: false)
                        } else {
                            finalSDP = sdp.sdp
                        }
                        self.remoteLog("Sending offer to server (epoch: \(self.epoch), slot: \(self.slot), preferH264: true)...")
                        self.send(["op":offer ? "offer":"answer","epoch":self.epoch,"sdp":finalSDP])
                    }
                }
            }
        }
        if offer {peer.offer(for:constraints,completionHandler:callback)}else{peer.answer(for:constraints,completionHandler:callback)}
    }
    private func setRemote(_ sdp:String,type:RTCSdpType,peer:RTCPeerConnection) {
        negotiating=true
        peer.setRemoteDescription(RTCSessionDescription(type:type,sdp:sdp)) { [weak self,weak peer] error in
            guard let self=self,let peer=peer else{return}
            self.queue.async {
                guard self.pc === peer,!self.stopped else{return};self.negotiating=false
                if let error = error {
                    self.remoteLog("setRemote error: \(error.localizedDescription)")
                    self.report("Lỗi thương lượng video từ máy bên kia.")
                    return
                }
                self.remoteReady=true
                self.remoteLog("Remote description accepted (slot: \(self.slot))!")
                if let latest = self.lastState {
                    self.drainCandidates(from: latest, peer: peer)
                }
                if !self.publisher {
                    if let track=peer.receivers.compactMap({$0.track as? RTCVideoTrack}).first {self.onTrack?(track)}
                    self.makeLocalDescription(offer:false,peer:peer)
                }
            }
        }
    }
    static func reorderSDPCodecs(_ sdp: String, preferVP8: Bool) -> String {
        let lines = sdp.components(separatedBy: "\n")
        var codecs: [String: String] = [:]
        var apt: [String: String] = [:]
        
        for line in lines {
            let trimmed = line.trimmingCharacters(in: .whitespacesAndNewlines)
            if trimmed.hasPrefix("a=rtpmap:") {
                let rest = String(trimmed.dropFirst(9))
                let parts = rest.components(separatedBy: " ")
                if parts.count >= 2 {
                    let pt = parts[0]
                    let codecInfo = parts[1].components(separatedBy: "/")
                    if let name = codecInfo.first {
                        codecs[pt] = name.uppercased()
                    }
                }
            } else if trimmed.hasPrefix("a=fmtp:") {
                let rest = String(trimmed.dropFirst(7))
                let parts = rest.components(separatedBy: " ")
                if parts.count >= 2 {
                    let rtxPT = parts[0]
                    let params = parts[1].components(separatedBy: ";")
                    for p in params {
                        let kv = p.trimmingCharacters(in: .whitespaces).components(separatedBy: "=")
                        if kv.count == 2 && kv[0] == "apt" {
                            apt[rtxPT] = kv[1]
                        }
                    }
                }
            }
        }
        
        let targetCodec = preferVP8 ? "VP8" : "H264"
        var targetPTs = Set<String>()
        for (pt, name) in codecs {
            if name == targetCodec {
                targetPTs.insert(pt)
                for (rtxPT, basePT) in apt {
                    if basePT == pt { targetPTs.insert(rtxPT) }
                }
            }
        }
        
        if targetPTs.isEmpty { return sdp }
        
        var modifiedLines: [String] = []
        for line in lines {
            let trimmed = line.trimmingCharacters(in: .whitespacesAndNewlines)
            if trimmed.isEmpty { continue }
            if trimmed.hasPrefix("m=video ") {
                let parts = trimmed.components(separatedBy: " ")
                if parts.count > 3 {
                    let header = Array(parts[0..<3])
                    let pts = Array(parts[3...])
                    let preferred = pts.filter { targetPTs.contains($0) }
                    let rest = pts.filter { !targetPTs.contains($0) }
                    let newLine = (header + preferred + rest).joined(separator: " ")
                    modifiedLines.append(newLine)
                    continue
                }
            }
            modifiedLines.append(trimmed)
        }
        return modifiedLines.joined(separator: "\r\n") + "\r\n"
    }
    func push(_ buffer:CVPixelBuffer,timeNs:Int64) {
        Self.pushFrame(buffer, timeNs: timeNs)
    }
    private func readStats() {
        guard let peer=pc else{return}
        peer.statistics { [weak self,weak peer] report in
            guard let self=self,let peer=peer else{return}
            self.queue.async {
                guard self.pc === peer,!self.stopped else{return}
                let list=report.statistics.values
                let media=list.first{ $0.type == (self.publisher ? "outbound-rtp":"inbound-rtp") && ($0.values["kind"] as? String == "video" || $0.values["mediaType"] as? String == "video") }
                let fps=(media?.values["framesPerSecond"] as? NSNumber)?.intValue ?? 0
                let pair=list.first{$0.type=="candidate-pair" && ($0.values["nominated"] as? NSNumber)?.boolValue==true && $0.values["state"] as? String == "succeeded"}
                let rtt=(pair?.values["currentRoundTripTime"] as? NSNumber)?.doubleValue
                let candidateID=pair?.values["localCandidateId"] as? String
                let remoteID=pair?.values["remoteCandidateId"] as? String
                let relay=[candidateID,remoteID].compactMap{$0}.contains{ report.statistics[$0]?.values["candidateType"] as? String == "relay" }
                let delay=rtt.map{String(Int($0*1000))+" ms RTT"} ?? "RTT —"
                self.onStats?("\(fps) fps • \(delay) • \(relay ? "TURN":"P2P")")
            }
        }
    }
    func rename(_ newName: String) {
        let trimmed = newName.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        queue.async { [weak self] in
            guard let self = self, !self.stopped else { return }
            self.viewerName = trimmed
            self.send(["op": "rename", "name": trimmed])
        }
    }
    func stop() {queue.async{self.shutdown()}}
    private func shutdown() {
        guard !stopped else{return};stopped=true
        setHasActiveViewer(false)
        wsConnected=false; wsTask?.cancel(with: .normalClosure, reason: nil); wsTask=nil
        timer?.cancel();timer=nil;pc?.delegate=nil;pc?.close();pc=nil;operations=[]
        source=nil;track=nil;capturer=nil;sender=nil;session.invalidateAndCancel()
    }
    func peerConnection(_ peerConnection:RTCPeerConnection,didChange stateChanged:RTCSignalingState) {}
    func peerConnection(_ peerConnection:RTCPeerConnection,didAdd stream:RTCMediaStream) {}
    func peerConnection(_ peerConnection:RTCPeerConnection,didRemove stream:RTCMediaStream) {}
    func peerConnectionShouldNegotiate(_ peerConnection:RTCPeerConnection) {}
    func peerConnection(_ peerConnection:RTCPeerConnection,didChange newState:RTCIceConnectionState) {
        queue.async {
            guard self.pc === peerConnection,!self.stopped else{return}
            if newState == .connected || newState == .completed {
                self.report("Video trực tiếp đã kết nối")
                self.badSince=nil
                // Reset signalSuccess so the 20s watchdog doesn't fire while streaming
                self.signalSuccess=Date()
            }
            else if newState == .failed {self.report(self.relayAvailable ? "Mất kết nối, đang khôi phục…":"Không xuyên được mạng. Cần TURN hoặc đổi mạng.")}
            else if newState == .disconnected {self.report("Đường truyền gián đoạn, đang khôi phục…")}
        }
    }
    func peerConnection(_ peerConnection:RTCPeerConnection,didChange newState:RTCIceGatheringState) {}
    func peerConnection(_ peerConnection:RTCPeerConnection,didGenerate candidate:RTCIceCandidate) {
        queue.async {
            guard self.pc === peerConnection,!self.stopped else{return}
            self.send(["op":"candidate","epoch":self.epoch,"candidate":["sdp":candidate.sdp,"sdpMLineIndex":candidate.sdpMLineIndex,"sdpMid":candidate.sdpMid as Any? ?? NSNull()]])
        }
    }
    func peerConnection(_ peerConnection:RTCPeerConnection,didRemove candidates:[RTCIceCandidate]) {}
    func peerConnection(_ peerConnection:RTCPeerConnection,didOpen dataChannel:RTCDataChannel) {}
}
