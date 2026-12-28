use dormpanel_bridge::protocol::{normalize, reduce_task};
use serde_json::Value;
use std::path::PathBuf;

#[test]
fn matches_shared_agent_v1_stream_vector() {
    let manifest_dir = PathBuf::from(env!("CARGO_MANIFEST_DIR"));
    let vector_path = manifest_dir
        .parent()
        .unwrap()
        .join("test-vectors")
        .join("agent-v1")
        .join("stream.json");
    let raw = std::fs::read_to_string(&vector_path)
        .unwrap_or_else(|e| panic!("failed to read {}: {e}", vector_path.display()));
    let vector: Value = serde_json::from_str(&raw).unwrap();

    let input = &vector["input"];
    let expected_frame = &vector["frames"][0];
    let expected_event = &expected_frame["event"];
    let expected_task = &expected_frame["task"];

    let normalized = normalize(
        input,
        "fixture-host",
        "custom",
        "fixture",
        "live",
        "reported",
        false,
    )
    .expect("normalize failed");

    assert_eq!(normalized["eventId"], expected_event["eventId"]);
    assert_eq!(normalized["sessionKey"], expected_event["sessionKey"]);
    assert_eq!(normalized["taskId"], expected_event["taskId"]);
    assert_eq!(normalized["providerEventId"], expected_event["providerEventId"]);
    assert_eq!(normalized["type"], expected_event["type"]);
    assert_eq!(normalized["sourceOrder"], expected_event["sourceOrder"]);

    let reduced = reduce_task(None, &normalized, 1796083200000);
    assert_eq!(reduced["taskId"], expected_task["taskId"]);
    assert_eq!(reduced["state"], expected_task["state"]);
    assert_eq!(reduced["observation"], expected_task["observation"]);
    assert_eq!(reduced["fresh"], expected_task["fresh"]);
    assert_eq!(reduced["phase"], expected_task["phase"]);
    assert_eq!(reduced["taskTitle"], expected_task["taskTitle"]);
}
