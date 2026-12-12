import AppKit

// A bridge forms the bottom edge of the clipboard.
enum RelayMark {
    static func draw(in context: CGContext, size: CGFloat, color: NSColor, compact: Bool) {
        context.saveGState()
        defer { context.restoreGState() }
        context.translateBy(x: 0, y: size)
        context.scaleBy(x: size / 100, y: -size / 100)
        context.setStrokeColor(color.cgColor)
        context.setLineWidth(compact ? 7 : 5)
        context.setLineJoin(.round)
        context.setLineCap(.round)

        let path = CGMutablePath()
        path.addRoundedRect(in: CGRect(x: 37, y: 14, width: 26, height: 13), cornerWidth: 5, cornerHeight: 5)
        path.move(to: CGPoint(x: 37, y: 21))
        path.addLine(to: CGPoint(x: 34, y: 21))
        path.addQuadCurve(to: CGPoint(x: 22, y: 33), control: CGPoint(x: 22, y: 21))
        path.addLine(to: CGPoint(x: 22, y: 73))
        path.addQuadCurve(to: CGPoint(x: 34, y: 85), control: CGPoint(x: 22, y: 85))
        path.addLine(to: CGPoint(x: 35, y: 85))
        path.addCurve(to: CGPoint(x: 65, y: 85), control1: CGPoint(x: 35, y: 60), control2: CGPoint(x: 65, y: 60))
        path.addLine(to: CGPoint(x: 66, y: 85))
        path.addQuadCurve(to: CGPoint(x: 78, y: 73), control: CGPoint(x: 78, y: 85))
        path.addLine(to: CGPoint(x: 78, y: 33))
        path.addQuadCurve(to: CGPoint(x: 66, y: 21), control: CGPoint(x: 78, y: 21))
        path.addLine(to: CGPoint(x: 63, y: 21))
        context.addPath(path)
        context.strokePath()
    }
}
