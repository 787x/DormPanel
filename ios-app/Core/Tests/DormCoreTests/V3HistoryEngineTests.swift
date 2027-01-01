import Foundation
import XCTest

@testable import DormCore

final class V3HistoryEngineTests: XCTestCase {
  private func makeEngine() throws -> (SQLiteStore, V3IndexEngine, URL) {
    let dir = URL(fileURLWithPath: NSTemporaryDirectory())
      .appendingPathComponent("dorm-v3-\(UUID().uuidString)", isDirectory: true)
    try FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
    let store = try SQLiteStore(url: dir.appendingPathComponent("test.sqlite"))
    return (store, V3IndexEngine(store: store, connId: "conn-1"), dir)
  }

  func testDiscoveryAlternatesAndNeverDeletesMissingWitnesses() throws {
    let (store, engine, dir) = try makeEngine()
    defer { try? FileManager.default.removeItem(at: dir) }

    try engine.ensureRootScope("dataset-a/")
    let t1 = try engine.nextScanTask()
    XCTAssertEqual(t1?.scope, "dataset-a/")
    XCTAssertEqual(t1?.isAudit, false)

    try engine.observe(
      scope: "dataset-a/",
      children: ["dataset-a/descriptor-1.dpv", "dataset-a/epochs/"],
      task: t1
    )
    XCTAssertFalse(try engine.isInitialScanComplete())
    XCTAssertEqual(try engine.nextTodoPaths(), ["dataset-a/descriptor-1.dpv"])

    // Simulate a server directory omission on subsequent audit: witness must survive.
    try engine.observe(scope: "dataset-a/", children: [], task: nil)
    XCTAssertEqual(try engine.nextTodoPaths(), ["dataset-a/descriptor-1.dpv"])
    XCTAssertEqual(try store.indexCount(connId: "conn-1", ns: "observed"), 1)
  }

