// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "NearbyEraseMac",
    platforms: [.macOS(.v13)],
    products: [
        .executable(name: "NearbyErase", targets: ["NearbyErase"]),
        .executable(name: "ProtocolSelfTest", targets: ["ProtocolSelfTest"]),
    ],
    targets: [
        .target(
            name: "NearbyEraseCore",
            path: "Sources/NearbyEraseCore"
        ),
        .executableTarget(
            name: "NearbyErase",
            dependencies: ["NearbyEraseCore"],
            path: "Sources/NearbyErase"
        ),
        .executableTarget(
            name: "ProtocolSelfTest",
            dependencies: ["NearbyEraseCore"],
            path: "Sources/ProtocolSelfTest"
        ),
    ]
)
