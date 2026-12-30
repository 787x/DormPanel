// swift-tools-version: 5.10
import PackageDescription
let package = Package(name: "DormCore", platforms: [.iOS("18.0"),.macOS(.v14)],
    products: [.library(name:"DormCore",targets:["DormCore"])],
    targets: [.target(name:"DormCore"),.testTarget(name:"DormCoreTests",dependencies:["DormCore"])])
