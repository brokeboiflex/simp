// Draws the default brand icon. From android/: swift branding/simp-icon.swift branding/simp-icon.png
import AppKit
import CoreGraphics
import CoreText

let size: CGFloat = 1024
let orange = CGColor(srgbRed: 0xD9/255, green: 0x57/255, blue: 0x1F/255, alpha: 1)
let white = CGColor(srgbRed: 1, green: 1, blue: 1, alpha: 1)
let space = CGColorSpace(name: CGColorSpace.sRGB)!
let ctx = CGContext(data: nil, width: Int(size), height: Int(size), bitsPerComponent: 8, bytesPerRow: 0, space: space, bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)!
ctx.setFillColor(orange); ctx.fill(CGRect(x: 0, y: 0, width: size, height: size))

// A SIM card: portrait, rounded, top-right corner cut. CoreGraphics' origin is bottom-left.
let card = CGRect(x: 232, y: 152, width: 560, height: 720), r: CGFloat = 56, cut: CGFloat = 150
let path = CGMutablePath()
path.move(to: CGPoint(x: card.minX + r, y: card.minY))
path.addLine(to: CGPoint(x: card.maxX - r, y: card.minY))
path.addArc(tangent1End: CGPoint(x: card.maxX, y: card.minY), tangent2End: CGPoint(x: card.maxX, y: card.minY + r), radius: r)
path.addLine(to: CGPoint(x: card.maxX, y: card.maxY - cut))
path.addLine(to: CGPoint(x: card.maxX - cut, y: card.maxY))
path.addLine(to: CGPoint(x: card.minX + r, y: card.maxY))
path.addArc(tangent1End: CGPoint(x: card.minX, y: card.maxY), tangent2End: CGPoint(x: card.minX, y: card.maxY - r), radius: r)
path.addLine(to: CGPoint(x: card.minX, y: card.minY + r))
path.addArc(tangent1End: CGPoint(x: card.minX, y: card.minY), tangent2End: CGPoint(x: card.minX + r, y: card.minY), radius: r)
path.closeSubpath()
ctx.setFillColor(white); ctx.addPath(path); ctx.fillPath()

// The chip: an orange pad with white contact lines.
let chip = CGRect(x: 372, y: 520, width: 280, height: 210)
ctx.setFillColor(orange); ctx.addPath(CGPath(roundedRect: chip, cornerWidth: 34, cornerHeight: 34, transform: nil)); ctx.fillPath()
ctx.setStrokeColor(white); ctx.setLineWidth(16); ctx.setLineCap(.round)
for y in [chip.minY + 70, chip.maxY - 70] { ctx.move(to: CGPoint(x: chip.minX + 30, y: y)); ctx.addLine(to: CGPoint(x: chip.maxX - 30, y: y)) }
ctx.move(to: CGPoint(x: chip.midX, y: chip.minY + 30)); ctx.addLine(to: CGPoint(x: chip.midX, y: chip.maxY - 30))
ctx.strokePath()

// Wordmark.
let font = CTFontCreateWithName("HelveticaNeue-Bold" as CFString, 148, nil)
let text = NSAttributedString(string: "SIMP", attributes: [.font: font, .foregroundColor: NSColor(cgColor: orange)!, .kern: 6])
let line = CTLineCreateWithAttributedString(text)
let bounds = CTLineGetBoundsWithOptions(line, .useGlyphPathBounds)
ctx.textPosition = CGPoint(x: size / 2 - bounds.width / 2 - bounds.minX, y: 250)
CTLineDraw(line, ctx)

let image = ctx.makeImage()!
let dest = CGImageDestinationCreateWithURL(URL(fileURLWithPath: CommandLine.arguments[1]) as CFURL, "public.png" as CFString, 1, nil)!
CGImageDestinationAddImage(dest, image, nil); CGImageDestinationFinalize(dest)
