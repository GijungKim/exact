import ExactAppModules
import ExactModules
import Metal
@preconcurrency import ScreenCaptureKit
import os

final class WindowCaptureModule: ExactModule {
  var consumer: any WindowFrameConsumer = FrameProbe()
  private var session: WindowSession?

  func windowCapture(context: CallContext) -> AsyncStream<WindowCaptureState> {
    AsyncStream(bufferingPolicy: .bufferingNewest(1)) { reader in
      let picker = SCContentSharingPicker.shared
      guard #available(macOS 15.2, *), let device = MTLCreateSystemDefaultDevice() else {
        reader.yield(.init(state: "ended", reason: "unsupported", skipped: 0))
        reader.finish()
        return
      }
      guard !picker.isActive else {
        reader.yield(.init(state: "ended", reason: "busy", skipped: 0))
        reader.finish()
        return
      }
      let frames = WindowFrames(device: device, consumer: consumer, reader: reader)
      let capture = WindowSession(picker: picker, frames: frames)
      session = capture
      reader.onTermination = { [weak capture, weak frames] _ in
        frames?.end("stopped")
        Task { @MainActor in capture?.stop() }
      }
      capture.choose()
    }
  }

  override func destroy() {
    session?.stop()
    session = nil
  }
}

@MainActor
private final class WindowSession: NSObject, SCContentSharingPickerObserver, SCStreamDelegate {
  private let picker: SCContentSharingPicker
  private let previous: SCContentSharingPickerConfiguration
  private let frames: WindowFrames
  private var source: SCStream?
  private var stopped = false

  init(picker: SCContentSharingPicker, frames: WindowFrames) {
    self.picker = picker
    previous = picker.defaultConfiguration
    self.frames = frames
  }

  func choose() {
    var options = SCContentSharingPickerConfiguration()
    options.allowedPickerModes = .singleWindow
    options.allowsChangingSelectedContent = false
    picker.defaultConfiguration = options
    picker.add(self)
    picker.isActive = true
    frames.reader.yield(.init(state: "choosing", reason: "", skipped: 0))
    picker.present(using: .window)
  }

  func stop(_ reason: String = "stopped") {
    guard !stopped else { return }
    stopped = true
    frames.end(reason)
    picker.remove(self)
    picker.isActive = false
    picker.defaultConfiguration = previous
    source?.stopCapture { _ in }
    source = nil
  }

  nonisolated func contentSharingPicker(
    _ picker: SCContentSharingPicker, didCancelFor stream: SCStream?
  ) {
    guard stream == nil else { return }
    Task { @MainActor in if source == nil { stop("cancelled") } }
  }

  nonisolated func contentSharingPickerStartDidFailWithError(_ error: Error) {
    Task { @MainActor in if source == nil { stop("failed") } }
  }

  nonisolated func contentSharingPicker(
    _ picker: SCContentSharingPicker, didUpdateWith filter: SCContentFilter, for stream: SCStream?
  ) {
    guard stream == nil else { return }
    Task { @MainActor in await start(filter) }
  }

  private func start(_ filter: SCContentFilter) async {
    guard !stopped, source == nil, !frames.ended else { return }
    guard #available(macOS 15.2, *), filter.style == .window, filter.includedWindows.count == 1
    else { return stop("invalid-selection") }
    let options = SCStreamConfiguration()
    let scale = CGFloat(filter.pointPixelScale)
    options.width = Int(ceil(filter.contentRect.width * scale))
    options.height = Int(ceil(filter.contentRect.height * scale))
    options.minimumFrameInterval = CMTime(value: 1, timescale: 60)
    options.pixelFormat = kCVPixelFormatType_32BGRA
    options.ignoreShadowsSingleWindow = true
    options.includeChildWindows = false
    options.preservesAspectRatio = true
    options.capturesAudio = false
    options.queueDepth = 5
    let stream = SCStream(filter: filter, configuration: options, delegate: self)
    source = stream
    do {
      try stream.addStreamOutput(frames, type: .screen, sampleHandlerQueue: frames.input)
      try await stream.startCapture()
      if stopped {
        try? await stream.stopCapture()
      } else {
        frames.started()
      }
    } catch {
      stop("failed")
    }
  }

  nonisolated func streamDidBecomeInactive(_ stream: SCStream) {
    Task { @MainActor in stop("window-closed") }
  }

  nonisolated func stream(_ stream: SCStream, didStopWithError error: Error) {
    let code = (error as? SCStreamError)?.code
    let reason =
      code == .userStopped ? "stopped" : code == .noCaptureSource ? "window-closed" : "failed"
    Task { @MainActor in stop(reason) }
  }
}

