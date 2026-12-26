import Foundation
import Metal
import ScreenCaptureKit

@MainActor class ExactModule {
  func destroy() {}
}
struct CallContext {}
struct WindowCaptureState: Sendable {
  let state, reason: String
  let skipped: Double
}

private protocol SCContentSharingPickerObserver {}
private protocol SCStreamDelegate {}
private protocol SCStreamOutput {}

@MainActor private final class SCContentSharingPicker {
  static let shared = SCContentSharingPicker()
  var defaultConfiguration = SCContentSharingPickerConfiguration()
  var isActive = false
  weak var observer: WindowSession?
  let stops = AsyncStream<Void>.makeStream()

  func add(_ session: WindowSession) {
    precondition(observer == nil)
    observer = session
  }
  func remove(_ session: WindowSession) {
    precondition(observer === session)
    observer = nil
    stops.continuation.yield(())
  }
  func present(using style: SCShareableContentStyle) {
    precondition(isActive && style == .window)
    precondition(defaultConfiguration.allowedPickerModes == .singleWindow)
    precondition(!defaultConfiguration.allowsChangingSelectedContent)
  }
}

private struct SCContentFilter: Sendable {
  var style = SCShareableContentStyle.window
  let includedWindows = [1]
  let pointPixelScale: Float = 2
  let contentRect = CGRect(x: 0, y: 0, width: 960, height: 540)
}

@MainActor private final class SCStream {
  static let starts = AsyncStream<SCStream>.makeStream()
  private var frames: WindowFrames!
  weak var lastImage: CVPixelBuffer?
  var stopped = false

  @available(macOS 15.2, *)
  init(filter: SCContentFilter, configuration: SCStreamConfiguration, delegate: WindowSession) {
    precondition(
      filter.style == .window && !configuration.capturesAudio && !configuration.includeChildWindows)
    precondition(configuration.width == 1920 && configuration.height == 1080)
    precondition(configuration.minimumFrameInterval == .zero)
  }
  func addStreamOutput(
    _ frames: WindowFrames, type: SCStreamOutputType, sampleHandlerQueue: DispatchQueue
  ) throws {
    precondition(type == .screen && sampleHandlerQueue === frames.input)
    self.frames = frames
  }
  func startCapture() async throws { Self.starts.continuation.yield(self) }
  func stopCapture() async throws { stopped = true }
  func stopCapture(completionHandler: (Error?) -> Void) {
    stopped = true
    completionHandler(nil)
  }
  func send(_ number: Int64, _ status: SCFrameStatus = .complete) throws {
    var image: CVPixelBuffer?
    let attributes =
      [
        kCVPixelBufferIOSurfacePropertiesKey: [:] as NSDictionary,
        kCVPixelBufferMetalCompatibilityKey: true,
      ] as CFDictionary
    precondition(
      CVPixelBufferCreate(nil, 1920, 1080, kCVPixelFormatType_32BGRA, attributes, &image) == 0)
    let buffer = image!
    lastImage = buffer
    CVPixelBufferLockBaseAddress(buffer, [])
    CVPixelBufferGetBaseAddress(buffer)!.storeBytes(of: UInt32(number), as: UInt32.self)
    CVPixelBufferUnlockBaseAddress(buffer, [])
    let timing = CMSampleTimingInfo(
      duration: .invalid, presentationTimeStamp: CMTime(value: number, timescale: 60),
      decodeTimeStamp: .invalid)
    let sample = try CMSampleBuffer(
      imageBuffer: buffer, formatDescription: CMVideoFormatDescription(imageBuffer: buffer),
      sampleTiming: timing)
    let info =
      (CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: true)
      as! [NSMutableDictionary])[0]
    info[SCStreamFrameInfo.status] = status.rawValue
    info[SCStreamFrameInfo.contentRect] =
      CGRect(x: 1, y: 2, width: 959, height: 539).dictionaryRepresentation
    info[SCStreamFrameInfo.scaleFactor] = 2.0
    frames.stream(self, didOutputSampleBuffer: sample, of: .screen)
  }
  func drain() { frames.output.sync {} }
}

private func number(_ texture: any MTLTexture) -> Int64 {
  var pixel: UInt32 = 0
  texture.getBytes(&pixel, bytesPerRow: 4, from: MTLRegionMake2D(0, 0, 1, 1), mipmapLevel: 0)
  return Int64(pixel)
}

private final class Keeper: WindowFrameConsumer {
  let received = AsyncStream<KeptWindowFrame?>.makeStream()

  func consume(_ frame: borrowing WindowFrame) {
    let kept = frame.keep()
    if let kept {
      precondition(kept.texture === frame.texture && kept.captureTime == frame.captureTime)
      precondition(kept.validRect == frame.validRect && kept.pixelFormat == frame.pixelFormat)
    }
    received.continuation.yield(kept)
  }
}

private final class Probe: WindowFrameConsumer {
  let received = AsyncStream<Int64>.makeStream()
  let resume = DispatchSemaphore(value: 0)

  func consume(_ frame: borrowing WindowFrame) {
    dispatchPrecondition(condition: .notOnQueue(.main))
    precondition(frame.pixelFormat == kCVPixelFormatType_32BGRA)
    precondition(frame.validRect == CGRect(x: 2, y: 4, width: 1918, height: 1076))
    precondition(frame.texture.width == 1920 && frame.texture.height == 1080)
    let pixel = number(frame.texture)
    precondition(frame.captureTime == CMTime(value: pixel, timescale: 60))
    received.continuation.yield(pixel)
    precondition(resume.wait(timeout: .now() + 5) == .success)
  }
}

