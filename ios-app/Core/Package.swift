// swift-tools-version: 5.10
import PackageDescription

// BackupArchive uses Apple Security and CommonCrypto. The macOS job always
// builds the complete package; Linux also exercises process-death recovery.
#if os(Linux)
let platformExclusions = ["BackupArchive.swift"]
let testExclusions = ["StageCTests.swift"]
#else
let platformExclusions: [String] = []
let testExclusions: [String] = []
#endif

let package = Package(
  name: "DormCore",
  platforms: [.iOS("18.0"), .macOS(.v14)],
  products: [.library(name: "DormCore", targets: ["DormCore"])],
  targets: [
    .target(
      name: "CSQLite",
      path: "Sources/CSQLite",
      publicHeadersPath: "include",
      linkerSettings: [.linkedLibrary("sqlite3")]
    ),
    .target(
      name: "DormCore",
      dependencies: ["CSQLite"], exclude: platformExclusions
    ),
    .testTarget(
      name: "DormCoreTests",
      dependencies: ["DormCore"], exclude: testExclusions
    ),
  ]
)