private final class WindowFrames: NSObject, SCStreamOutput, Sendable {
  struct Picture {
    let buffer: CVPixelBuffer
    let time: CMTime
    let rect: CGRect
  }

  struct Queue {
    var pending: Picture?
    var draining = false
    var skipped = 0
    var phase = "choosing"

    var acceptsFrames: Bool { phase != "stopping" && phase != "ended" }
  }

  let reader: AsyncStream<WindowCaptureState>.Continuation
  let input = DispatchQueue(label: "window-capture.input")
  let output = DispatchQueue(label: "window-capture.consumer")
  private let queue = OSAllocatedUnfairLock(uncheckedState: Queue())
  private let device: any MTLDevice
  private let consumer: any WindowFrameConsumer

  init(
    device: any MTLDevice, consumer: any WindowFrameConsumer,
    reader: AsyncStream<WindowCaptureState>.Continuation
  ) {
    self.device = device
    self.consumer = consumer
    self.reader = reader
  }

  var ended: Bool { queue.withLockUnchecked { !$0.acceptsFrames } }

  func started() {
    queue.withLockUnchecked { state in
      guard state.phase == "choosing" else { return }
      state.phase = "running"
      reader.yield(.init(state: "running", reason: "", skipped: 0))
    }
  }

  func end(_ reason: String) {
    let skipped = queue.withLockUnchecked { state -> Int? in
      guard state.phase != "ended" else { return nil }
      state.phase = "ended"
      state.pending = nil
      return state.skipped
    }
    guard let skipped else { return }
    reader.yield(.init(state: "ended", reason: reason, skipped: Double(skipped)))
    reader.finish()
  }

  func stream(
    _ stream: SCStream, didOutputSampleBuffer sample: CMSampleBuffer, of type: SCStreamOutputType
  ) {
    guard type == .screen, sample.isValid,
      let info =
        (CMSampleBufferGetSampleAttachmentsArray(sample, createIfNecessary: false)
        as? [[SCStreamFrameInfo: Any]])?.first,
      let status = info[.status] as? Int
    else { return }
    switch SCFrameStatus(rawValue: status) {
    case .stopped:
      queue.withLockUnchecked { state in
        guard state.acceptsFrames else { return }
        state.phase = "stopping"
        state.pending = nil
      }
    case .blank, .suspended: offer(nil)
    case .complete:
      guard let buffer = sample.imageBuffer, sample.presentationTimeStamp.isNumeric,
        let bounds = info[.contentRect] as? NSDictionary,
        let rect = CGRect(dictionaryRepresentation: bounds),
        let scale = info[.scaleFactor] as? CGFloat, scale > 0
      else { return }
      let surface = CGRect(
        x: 0, y: 0, width: CVPixelBufferGetWidth(buffer), height: CVPixelBufferGetHeight(buffer))
      let valid = rect.applying(.init(scaleX: scale, y: scale)).intersection(surface)
      guard !valid.isEmpty else { return }
      offer(Picture(buffer: buffer, time: sample.presentationTimeStamp, rect: valid))
    default: break
    }
  }

  private func offer(_ picture: Picture?) {
    let schedule = queue.withLockUnchecked { state in
      guard state.acceptsFrames else { return false }
      let next = picture == nil ? "paused" : "running"
      let replaced = state.pending != nil && picture != nil
      if replaced { state.skipped += 1 }
      state.pending = picture
      if state.phase != next || replaced {
        state.phase = next
        reader.yield(.init(state: next, reason: "", skipped: Double(state.skipped)))
      }
      guard picture != nil, !state.draining else { return false }
      state.draining = true
      return true
    }
    if schedule { output.async { self.drain() } }
  }

  private func drain() {
    while let picture = queue.withLockUnchecked({ state in
      let picture = state.pending
      state.pending = nil
      state.draining = picture != nil
      return picture
    }) {
      let buffer = picture.buffer
      let descriptor = MTLTextureDescriptor.texture2DDescriptor(
        pixelFormat: .bgra8Unorm, width: CVPixelBufferGetWidth(buffer),
        height: CVPixelBufferGetHeight(buffer), mipmapped: false)
      descriptor.storageMode = .shared
      guard let surface = CVPixelBufferGetIOSurface(buffer)?.takeUnretainedValue(),
        let texture = device.makeTexture(descriptor: descriptor, iosurface: surface, plane: 0)
      else { return end("failed") }
      guard !ended else { return }
      withExtendedLifetime(buffer) {
        consumer.consume(
          WindowFrame(
            captureTime: picture.time, pixelFormat: CVPixelBufferGetPixelFormatType(buffer),
            texture: texture, validRect: picture.rect))
      }
    }
  }
}
