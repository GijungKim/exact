include!("tool.rs");

#[cfg(test)]
include!("tool_tests.rs");

#[cfg(all(test, unix))]
mod hybrid_delivery_tests {
    use crate::delivery_fixture as fixture;
    use crate::hybrid_delivery::*;
    use serde_json::json;
    use std::fs;

    fn fixture() -> (tempfile::TempDir, serde_json::Value) {
        let root = fixture::signed_root(&fixture::key(), fixture::now() - 5);
        let app = fixture::app_with(&root);
        let raw = fs::read(app.path().join("delivery.json")).unwrap();
        let mut value: serde_json::Value = serde_json::from_slice(&raw).unwrap();
        value["plan_format"] = json!(exact_plan::FORMAT_VERSION);
        value["origin"] = json!("https://updates.example.org/stable/update.json");
        (app, value)
    }

    #[test]
    fn absent_and_invalid_never_silently_opt_in() {
        let temp = tempfile::tempdir().unwrap();
        assert_eq!(prepare(temp.path(), None, false).unwrap(), None);
        let path = temp.path().join("delivery.json");
        fs::write(&path, "{}").unwrap();
        assert!(prepare(temp.path(), None, false).is_err());
        let (app, mut value) = fixture();
        let path = app.path().join("delivery.json");
        fs::write(&path, value.to_string()).unwrap();
        assert!(prepare(app.path(), None, false).unwrap().is_some());
        value["origin"] = json!("http://127.0.0.1:8888/update.json");
        fs::write(&path, value.to_string()).unwrap();
        assert!(prepare(app.path(), None, false).is_err());
        assert!(prepare(app.path(), None, true).unwrap().is_some());
        value["linked_capabilities"] = json!(["forged"]);
        fs::write(&path, value.to_string()).unwrap();
        assert!(prepare(app.path(), None, true).is_err());
    }

    #[test]
    fn refuses_different_platform_or_abi() {
        let (app, value) = fixture();
        let path = app.path().join("delivery.json");
        for (name, wrong) in [
            ("plan_format", json!(0)),
            ("target", json!("ios-arm64")),
            ("runtime_abi", json!(2)),
        ] {
            let mut edited = value.clone();
            edited[name] = wrong;
            fs::write(&path, edited.to_string()).unwrap();
            assert!(prepare(app.path(), None, false).is_err());
        }
    }

    #[test]
    fn receipt_covers_both_files() {
        let first = inventory(b"plan", b"code").unwrap();
        assert_ne!(inventory(b"plan", b"v2").unwrap(), first);
        assert_ne!(inventory(b"v2", b"code").unwrap(), first);
        assert!(inventory(b"plan", b"").is_err());
        assert!(inventory(b"", b"code").is_err());
    }
}