  func testMultiEpochActivationAndCommonBaseline() throws {
    let (_, engine, dir) = try makeEngine()
    defer { try? FileManager.default.removeItem(at: dir) }

    let ds = "11111111-1111-1111-1111-111111111111"
    let e1 = "aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"
    let e2 = "bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb"
    let descHash = String(repeating: "a", count: 64)

    let g1Ref = V3NodeRef(role: 1, type: 2, epochId: e1, epochNumber: 1, objectId: "g1", hash: "h-g1")
    let g1Path = g1Ref.objectPath(datasetId: ds)
    try engine.recordVerifiedNode(
      V3NodeMeta(
        path: g1Path, objectId: "g1", hash: "h-g1", type: 2, format: 4, datasetId: ds,
        epochId: e1, epochNumber: 1, descriptorHash: descHash, refs: [], businessHash: "bh-0",
        size: 100, root: g1Path, depth: 0, jumps: []
      ), rawBytes: Data([1]))

    // Branch A & Branch B both from g1
    let c1Ref = V3NodeRef(role: 1, type: 3, epochId: e1, epochNumber: 1, objectId: "c1", hash: "h-c1")
    let c1Path = c1Ref.objectPath(datasetId: ds)
    try engine.recordVerifiedNode(
      V3NodeMeta(
        path: c1Path, objectId: "c1", hash: "h-c1", type: 3, format: 4, datasetId: ds,
        epochId: e1, epochNumber: 1, descriptorHash: descHash, refs: [g1Ref], businessHash: "bh-1",
        size: 100, root: g1Path, depth: 1, jumps: try engine.computePrimaryJumps(primaryPath: g1Path)
      ), rawBytes: Data([2]))

    let c2Ref = V3NodeRef(role: 1, type: 3, epochId: e1, epochNumber: 1, objectId: "c2", hash: "h-c2")
    let c2Path = c2Ref.objectPath(datasetId: ds)
    try engine.recordVerifiedNode(
      V3NodeMeta(
        path: c2Path, objectId: "c2", hash: "h-c2", type: 3, format: 4, datasetId: ds,
        epochId: e1, epochNumber: 1, descriptorHash: descHash, refs: [g1Ref], businessHash: "bh-2",
        size: 100, root: g1Path, depth: 1, jumps: try engine.computePrimaryJumps(primaryPath: g1Path)
      ), rawBytes: Data([3]))

    XCTAssertEqual(try engine.tips(), [c1Path, c2Path].sorted())
    XCTAssertEqual(try engine.common([c1Path, c2Path]), g1Path)

    // Epoch 2 checkpoint from c1, activated by transition
    let g2Ref = V3NodeRef(role: 5, type: 2, epochId: e2, epochNumber: 2, objectId: "g2", hash: "h-g2")
    let g2Path = g2Ref.objectPath(datasetId: ds)
    let c1SourceRef = V3NodeRef(role: 2, type: 3, epochId: e1, epochNumber: 1, objectId: "c1", hash: "h-c1")
    try engine.recordVerifiedNode(
      V3NodeMeta(
        path: g2Path, objectId: "g2", hash: "h-g2", type: 2, format: 4, datasetId: ds,
        epochId: e2, epochNumber: 2, descriptorHash: descHash, refs: [c1SourceRef],
        businessHash: "bh-1", size: 100, root: g2Path, depth: 2,
        jumps: try engine.computePrimaryJumps(primaryPath: c1Path)
      ), rawBytes: Data([4]))

    // Before transition, epoch 2 is not active yet
    XCTAssertEqual(try engine.tips(), [c1Path, c2Path].sorted())

    let tRef = V3NodeRef(role: 1, type: 4, epochId: e1, epochNumber: 1, objectId: "t1", hash: "h-t1")
    let tPath = tRef.objectPath(datasetId: ds)
    try engine.recordVerifiedNode(
      V3NodeMeta(
        path: tPath, objectId: "t1", hash: "h-t1", type: 4, format: 4, datasetId: ds,
        epochId: e1, epochNumber: 1, descriptorHash: descHash, refs: [c1SourceRef, g2Ref],
        businessHash: nil, size: 60, root: g1Path, depth: 2,
        jumps: try engine.computePrimaryJumps(primaryPath: c1Path)
      ), rawBytes: Data([5]))

    // After transition activation, g2 covers c1; frontier is now [c2, g2]
    XCTAssertEqual(try engine.tips(), [c2Path, g2Path].sorted())
    XCTAssertEqual(try engine.common([c2Path, g2Path]), g1Path)
    XCTAssertTrue(try engine.isAncestor(g1Path, g2Path))
    XCTAssertTrue(try engine.isAncestor(c1Path, g2Path))
  }

  func testFull18LevelEpochDirectoryDiscoveryAndValidation() throws {
    let (_, engine, dir) = try makeEngine()
    defer { try? FileManager.default.removeItem(at: dir) }

    let ds = "11111111-1111-1111-1111-111111111111"
    let ep = "01234567-89ab-cdef-0123-456789abcdef"
    let leafScope = engine.epochScope(datasetId: ds, epochId: ep)
    // Verify exact depth is 18: dataset-<uuid> (1) + epochs (2) + 16 hex shards (3..18)
    XCTAssertEqual(leafScope.split(separator: "/").count, V3IndexEngine.maxScopeDepth)

    // Leaf directory (depth 18) MUST accept .dpv files and reject subdirectories
    let validFile = try V3IndexEngine.validateDirectoryEntry(
      scope: leafScope, name: "genesis-22222222-2222-2222-2222-222222222222.dpv", isDir: false)
    XCTAssertEqual(validFile, leafScope + "genesis-22222222-2222-2222-2222-222222222222.dpv")

    XCTAssertThrowsError(
      try V3IndexEngine.validateDirectoryEntry(scope: leafScope, name: "aa", isDir: true))

    // Walk full 18 levels through V3IndexEngine scan queue and ensure initialComplete becomes true
    let rootScope = "dataset-\(ds)/"
    try engine.ensureRootScope(rootScope)
    let segments = ["epochs"] + [
      "01", "23", "45", "67", "89", "ab", "cd", "ef",
      "01", "23", "45", "67", "89", "ab", "cd", "ef",
    ]
    var current = rootScope
    for seg in segments {
      let task = try engine.nextScanTask(includeAudit: false)
      XCTAssertEqual(task?.scope, current)
      let child = try XCTUnwrap(
        try V3IndexEngine.validateDirectoryEntry(scope: current, name: seg, isDir: true))
      try engine.observe(scope: current, children: [child], task: task)
      current = child
    }
    XCTAssertEqual(current, leafScope)
    let leafTask = try engine.nextScanTask(includeAudit: false)
    XCTAssertEqual(leafTask?.scope, leafScope)
    let dpv = try XCTUnwrap(
      try V3IndexEngine.validateDirectoryEntry(scope: leafScope, name: "genesis-1.dpv", isDir: false))
    try engine.observe(scope: leafScope, children: [dpv], task: leafTask)

    XCTAssertTrue(try engine.isInitialScanComplete())
    XCTAssertEqual(try engine.nextTodoPaths(), [dpv])
  }

