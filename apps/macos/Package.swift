// swift-tools-version:5.9
import PackageDescription

let package = Package(
    name: "ClipRelayMenuBar",
    platforms: [.macOS(.v13)],
    products: [
        .executable(name: "ClipRelayMenuBar", targets: ["ClipRelayMenuBar"]),
        .library(name: "ClipRelayCore", targets: ["ClipRelayCore"]),
    ],
    targets: [
        .target(
            name: "ClipRelayCore",
            path: "Sources/ClipRelayCore"
        ),
        .executableTarget(
            name: "ClipRelayMenuBar",
            dependencies: ["ClipRelayCore"],
            path: "Sources/ClipRelayMenuBar"
        ),
        .testTarget(
            name: "ClipRelayCoreTests",
            dependencies: ["ClipRelayCore"],
            path: "Tests/ClipRelayCoreTests"
        ),
    ]
)
