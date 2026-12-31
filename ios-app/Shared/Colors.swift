import SwiftUI

let palette = [
  0x0040ff, 0xbfff00, 0xff0040, 0x4000ff, 0xffbf00, 0x00ffff, 0xff4000, 0x59acff, 0x802d2d,
  0x2d806b, 0x806000, 0x00ff80, 0xff00ff, 0x00ff00, 0x008000, 0xbf43bf,
]
func courseTint(_ rgb: Int, _ dark: Bool? = nil) -> Color {
  func channel(_ shift: Int) -> Double {
    let c = Double(rgb >> shift & 255)
    guard let dark else { return c / 255 }
    return floor(dark ? c * 0.33 + 14 : c * 0.32 + 255 * 0.68) / 255
  }
  return Color(red: channel(16), green: channel(8), blue: channel(0))
}
