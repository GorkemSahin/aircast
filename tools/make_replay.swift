// Makes a test stream with the timing of a recorded trace, followed by 20 s at 60 fps, so that playback can be tested without a phone.
// The picture is a moving pattern and the sound is a quiet tone. Usage: make_replay trace.csv out.bin [megabits per second]
// Each record: kind (1 byte, V or A), phone time and arrival time in microseconds (8 bytes each), length (4), data. Big endian.
import AVFoundation
import VideoToolbox

struct Item { let kind: UInt8; let pts: Int64; let at: Int64; let data: Data }
let args = CommandLine.arguments
let rate = args.count > 3 ? Int(args[3])! : 8
var video: [(Int64, Int64, Bool)] = [], sound: [(Int64, Int64)] = []   // Bool: the picture stands still
for l in try! String(contentsOfFile: args[1], encoding: .utf8).split(separator: "\n") {
    let f = l.split(separator: ",")
    if f.count != 5 { continue }
    if f[0] == "V" { video.append((Int64(f[1])!, Int64(f[2])!, Int(f[3])! < 250)) }
    if f[0] == "A" { sound.append((Int64(f[1])!, Int64(f[2])!)) }
}
// 60 fps with the kind of delays that the trace showed: mostly 6 ms, now and then a pause of about 100 ms.
let fastest = video.map { $0.1 - $0.0 }.min()!
let start = video.last!.0 + 500_000
var pause: Int64 = 0
for i in 0..<1200 {
    if i % 170 == 100 { pause = 110_000 }
    let pts = start + Int64(Double(i) * 1e6 / 60)
    video.append((pts, pts + fastest + 6_000 + pause, false))
    pause = max(0, pause - 16_667)
}
var a = sound.last!.0
while a < video.last!.0 { a += 10_884; sound.append((a, a + fastest - 78_000)) }

var items: [Item] = []
var session: VTCompressionSession!
VTCompressionSessionCreate(allocator: nil, width: 1920, height: 1080, codecType: kCMVideoCodecType_H264, encoderSpecification: nil,
                           imageBufferAttributes: nil, compressedDataAllocator: nil, outputCallback: nil, refcon: nil, compressionSessionOut: &session)
func set(_ k: CFString, _ v: Any) { VTSessionSetProperty(session, key: k, value: v as CFTypeRef) }
set(kVTCompressionPropertyKey_ProfileLevel, kVTProfileLevel_H264_High_4_2)
set(kVTCompressionPropertyKey_AllowFrameReordering, false)
set(kVTCompressionPropertyKey_RealTime, true)
set(kVTCompressionPropertyKey_MaxKeyFrameInterval, 1_000_000)
set(kVTCompressionPropertyKey_MaxKeyFrameIntervalDuration, 100_000)
set(kVTCompressionPropertyKey_AverageBitRate, rate * 1_000_000)
var pool: CVPixelBuffer!
CVPixelBufferCreate(nil, 1920, 1080, kCVPixelFormatType_420YpCbCr8BiPlanarFullRange, [kCVPixelBufferIOSurfacePropertiesKey: [:]] as CFDictionary, &pool)
let line = 1920 + 512
// Above 8 Mbps, fresh grain in every frame keeps the encoder busy.
let grain = rate > 8 ? 24 : 0
let waves = (0..<64).map { _ in (0..<line).map { UInt8(128 + 90 * sin(Double($0) * 2 * .pi / 128) + Double(Int.random(in: -grain...grain))) } }
var moved = 0
for v in video {
    if !v.2 { moved += 1 }
    var frame: CVPixelBuffer!
    CVPixelBufferCreate(nil, 1920, 1080, kCVPixelFormatType_420YpCbCr8BiPlanarFullRange, [kCVPixelBufferIOSurfacePropertiesKey: [:]] as CFDictionary, &frame)
    CVPixelBufferLockBaseAddress(frame, [])
    let y = CVPixelBufferGetBaseAddressOfPlane(frame, 0)!, yr = CVPixelBufferGetBytesPerRowOfPlane(frame, 0)
    for r in 0..<1080 { waves[grain == 0 || v.2 ? 0 : (r * 7 + moved * 13) % 64].withUnsafeBytes { memcpy(y + r * yr, $0.baseAddress! + (moved * 8 + r / 4) % 512, 1920) } }
    memset(CVPixelBufferGetBaseAddressOfPlane(frame, 1)!, 128, CVPixelBufferGetBytesPerRowOfPlane(frame, 1) * 540)
    CVPixelBufferUnlockBaseAddress(frame, [])
    let done = DispatchSemaphore(value: 0)
    VTCompressionSessionEncodeFrame(session, imageBuffer: frame, presentationTimeStamp: CMTime(value: v.0, timescale: 1_000_000), duration: .invalid,
                                    frameProperties: nil, infoFlagsOut: nil) { status, _, s in
        defer { done.signal() }
        guard status == 0, let s else { print("frame lost", status); return }
        var out = Data()
        let mark = Data([0, 0, 0, 1])
        let info = CMSampleBufferGetSampleAttachmentsArray(s, createIfNecessary: false) as? [[CFString: Any]]
        if info?.first?[kCMSampleAttachmentKey_NotSync] == nil {
            for i in 0..<2 {
                var p: UnsafePointer<UInt8>?, n = 0
                CMVideoFormatDescriptionGetH264ParameterSetAtIndex(CMSampleBufferGetFormatDescription(s)!, parameterSetIndex: i, parameterSetPointerOut: &p,
                                                                   parameterSetSizeOut: &n, parameterSetCountOut: nil, nalUnitHeaderLengthOut: nil)
                out += mark + Data(bytes: p!, count: n)
                if i == 0 { print("SPS", Data(bytes: p!, count: n).map { String(format: "%02x", $0) }.joined()) }
            }
        }
        let b = try! CMSampleBufferGetDataBuffer(s)!.dataBytes()
        var o = 0
        while o + 4 <= b.count {
            let n = b[o..<o + 4].reduce(0) { $0 << 8 | Int($1) }
            if b[o + 4] & 0x1f != 6 { out += mark + b[(o + 4)..<(o + 4 + n)] }
            o += 4 + n
        }
        items.append(Item(kind: 86, pts: v.0, at: v.1, data: out))
    }
    VTCompressionSessionCompleteFrames(session, untilPresentationTimeStamp: .invalid)
    done.wait()
}

