import Foundation
import MetricKit
import os

// Only numeric aggregates are retained. Never persist the raw MetricKit payload.
final class SystemMetrics: NSObject, MXMetricManagerSubscriber {
  static let shared = SystemMetrics()
  static let log = OSLog(subsystem: "com.dormpanel.timetable", category: .pointsOfInterest)
  private let start = ProcessInfo.processInfo.systemUptime
  private var firstFrame = true

  @MainActor func appeared() {
    guard firstFrame else { return }
    firstFrame = false
    let ms = Int((ProcessInfo.processInfo.systemUptime - start) * 1000)
    UserDefaults.standard.set(ms, forKey: "launchMs")
    os_signpost(.event, log: Self.log, name: "Root appeared")
  }

  func didReceive(_ payloads: [MXMetricPayload]) {
    guard let payload = payloads.last else { return }
    let defaults = UserDefaults.standard
    if let peak = payload.memoryMetrics?.peakMemoryUsage {
      defaults.set(Int(peak.converted(to: .megabytes).value), forKey: "peakMB")
    }
    if let runtime = payload.applicationTimeMetrics?.cumulativeBackgroundTime {
      defaults.set(Int(runtime.converted(to: .seconds).value), forKey: "backgroundSeconds")
    }
    defaults.set(payload.timeStampEnd, forKey: "metricEnd")
  }
}
