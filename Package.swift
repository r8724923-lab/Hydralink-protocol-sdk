// swift-tools-version: 5.9
import PackageDescription

let package = Package(
    name: "HydraLinkUndergroundSDK",
    platforms: [
        .iOS(.v15),
        .macOS(.v12)
    ],
    products: [
        .library(
            name: "HydraLinkUndergroundSDK",
            type: .dynamic,
            targets: ["HydraLinkUndergroundSDK"]
        )
    ],
    targets: [
        .target(
            name: "HydraLinkUndergroundSDK",
            path: "sdk/ios"
        )
    ]
)