  func testActiveEpochsSortedByEpochNumberAndCrissCrossIsAncestor() throws {
    let (_, engine, dir) = try makeEngine()
    defer { try? FileManager.default.removeItem(at: dir) }

    let ds = "11111111-1111-1111-1111-111111111111"
    // Intentionally give epoch 2 a lexicographically smaller UUID than epoch 1
    let e1 = "ffffffff-ffff-ffff-ffff-ffffffffffff"
    let e2 = "00000000-0000-0000-0000-000000000002"
    let descHash = String(repeating: "a", count: 64)

    let g1Ref = V3NodeRef(role: 1, type: 2, epochId: e1, epochNumber: 1, objectId: "g1", hash: "hg1")
    let g1Path = g1Ref.objectPath(datasetId: ds)
    try engine.recordVerifiedNode(
      V3NodeMeta(
        path: g1Path, objectId: "g1", hash: "hg1", type: 2, format: 4, datasetId: ds,
        epochId: e1, epochNumber: 1, descriptorHash: descHash, refs: [], businessHash: "bh0",
        size: 10, root: g1Path, depth: 0, jumps: []
      ), rawBytes: Data([1]))

    // Criss-cross branches with distinct businessHashes
    let aRef = V3NodeRef(role: 1, type: 3, epochId: e1, epochNumber: 1, objectId: "ca", hash: "hca")
    let bRef = V3NodeRef(role: 1, type: 3, epochId: e1, epochNumber: 1, objectId: "cb", hash: "hcb")
    let aPath = aRef.objectPath(datasetId: ds)
    let bPath = bRef.objectPath(datasetId: ds)
    try engine.recordVerifiedNode(
      V3NodeMeta(
        path: aPath, objectId: "ca", hash: "hca", type: 3, format: 4, datasetId: ds,
        epochId: e1, epochNumber: 1, descriptorHash: descHash, refs: [g1Ref], businessHash: "bhA",
        size: 10, root: g1Path, depth: 1, jumps: try engine.computePrimaryJumps(primaryPath: g1Path)
      ), rawBytes: Data([2]))
    try engine.recordVerifiedNode(
      V3NodeMeta(
        path: bPath, objectId: "cb", hash: "hcb", type: 3, format: 4, datasetId: ds,
        epochId: e1, epochNumber: 1, descriptorHash: descHash, refs: [g1Ref], businessHash: "bhB",
        size: 10, root: g1Path, depth: 1, jumps: try engine.computePrimaryJumps(primaryPath: g1Path)
      ), rawBytes: Data([3]))

    let m1Ref = V3NodeRef(role: 1, type: 3, epochId: e1, epochNumber: 1, objectId: "m1", hash: "hm1")
    let m2Ref = V3NodeRef(role: 1, type: 3, epochId: e1, epochNumber: 1, objectId: "m2", hash: "hm2")
    let m1Path = m1Ref.objectPath(datasetId: ds)
    let m2Path = m2Ref.objectPath(datasetId: ds)
    try engine.recordVerifiedNode(
      V3NodeMeta(
        path: m1Path, objectId: "m1", hash: "hm1", type: 3, format: 4, datasetId: ds,
        epochId: e1, epochNumber: 1, descriptorHash: descHash, refs: [aRef, bRef],
        businessHash: "bhM1", size: 10, root: g1Path, depth: 2,
        jumps: try engine.computePrimaryJumps(primaryPath: aPath)
      ), rawBytes: Data([4]))
    try engine.recordVerifiedNode(
      V3NodeMeta(
        path: m2Path, objectId: "m2", hash: "hm2", type: 3, format: 4, datasetId: ds,
        epochId: e1, epochNumber: 1, descriptorHash: descHash, refs: [bRef, aRef],
        businessHash: "bhM2", size: 10, root: g1Path, depth: 2,
        jumps: try engine.computePrimaryJumps(primaryPath: bPath)
      ), rawBytes: Data([5]))

    // Criss-cross non-ancestors share {a, b} with different businessHashes; isAncestor must return false, NOT throw.
    XCTAssertFalse(try engine.isAncestor(m1Path, m2Path))
    XCTAssertFalse(try engine.isAncestor(m2Path, m1Path))
    XCTAssertTrue(try engine.isAncestor(aPath, m2Path))
    XCTAssertTrue(try engine.isAncestor(bPath, m1Path))

    // Epoch 2 checkpoint on m1; activeEpochs must order [e1, e2] by epochNumber ascending despite e2 < e1 lexicographically.
    let g2Ref = V3NodeRef(role: 5, type: 2, epochId: e2, epochNumber: 2, objectId: "g2", hash: "hg2")
    let g2Path = g2Ref.objectPath(datasetId: ds)
    let m1Src = V3NodeRef(role: 2, type: 3, epochId: e1, epochNumber: 1, objectId: "m1", hash: "hm1")
    try engine.recordVerifiedNode(
      V3NodeMeta(
        path: g2Path, objectId: "g2", hash: "hg2", type: 2, format: 4, datasetId: ds,
        epochId: e2, epochNumber: 2, descriptorHash: descHash, refs: [m1Src],
        businessHash: "bhM1", size: 10, root: g2Path, depth: 3,
        jumps: try engine.computePrimaryJumps(primaryPath: m1Path)
      ), rawBytes: Data([6]))
    let tRef = V3NodeRef(role: 1, type: 4, epochId: e1, epochNumber: 1, objectId: "t1", hash: "ht1")
    try engine.recordVerifiedNode(
      V3NodeMeta(
        path: tRef.objectPath(datasetId: ds), objectId: "t1", hash: "ht1", type: 4, format: 4,
        datasetId: ds, epochId: e1, epochNumber: 1, descriptorHash: descHash, refs: [m1Src, g2Ref],
        businessHash: nil, size: 10, root: g1Path, depth: 3,
        jumps: try engine.computePrimaryJumps(primaryPath: m1Path)
      ), rawBytes: Data([7]))
    XCTAssertEqual(try engine.activeEpochs(), [e1, e2])
  }