@main struct Main {
  @MainActor static func main() async throws {
    guard #available(macOS 15.2, *) else { return }
    DispatchQueue.global().asyncAfter(deadline: .now() + 15) { fatalError("capture timed out") }
    let picker = SCContentSharingPicker.shared
    picker.defaultConfiguration.allowsChangingSelectedContent = true
    let module = WindowCaptureModule()
    let probe = Probe()
    module.consumer = probe
    var received = probe.received.stream.makeAsyncIterator()
    var starts = SCStream.starts.stream.makeAsyncIterator()
    var stops = picker.stops.stream.makeAsyncIterator()
    func open() -> AsyncStream<WindowCaptureState> { module.windowCapture(context: CallContext()) }

    var cancelled = open().makeAsyncIterator()
    let choosing = await cancelled.next()
    precondition(choosing?.state == "choosing")
    let old = picker.observer!
    var busy = WindowCaptureModule().windowCapture(context: CallContext()).makeAsyncIterator()
    let rejected = await busy.next()
    precondition(rejected?.reason == "busy" && picker.observer === old)
    old.contentSharingPicker(picker, didCancelFor: nil)
    let end = await cancelled.next()
    precondition(end?.reason == "cancelled")
    _ = await stops.next()
    precondition(!picker.isActive && picker.defaultConfiguration.allowsChangingSelectedContent)

    let waiting = open()
    let dismissed = picker.observer!
    let leave = Task { for await _ in waiting {} }
    leave.cancel()
    await leave.value
    _ = await stops.next()
    precondition(!picker.isActive)

    var invalid = open().makeAsyncIterator()
    picker.observer!.contentSharingPicker(picker, didUpdateWith: .init(style: .display), for: nil)
    _ = await stops.next()
    let refused = await invalid.next()
    precondition(refused?.reason == "invalid-selection")

    var states = open().makeAsyncIterator()
    let selected = picker.observer!
    dismissed.contentSharingPicker(picker, didUpdateWith: .init(), for: nil)
    selected.contentSharingPicker(picker, didUpdateWith: .init(), for: nil)
    let source = await starts.next()!
    var second = open().makeAsyncIterator()
    let inUse = await second.next()
    precondition(inUse?.reason == "busy" && picker.observer === selected)
    try source.send(0, .suspended)
    let paused = await states.next()
    precondition(paused?.state == "paused" && paused?.skipped == 0)
    try source.send(1)
    let first = await received.next()
    precondition(first == 1)
    try source.send(2)
    try source.send(3)
    try source.send(4, .idle)
    try source.send(5)
    let running = await states.next()
    precondition(running?.state == "running" && running?.skipped == 2)
    probe.resume.signal()
    let newest = await received.next()
    precondition(newest == 5)
    let stillBorrowed = { [weak image = source.lastImage] in image != nil }
    try source.send(6)
    precondition(stillBorrowed() && source.lastImage != nil)
    selected.streamDidBecomeInactive(source)
    _ = await stops.next()
    let closed = await states.next()
    precondition(closed?.reason == "window-closed" && closed?.skipped == 2)
    let finished = await states.next()
    precondition(finished == nil && source.stopped && source.lastImage == nil)
    probe.resume.signal()
    try source.send(7)
    source.drain()
    precondition(!stillBorrowed())

    for (code, reason) in [
      (SCStreamError.noCaptureSource, "window-closed"), (.userStopped, "stopped"),
    ] {
      var closing = open().makeAsyncIterator()
      let delegate = picker.observer!
      delegate.contentSharingPicker(picker, didUpdateWith: .init(), for: nil)
      let gone = await starts.next()!
      try gone.send(0, .suspended)
      try gone.send(0, .stopped)
      try gone.send(9)
      gone.drain()
      let error = NSError(domain: SCStreamErrorDomain, code: code.rawValue)
      delegate.stream(gone, didStopWithError: error)
      _ = await stops.next()
      let terminal = await closing.next()
      precondition(terminal?.reason == reason)
    }

    let live = open()
    picker.observer!.contentSharingPicker(picker, didUpdateWith: .init(), for: nil)
    let last = await starts.next()!
    let page = Task { for await _ in live {} }
    page.cancel()
    await page.value
    _ = await stops.next()
    precondition(last.stopped && !picker.isActive)
    try last.send(8)
    last.drain()
    probe.received.continuation.finish()
    let late = await received.next()
    precondition(late == nil)

    let keeper = Keeper()
    module.consumer = keeper
    var kept = keeper.received.stream.makeAsyncIterator()
    var session = open().makeAsyncIterator()
    picker.observer!.contentSharingPicker(picker, didUpdateWith: .init(), for: nil)
    let stream = await starts.next()!
    try stream.send(10)
    var held = await kept.next()!
    stream.drain()
    let alive = { [weak image = stream.lastImage] in image != nil }
    precondition(held!.pixelBuffer === stream.lastImage)
    try stream.send(11)
    let other = await kept.next()!
    try stream.send(12)
    let refusedKeep = await kept.next()!
    stream.drain()
    precondition(refusedKeep == nil && stream.lastImage == nil)
    precondition(alive() && number(held!.texture) == 10)
    held = nil
    precondition(!alive())
    try stream.send(13)
    let reused = await kept.next()!
    module.destroy()
    let stopped = await session.next()
    precondition(stopped?.reason == "stopped" && stopped?.skipped == 0)

    var next = open().makeAsyncIterator()
    picker.observer!.contentSharingPicker(picker, didUpdateWith: .init(), for: nil)
    let restarted = await starts.next()!
    try restarted.send(14)
    let independent = await kept.next()!
    precondition(number(independent!.texture) == 14)
    module.destroy()
    _ = await next.next()
    precondition(number(other!.texture) == 11 && number(reused!.texture) == 13)
  }
}