let pcm = AVAudioFormat(commonFormat: .pcmFormatInt16, sampleRate: 44100, channels: 2, interleaved: true)!
var d = AudioStreamBasicDescription(mSampleRate: 44100, mFormatID: kAudioFormatMPEG4AAC_ELD, mFormatFlags: 0, mBytesPerPacket: 0, mFramesPerPacket: 480,
                                    mBytesPerFrame: 0, mChannelsPerFrame: 2, mBitsPerChannel: 0, mReserved: 0)
let conv = AVAudioConverter(from: pcm, to: AVAudioFormat(streamDescription: &d)!)!
var n = 0, k = 0
while k < sound.count {
    let out = AVAudioCompressedBuffer(format: conv.outputFormat, packetCapacity: 1, maximumPacketSize: conv.maximumOutputPacketSize)
    let st = conv.convert(to: out, error: nil) { _, state in
        let b = AVAudioPCMBuffer(pcmFormat: pcm, frameCapacity: 480)!
        b.frameLength = 480
        for i in 0..<480 { let s = Int16(300 * sin(Double(n) * 2 * .pi * 440 / 44100)); n += 1; b.int16ChannelData![0][i * 2] = s; b.int16ChannelData![0][i * 2 + 1] = s }
        state.pointee = .haveData
        return b
    }
    if st == .error { print("no sound"); break }
    if out.packetCount == 0 { continue }
    let size = Int(out.packetDescriptions?[0].mDataByteSize ?? out.byteLength)
    items.append(Item(kind: 65, pts: sound[k].0, at: sound[k].1, data: Data(bytes: out.data, count: size)))
    k += 1
}
var file = Data()
func add<T: FixedWidthInteger>(_ v: T) { withUnsafeBytes(of: v.bigEndian) { file.append(contentsOf: $0) } }
// The network never swaps two pictures.
var last: Int64 = 0
items = items.map { i in
    if i.kind != 86 { return i }
    last = max(last, i.at)
    return Item(kind: i.kind, pts: i.pts, at: last, data: i.data)
}
for i in items.enumerated().sorted(by: { ($0.element.at, $0.offset) < ($1.element.at, $1.offset) }).map({ $0.element }) { file.append(i.kind); add(i.pts); add(i.at); add(Int32(i.data.count)); file.append(i.data) }
try! file.write(to: URL(fileURLWithPath: args[2]))
print("\(video.count) pictures, \(k) sounds, \(file.count / 1024) KB")