  func testPersistentWalkStackResumesAcrossReopen() throws {
    let (_, engine, dir) = try makeEngine()
    defer { try? FileManager.default.removeItem(at: dir) }

    var walk = try engine.beginOrResumeWalk(rootPath: "c3", expectedHash: "h3")
    try engine.updateWalkFrame(
      walk, frame: V3WalkFrame(path: "c3", expectedHash: "h3", refPaths: [V3WalkRef(role: 1, path: "c2", hash: "h2")]))
    try engine.pushWalkFrame(&walk, path: "c2", expectedHash: "h2")
    XCTAssertEqual(walk.depth, 2)
    XCTAssertTrue(try engine.isVisiting(walk, path: "c3"))

    // Reopen SQLite database and verify walk stack survived intact
    let reopenedStore = try SQLiteStore(url: dir.appendingPathComponent("test.sqlite"))
    let reopenedEngine = V3IndexEngine(store: reopenedStore, connId: "conn-1")
    var resumed = try XCTUnwrap(reopenedEngine.currentWalk())
    XCTAssertEqual(resumed.id, walk.id)
    XCTAssertEqual(resumed.depth, 2)
    XCTAssertEqual(try reopenedEngine.topWalkFrame(resumed).path, "c2")
    try reopenedEngine.popWalkFrame(&resumed, path: "c2")
    XCTAssertEqual(try reopenedEngine.topWalkFrame(resumed).path, "c3")
    try reopenedEngine.popWalkFrame(&resumed, path: "c3")
    XCTAssertNil(try reopenedEngine.currentWalk())
  }
}
