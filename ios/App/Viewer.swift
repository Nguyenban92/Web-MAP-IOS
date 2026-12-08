import SwiftUI
import AVKit
import WebRTC
import CoreImage

final class MapSurface:UIView {
    override class var layerClass:AnyClass{AVSampleBufferDisplayLayer.self}
    var display:AVSampleBufferDisplayLayer{layer as! AVSampleBufferDisplayLayer}
}
final class LivePiPViewController:AVPictureInPictureVideoCallViewController {
    let videoSurface=MapSurface()
    override func viewDidLoad() {
        super.viewDidLoad()
        view.backgroundColor = .black
        videoSurface.translatesAutoresizingMaskIntoConstraints=false
        videoSurface.display.videoGravity = .resizeAspectFill
        view.addSubview(videoSurface)
        NSLayoutConstraint.activate([
            videoSurface.leadingAnchor.constraint(equalTo:view.leadingAnchor),
            videoSurface.trailingAnchor.constraint(equalTo:view.trailingAnchor),
            videoSurface.topAnchor.constraint(equalTo:view.topAnchor),
            videoSurface.bottomAnchor.constraint(equalTo:view.bottomAnchor)
        ])
        preferredContentSize=CGSize(width:140,height:140)
    }
}
struct MapPreview:UIViewRepresentable {
    let engine:ViewerEngine
    func makeUIView(context:Context)->MapSurface{engine.surface}
    func updateUIView(_ view:MapSurface,context:Context){}
}
// Decode callback -> latest frame only -> PiP display. Never accumulate a render backlog.
final class PiPFrameSink:NSObject,RTCVideoRenderer {
    var onFrame:((CVPixelBuffer)->Void)?
    private let lock=NSLock()
    private var pending=false
    private var pool:CVPixelBufferPool?
    private var poolW=0
    private var poolH=0
    func setSize(_ size:CGSize){}
    func renderFrame(_ frame:RTCVideoFrame?) {
        guard let frame=frame else{return}
        lock.lock();if pending{lock.unlock();return};pending=true;lock.unlock()
        guard let pixel=self.pixel(frame.buffer) else{lock.lock();pending=false;lock.unlock();return}
        DispatchQueue.main.async { [weak self] in
            guard let self=self else{return}
            self.onFrame?(pixel)
            self.lock.lock();self.pending=false;self.lock.unlock()
        }
    }
    private func pixel(_ buffer:RTCVideoFrameBuffer)->CVPixelBuffer? {
        if let native=buffer as? RTCCVPixelBuffer {return native.pixelBuffer}
        // VP8/I420 fallback: reuse CVPixelBufferPool to avoid per-frame allocations
        let yuv=buffer.toI420(),w=Int(buffer.width),h=Int(buffer.height)
        guard w>0,h>0,w<=1920,h<=1920 else{return nil}
        if pool==nil || w != poolW || h != poolH {
            pool=nil; poolW=w; poolH=h
            let attrs:[String:Any]=[
                kCVPixelBufferPixelFormatTypeKey as String: kCVPixelFormatType_420YpCbCr8BiPlanarVideoRange,
                kCVPixelBufferWidthKey as String: w,
                kCVPixelBufferHeightKey as String: h,
                kCVPixelBufferIOSurfacePropertiesKey as String: [:]
            ]
            CVPixelBufferPoolCreate(kCFAllocatorDefault,nil,attrs as CFDictionary,&pool)
        }
        guard let pool=pool else{return nil}
        var pixel:CVPixelBuffer?
        guard CVPixelBufferPoolCreatePixelBuffer(kCFAllocatorDefault,pool,&pixel)==kCVReturnSuccess,let pixel=pixel else{return nil}
        CVPixelBufferLockBaseAddress(pixel,[]);defer{CVPixelBufferUnlockBaseAddress(pixel,[])}
        guard let y=CVPixelBufferGetBaseAddressOfPlane(pixel,0),let uv=CVPixelBufferGetBaseAddressOfPlane(pixel,1) else{return nil}
        let sy=CVPixelBufferGetBytesPerRowOfPlane(pixel,0),suv=CVPixelBufferGetBytesPerRowOfPlane(pixel,1)
        for row in 0..<h {memcpy(y.advanced(by:row*sy),yuv.dataY.advanced(by:row*Int(yuv.strideY)),w)}
        let chromaW=Int(yuv.chromaWidth)
        for row in 0..<Int(yuv.chromaHeight) {
            let dest=uv.advanced(by:row*suv).assumingMemoryBound(to:UInt8.self)
            let u=yuv.dataU.advanced(by:row*Int(yuv.strideU)),v=yuv.dataV.advanced(by:row*Int(yuv.strideV))
            for col in 0..<chromaW {dest[col*2]=u[col];dest[col*2+1]=v[col]}
        }
        return pixel
    }
}
@MainActor
final class ViewerEngine:NSObject,ObservableObject,AVPictureInPictureControllerDelegate {
    @Published var message="Dán link do máy phát chia sẻ."
    @Published var stats="Chưa có dữ liệu đường truyền"
    @Published var connected=false
    @Published var hasFrame=false
    @Published var paused=false
    @Published var pipActive=false
    @Published var viewerName: String = UserDefaults.standard.string(forKey: "aov_viewer_name") ?? ""
    let surface=MapSurface()
    private let pipViewController=LivePiPViewController()
    private let sink=PiPFrameSink()
    private var pip:AVPictureInPictureController?
    private var peer:LivePeer?
    private var track:RTCVideoTrack?
    private var connectionID=UUID()
    private var lastFrame=Date.distantPast
    private var lastPixelBuffer:CVPixelBuffer?
    private var appInBackground=false
    private var bgObserver:NSObjectProtocol?
    private var fgObserver:NSObjectProtocol?
    private var timer:Timer?
    private var leaveURL:URL?
    private var accessToken=""
    private let imageContext=CIContext(options:[.cacheIntermediates:false])
    override init() {
        super.init();surface.display.videoGravity = .resizeAspect
        Self.configureTimebase(surface.display)
        pipViewController.loadViewIfNeeded()
        Self.configureTimebase(pipViewController.videoSurface.display)
        if AVPictureInPictureController.isPictureInPictureSupported() {
            // A screen-share is a live call-style source, not seekable media.
            // This content source gives iOS the live PiP chrome (close/restore)
            // instead of the media-player chrome that contains +/-10 seconds.
            pip=AVPictureInPictureController(contentSource:.init(activeVideoCallSourceView:surface,contentViewController:pipViewController))
            pip?.delegate=self
        }
        sink.onFrame = { [weak self] pixel in
            guard let self=self,self.connected,!self.paused else{return}
            // Keep last good frame reference for freeze-frame during jitter
            self.lastPixelBuffer = pixel
            self.enqueue(pixel);self.lastFrame=Date();self.hasFrame=true
        }
        bgObserver = NotificationCenter.default.addObserver(forName: UIApplication.didEnterBackgroundNotification, object: nil, queue: .main) { [weak self] _ in
            Task { @MainActor in self?.appInBackground = true }
        }
        fgObserver = NotificationCenter.default.addObserver(forName: UIApplication.willEnterForegroundNotification, object: nil, queue: .main) { [weak self] _ in
            Task { @MainActor in
                guard let self = self else { return }
                self.appInBackground = false
                if self.surface.display.status == .failed { Self.recoverLayer(self.surface.display) }
                if let last = self.lastPixelBuffer, self.connected { self.enqueue(last, forceAll: true) }
            }
        }
    }
    deinit {
        if let o = bgObserver { NotificationCenter.default.removeObserver(o) }
        if let o = fgObserver { NotificationCenter.default.removeObserver(o) }
    }
    private static func configureTimebase(_ layer:AVSampleBufferDisplayLayer) {
        var timebase:CMTimebase?
        CMTimebaseCreateWithSourceClock(allocator:kCFAllocatorDefault,sourceClock:CMClockGetHostTimeClock(),timebaseOut:&timebase)
        if let t=timebase {layer.controlTimebase=t;CMTimebaseSetTime(t,time:CMClockGetTime(CMClockGetHostTimeClock()));CMTimebaseSetRate(t,rate:1)}
    }
    // Full reset when layer enters .failed state — flush() alone does NOT clear the failure
    private static func recoverLayer(_ layer:AVSampleBufferDisplayLayer) {
        layer.flush()
        var timebase:CMTimebase?
        CMTimebaseCreateWithSourceClock(allocator:kCFAllocatorDefault,sourceClock:CMClockGetHostTimeClock(),timebaseOut:&timebase)
        if let t=timebase {
            layer.controlTimebase=t
            CMTimebaseSetTime(t,time:CMClockGetTime(CMClockGetHostTimeClock()))
            CMTimebaseSetRate(t,rate:1)
        }
    }
    func connect(link:String,password:String,name:String = "",forceRelay:Bool=false) async {
        stop();let attempt=connectionID
        let trimmedName = name.trimmingCharacters(in:.whitespacesAndNewlines)
        if !trimmedName.isEmpty {
            self.viewerName = trimmedName
            UserDefaults.standard.set(trimmedName, forKey: "aov_viewer_name")
        }
        let trimmed=link.trimmingCharacters(in:.whitespacesAndNewlines)
        guard !trimmed.isEmpty else{message="Vui lòng nhập ID hoặc Link phòng.";return}
        var origin="https://magiao-live-map-aov.onrender.com"
        var roomID=""
        var secret=""
        if trimmed.lowercased().hasPrefix("http://") || trimmed.lowercased().hasPrefix("https://") {
            guard let url=URL(string:trimmed),url.host != nil else{message="Link phòng không hợp lệ.";return}
            var base=URLComponents(url:url,resolvingAgainstBaseURL:false)!
            base.fragment=nil;base.query=nil;base.path=""
            origin=base.url!.absoluteString.trimmingCharacters(in:CharacterSet(charactersIn:"/"))
            if let fragment=url.fragment {
                let parts=fragment.split(separator:".")
                if parts.count>=1 { roomID=String(parts[0]).uppercased() }
                if parts.count>=2 { secret=String(parts[1]) }
            }
        } else {
            var raw=trimmed
            if raw.hasPrefix("#") { raw=String(raw.dropFirst()) }
            let parts=raw.split(separator:".")
            if parts.count>=1 { roomID=String(parts[0]).uppercased() }
            if parts.count>=2 { secret=String(parts[1]) }
        }
        guard !roomID.isEmpty, roomID.count>=4, roomID.count<=16 else{
            message="ID phòng phải gồm 5 số/chữ."
            return
        }
        guard let accessURL=URL(string:"\(origin)/api/rooms/\(roomID)/access") else{message="Lỗi địa chỉ máy chủ.";return}
        var req=URLRequest(url:accessURL);req.httpMethod="POST";req.timeoutInterval=10
        if !secret.isEmpty { req.setValue("Bearer \(secret)",forHTTPHeaderField:"Authorization") }
        req.setValue("application/json",forHTTPHeaderField:"Content-Type")
        req.httpBody=try? JSONSerialization.data(withJSONObject:["password":password]);message="Đang vào phòng \(roomID)..."
        do {
            let (data,response)=try await URLSession.shared.data(for:req)
            guard attempt==connectionID else{return}
            let code=(response as? HTTPURLResponse)?.statusCode
            guard code==200,let result=try JSONSerialization.jsonObject(with:data) as? [String:String],let token=result["token"] else{
                message=code==403 ? "Sai mật khẩu phòng.":(code==404 ? "Phòng không tồn tại hoặc đã đóng.":"Lỗi vào phòng (HTTP \(code ?? 0)).")
                return
            }
            try AVAudioSession.sharedInstance().setCategory(.playback,mode:.moviePlayback,options:[.mixWithOthers])
            try AVAudioSession.sharedInstance().setActive(true)
            connected=true;accessToken=token;leaveURL=URL(string:"\(origin)/api/rooms/\(roomID)/rtc")
            let p=LivePeer(server:origin,roomID:roomID,credential:token,publisher:false,viewerName:self.viewerName,forceRelay:forceRelay)
            p.onStatus = { [weak self] text in DispatchQueue.main.async{guard let self=self,self.connectionID==attempt else{return};self.message=text} }
            p.onStats = { [weak self] text in DispatchQueue.main.async{guard let self=self,self.connectionID==attempt else{return};self.stats=text} }
            p.onEnded = { [weak self] in DispatchQueue.main.async{guard let self=self,self.connectionID==attempt else{return};self.stop();self.message="Phòng đã kết thúc."} }
            p.onTrack = { [weak self] track in DispatchQueue.main.async {
                guard let self=self,self.connectionID==attempt else{return}
                self.track?.remove(self.sink);self.track=track;track.add(self.sink)
            } }
            peer=p;p.start()
            timer=Timer.scheduledTimer(withTimeInterval:2,repeats:true){ [weak self] _ in
                guard let self=self,self.connected else{return}
                let gap = Date().timeIntervalSince(self.lastFrame)
                if gap > 2.5, let last = self.lastPixelBuffer {
                    // Keep display layer alive with frozen last good frame during brief network jitter
                    self.enqueue(last)
                } else if gap > 15 && self.lastPixelBuffer == nil {
                    self.blank()
                }
            }
        }catch{if attempt==connectionID{message=error.localizedDescription}}
    }
    func rename(_ newName: String) {
        let trimmed = newName.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty else { return }
        self.viewerName = trimmed
        UserDefaults.standard.set(trimmed, forKey: "aov_viewer_name")
        peer?.rename(trimmed)
        message = "Đã đổi tên: \(trimmed)"
    }
    private func enqueue(_ pixel:CVPixelBuffer, forceAll:Bool=false) {
        var format:CMVideoFormatDescription?
        guard CMVideoFormatDescriptionCreateForImageBuffer(allocator:kCFAllocatorDefault,imageBuffer:pixel,formatDescriptionOut:&format)==noErr,let format=format else{return}
        var timing=CMSampleTimingInfo(duration:.invalid,presentationTimeStamp:CMClockGetTime(CMClockGetHostTimeClock()),decodeTimeStamp:.invalid)
        var sample:CMSampleBuffer?
        guard CMSampleBufferCreateReadyWithImageBuffer(allocator:kCFAllocatorDefault,imageBuffer:pixel,formatDescription:format,sampleTiming:&timing,sampleBufferOut:&sample)==noErr,let sample=sample else{return}
        // DisplayImmediately prevents AVSampleBufferDisplayLayer from dropping frames or turning black on PTS drift
        if let attachments = CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: true) as? [NSMutableDictionary], let first = attachments.first {
            first[kCMSampleAttachmentKey_DisplayImmediately] = kCFBooleanTrue
        }
        let targets:[AVSampleBufferDisplayLayer]
        if forceAll {
            targets = [surface.display, pipViewController.videoSurface.display]
        } else if pipActive && appInBackground {
            targets = [pipViewController.videoSurface.display]
        } else if !pipActive {
            targets = [surface.display]
        } else {
            targets = [surface.display, pipViewController.videoSurface.display]
        }
        for display in targets {
            if display.status == .failed { Self.recoverLayer(display) }
            if display.isReadyForMoreMediaData { display.enqueue(sample) }
        }
    }
    // Called when disconnected or no frame has ever arrived: reset layers to black placeholder.
    private func blank() {
        hasFrame=false
        if let last=lastPixelBuffer { enqueue(last, forceAll: true); return }
        surface.display.flushAndRemoveImage()
        pipViewController.videoSurface.display.flushAndRemoveImage()
        var buffer:CVPixelBuffer?
        guard CVPixelBufferCreate(kCFAllocatorDefault,240,240,kCVPixelFormatType_32BGRA,[kCVPixelBufferIOSurfacePropertiesKey as String:[:]] as CFDictionary,&buffer)==kCVReturnSuccess,let buffer=buffer else{return}
        imageContext.render(CIImage(color:.black).cropped(to:CGRect(x:0,y:0,width:240,height:240)),to:buffer);enqueue(buffer, forceAll: true)
    }
    func startPiP() {
        guard hasFrame,let pip=pip else{message="Đợi có hình trước khi bật PiP.";return}
        guard pip.isPictureInPicturePossible else{message="iOS chưa sẵn sàng PiP. Đợi có hình rồi thử lại.";return}
        if let last = lastPixelBuffer { enqueue(last, forceAll: true) }
        pip.startPictureInPicture()
    }
    func stop() {
        connectionID=UUID();connected=false;paused=false;peer?.stop();peer=nil
        track?.remove(sink);track=nil;timer?.invalidate();timer=nil;lastPixelBuffer=nil
        if let url=leaveURL,!accessToken.isEmpty {
            var r=URLRequest(url:url);r.httpMethod="POST";r.timeoutInterval=3
            r.setValue("Bearer \(accessToken)",forHTTPHeaderField:"Authorization");r.setValue("application/json",forHTTPHeaderField:"Content-Type")
            r.httpBody=Data("{\"op\":\"leave\"}".utf8);URLSession.shared.dataTask(with:r).resume()
        }
        leaveURL=nil;accessToken="";pip?.stopPictureInPicture();blank();stats="Chưa có dữ liệu đường truyền"
        try? AVAudioSession.sharedInstance().setActive(false,options:.notifyOthersOnDeactivation)
    }
    func pictureInPictureController(_ pictureInPictureController:AVPictureInPictureController,failedToStartPictureInPictureWithError error:Error){message="PiP: "+error.localizedDescription}
    func pictureInPictureControllerDidStartPictureInPicture(_ pictureInPictureController:AVPictureInPictureController){
        pipActive=true
        if let last = lastPixelBuffer { enqueue(last, forceAll: true) }
    }
    func pictureInPictureControllerDidStopPictureInPicture(_ pictureInPictureController:AVPictureInPictureController){
        pipActive=false
        if let last = lastPixelBuffer, connected { enqueue(last, forceAll: true) }
    }
    func pictureInPictureController(_ pictureInPictureController:AVPictureInPictureController,restoreUserInterfaceForPictureInPictureStopWithCompletionHandler completionHandler:@escaping(Bool)->Void){completionHandler(true)}
}
struct ViewerView:View {
    @StateObject private var engine=ViewerEngine()
    @State private var viewerName = UserDefaults.standard.string(forKey: "aov_viewer_name") ?? ""
    @State private var roomOrLink=""
    @State private var password=""
    @State private var forceRelay=false
    @State private var renameText=""
    var body:some View {
        NavigationStack {
            ScrollView {
                VStack(spacing:16) {
                    // Header Brand
                    HStack {
                        VStack(alignment:.leading,spacing:2) {
                            Text("MA GIÁO")
                                .font(.system(size:32,weight:.black,design:.rounded))
                                .foregroundStyle(LinearGradient(colors:[Studio.gold,Color(red:1,green:0.91,blue:0.58)],startPoint:.topLeading,endPoint:.bottomTrailing))
                            Text("Thắng Bại Tại Map")
                                .font(.system(size:12,weight:.bold,design:.rounded))
                                .tracking(2)
                                .foregroundStyle(.white.opacity(0.85))
                        }
                        Spacer()
                        HStack(spacing:6) {
                            Circle().fill(engine.connected ? Color.green : Studio.aqua).frame(width:8,height:8)
                            Text(engine.connected ? "Đang xem":"Sẵn sàng").font(.caption.bold()).foregroundStyle(.white)
                        }
                        .padding(.horizontal,12).padding(.vertical,6)
                        .background(Color.white.opacity(0.08),in:Capsule())
                        .overlay(Capsule().stroke(Color.white.opacity(0.15),lineWidth:1))
                    }
                    .padding(.top,4)

                    if !engine.connected {
                        // ---------------------------------------------------------
                        // THÔNG BÁO / MÀN HÌNH NHẬP THÔNG TIN VÀO PHÒNG
                        // ---------------------------------------------------------
                        VStack(alignment:.leading,spacing:12) {
                            HStack(spacing:6) {
                                Image(systemName:"person.crop.circle.badge.plus")
                                    .font(.subheadline.bold())
                                    .foregroundStyle(Studio.gold)
                                Text("VÀO PHÒNG XEM MAP")
                                    .font(.system(size:13,weight:.bold,design:.rounded))
                                    .tracking(1)
                                    .foregroundStyle(.white)
                            }

                            // 1. Ô NHẬP TÊN NGƯỜI XEM
                            HStack(spacing:8) {
                                Image(systemName:"person.fill")
                                    .font(.caption)
                                    .foregroundStyle(Studio.gold)
                                TextField("Tên của bạn...", text:$viewerName)
                                    .font(.subheadline)
                                    .autocorrectionDisabled()
                                if !viewerName.isEmpty {
                                    Button { viewerName="" } label: {
                                        Image(systemName:"xmark.circle.fill")
                                            .font(.caption2)
                                            .foregroundStyle(.secondary)
                                    }
                                }
                            }
                            .padding(.horizontal,10)
                            .padding(.vertical,10)
                            .background(Color.black.opacity(0.45),in:RoundedRectangle(cornerRadius:12))
                            .overlay(RoundedRectangle(cornerRadius:12).stroke(Color.white.opacity(0.15),lineWidth:1))

                            // 2. Ô NHẬP ID/LINK VÀ MẬT KHẨU CÙNG 1 HÀNG
                            HStack(spacing:8) {
                                HStack(spacing:6) {
                                    Image(systemName:"number")
                                        .font(.caption2)
                                        .foregroundStyle(Studio.aqua)
                                    TextField("Nhập ID / Link", text:$roomOrLink)
                                        .font(.subheadline)
                                        .textInputAutocapitalization(.characters)
                                        .autocorrectionDisabled()
                                    if !roomOrLink.isEmpty {
                                        Button { roomOrLink="" } label: {
                                            Image(systemName:"xmark.circle.fill")
                                                .font(.caption2)
                                                .foregroundStyle(.secondary)
                                        }
                                    } else {
                                        Button {
                                            if let clip=UIPasteboard.general.string {
                                                roomOrLink=clip.trimmingCharacters(in:.whitespacesAndNewlines)
                                            }
                                        } label: {
                                            Image(systemName:"doc.on.clipboard")
                                                .font(.caption2)
                                                .foregroundStyle(Studio.aqua)
                                        }
                                    }
                                }
                                .padding(.horizontal,10)
                                .padding(.vertical,10)
                                .background(Color.black.opacity(0.45),in:RoundedRectangle(cornerRadius:12))
                                .overlay(RoundedRectangle(cornerRadius:12).stroke(Color.white.opacity(0.15),lineWidth:1))

                                HStack(spacing:6) {
                                    Image(systemName:"lock.fill")
                                        .font(.caption2)
                                        .foregroundStyle(Studio.gold)
                                    SecureField("Mật khẩu", text:$password)
                                        .font(.subheadline)
                                }
                                .padding(.horizontal,10)
                                .padding(.vertical,10)
                                .frame(width:110)
                                .background(Color.black.opacity(0.45),in:RoundedRectangle(cornerRadius:12))
                                .overlay(RoundedRectangle(cornerRadius:12).stroke(Color.white.opacity(0.15),lineWidth:1))
                            }

                            // 3. NÚT VÀO PHÒNG
                            Button {
                                let finalName=viewerName.trimmingCharacters(in:.whitespacesAndNewlines).isEmpty ? "Đồng đội" : viewerName.trimmingCharacters(in:.whitespacesAndNewlines)
                                viewerName=finalName
                                renameText=finalName
                                Task {
                                    await engine.connect(link:roomOrLink,password:password,name:finalName,forceRelay:forceRelay)
                                }
                            } label: {
                                HStack(spacing:6) {
                                    Image(systemName:"play.fill")
                                        .font(.caption)
                                    Text("Vào Phòng")
                                        .font(.system(size:15,weight:.bold,design:.rounded))
                                }
                                .foregroundStyle(.black)
                                .frame(maxWidth:.infinity)
                                .frame(height:46)
                                .background(
                                    LinearGradient(colors:[Studio.gold,Color(red:1,green:0.84,blue:0.38)],startPoint:.topLeading,endPoint:.bottomTrailing),
                                    in:RoundedRectangle(cornerRadius:12)
                                )
                                .shadow(color:Studio.gold.opacity(0.35),radius:6,y:2)
                            }
                            .disabled(roomOrLink.trimmingCharacters(in:.whitespacesAndNewlines).isEmpty)
                            .opacity(roomOrLink.trimmingCharacters(in:.whitespacesAndNewlines).isEmpty ? 0.6 : 1.0)
                        }
                        .padding(14)
                        .background(Color.white.opacity(0.04),in:RoundedRectangle(cornerRadius:18))
                        .overlay(RoundedRectangle(cornerRadius:18).stroke(Color.white.opacity(0.08),lineWidth:1))

                        if !engine.message.isEmpty && engine.message != "Dán link do máy phát chia sẻ." {
                            Text(engine.message)
                                .font(.caption.bold())
                                .foregroundStyle(Studio.aqua)
                                .multilineTextAlignment(.center)
                                .padding(.horizontal)
                        }
                    } else {
                        // ---------------------------------------------------------
                        // GIAO DIỆN CHÍNH (KHI ĐÃ VÀO PHÒNG)
                        // ---------------------------------------------------------
                        VStack(alignment:.leading,spacing:12) {
                            // Ô ĐỔI TÊN BẤT KỲ KHI NÀO
                            HStack(spacing:8) {
                                Image(systemName:"person.crop.circle.badge.checkmark")
                                    .font(.subheadline)
                                    .foregroundStyle(Studio.gold)
                                TextField("Tên của bạn...", text:$renameText)
                                    .font(.subheadline.bold())
                                    .foregroundStyle(.white)
                                    .autocorrectionDisabled()

                                let trimmed=renameText.trimmingCharacters(in:.whitespacesAndNewlines)
                                let canSave = !trimmed.isEmpty && trimmed != engine.viewerName

                                Button {
                                    engine.rename(trimmed)
                                } label: {
                                    Text("Lưu tên")
                                        .font(.caption.bold())
                                        .foregroundStyle(.black)
                                        .padding(.horizontal,12)
                                        .padding(.vertical,6)
                                        .background(canSave ? Studio.aqua : Color.gray.opacity(0.4),in:Capsule())
                                }
                                .disabled(!canSave)
                            }
                            .padding(.horizontal,12)
                            .padding(.vertical,8)
                            .background(Color.black.opacity(0.45),in:RoundedRectangle(cornerRadius:12))
                            .overlay(RoundedRectangle(cornerRadius:12).stroke(Studio.gold.opacity(0.3),lineWidth:1))

                            // HÀNG NÚT: CỬA SỔ MAP VÀ RỜI PHÒNG
                            HStack(spacing:10) {
                                Button {
                                    engine.startPiP()
                                } label: {
                                    HStack(spacing:6) {
                                        Image(systemName:"pip.enter")
                                            .font(.caption)
                                        Text(engine.pipActive ? "Đang Mở" : "Cửa Sổ Map")
                                            .font(.system(size:15,weight:.bold,design:.rounded))
                                    }
                                    .foregroundStyle(.black)
                                    .frame(maxWidth:.infinity)
                                    .frame(height:46)
                                    .background(
                                        LinearGradient(colors:[Studio.aqua,Color(red:0.4,green:0.85,blue:1)],startPoint:.topLeading,endPoint:.bottomTrailing),
                                        in:RoundedRectangle(cornerRadius:12)
                                    )
                                    .shadow(color:Studio.aqua.opacity(0.35),radius:6,y:2)
                                }
                                .disabled(!engine.hasFrame || engine.pipActive)
                                .opacity(!engine.hasFrame || engine.pipActive ? 0.5 : 1.0)

                                Button(role:.destructive) {
                                    engine.stop()
                                } label: {
                                    HStack(spacing:4) {
                                        Image(systemName:"xmark")
                                            .font(.caption.bold())
                                        Text("Rời")
                                            .font(.system(size:13,weight:.bold,design:.rounded))
                                    }
                                    .foregroundStyle(.red)
                                    .padding(.horizontal,14)
                                    .frame(height:46)
                                    .background(Color.red.opacity(0.15),in:RoundedRectangle(cornerRadius:12))
                                    .overlay(RoundedRectangle(cornerRadius:12).stroke(Color.red.opacity(0.3),lineWidth:1))
                                }
                            }
                        }
                        .padding(14)
                        .background(Color.white.opacity(0.04),in:RoundedRectangle(cornerRadius:18))
                        .overlay(RoundedRectangle(cornerRadius:18).stroke(Color.white.opacity(0.08),lineWidth:1))

                        // Khung xem trước hình vuông 1:1
                        VStack(spacing:8) {
                            MapPreview(engine:engine)
                                .aspectRatio(1, contentMode:.fit)
                                .frame(maxWidth:260)
                                .background(.black)
                                .clipShape(RoundedRectangle(cornerRadius:16))
                                .overlay(RoundedRectangle(cornerRadius:16).stroke(Studio.aqua.opacity(0.4),lineWidth:1))
                                .shadow(color:Studio.aqua.opacity(0.2),radius:10)

                            HStack {
                                Circle()
                                    .fill(engine.hasFrame ? Color.green : Color.orange)
                                    .frame(width:6,height:6)
                                Text(engine.message)
                                    .font(.caption.bold())
                                    .foregroundStyle(engine.hasFrame ? Color.green : Studio.aqua)
                            }
                            if !engine.stats.isEmpty {
                                Text(engine.stats)
                                    .font(.system(size:11,design:.monospaced))
                                    .foregroundStyle(.secondary)
                            }
                        }
                        .frame(maxWidth:.infinity)
                    }

                    // Hero Art
                    HeroBannerView()
                }
                .padding()
            }
            .animation(.easeInOut(duration:0.25),value:engine.connected)
            .background(LinearGradient(colors:[Studio.background,Color(red:0.01,green:0.08,blue:0.14),Studio.background],startPoint:.topLeading,endPoint:.bottomTrailing).ignoresSafeArea())
            .navigationBarHidden(true)
            .onAppear {
                if viewerName.isEmpty {
                    viewerName=UserDefaults.standard.string(forKey:"aov_viewer_name") ?? ""
                }
                if roomOrLink.isEmpty, let clip=UIPasteboard.general.string {
                    let c=clip.trimmingCharacters(in:.whitespacesAndNewlines)
                    if c.contains("https://") || (c.count>=4 && c.count<=16 && !c.contains(" ")) {
                        roomOrLink=c
                    }
                }
                renameText=engine.viewerName.isEmpty ? viewerName : engine.viewerName
            }
            .onChange(of: engine.viewerName) { newName in
                renameText=newName
            }
        }
    }
}
