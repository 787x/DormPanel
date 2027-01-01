// A live process may still show the launch surface or the previous appearance.
// Inspect the demo's content area only, excluding system bars and screen corners.
import Foundation
#if os(macOS)
import CoreGraphics
import ImageIO
#endif

let width = 160
let height = 200

func pixels(_ path: String) throws -> [UInt8] {
  let file = URL(fileURLWithPath: path)
  #if os(macOS)
  guard let source = CGImageSourceCreateWithURL(file as CFURL, nil),
    let image = CGImageSourceCreateImageAtIndex(source, 0, nil)
  else { throw CocoaError(.fileReadCorruptFile) }
  var data = [UInt8](repeating: 0, count: width * height * 4)
  try data.withUnsafeMutableBytes { buffer in
    let format = CGBitmapInfo.byteOrder32Big.rawValue | CGImageAlphaInfo.premultipliedLast.rawValue
    guard let context = CGContext(data: buffer.baseAddress, width: width, height: height,
      bitsPerComponent: 8, bytesPerRow: width * 4, space: CGColorSpaceCreateDeviceRGB(),
      bitmapInfo: format) else { throw CocoaError(.fileReadCorruptFile) }
    context.interpolationQuality = .high
    context.draw(image, in: CGRect(x: 0, y: 0, width: CGFloat(width), height: CGFloat(height)))
  }
  return data
  #else
  // Portable input for checking the thresholds with downsampled RGBA fixtures.
  return Array(try Data(contentsOf: file))
  #endif
}

guard CommandLine.arguments.count == 3 else { exit(2) }
let mode = CommandLine.arguments[1]
let data = try pixels(CommandLine.arguments[2])
guard data.count == width * height * 4 else { exit(2) }
var light = 0, dark = 0, colored = 0, samples = 0
for y in 16..<(height - 16) {
  for x in 2..<(width - 2) {
    samples += 1
    let index = (width * y + x) * 4
    let r = Int(data[index]), g = Int(data[index + 1]), b = Int(data[index + 2])
    if r + g + b > 3 * 190 { light += 1 }
    if r + g + b < 3 * 80 { dark += 1 }
    if max(r, g, b) - min(r, g, b) >= 15 { colored += 1 }
  }
}
print("Demo frame: mode=\(mode), light=\(light), dark=\(dark), colored=\(colored)")
// The timetable always includes tinted course cards and navigation controls.
let expected = mode == "light" ? light : dark
guard ["light", "dark"].contains(mode), expected > samples / 2, colored >= 40 else { exit(1) }
