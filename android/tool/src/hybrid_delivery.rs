//! Opt-in delivery for single-window core APKs. The APK verifier regenerates
//! both files from the builder's input and the exact plan and provider receipt.
use crate::Result;
use exact_delivery::{Blob, DeliveryBootstrap};
use exact_module_schema::local::Release;
use sha2::{Digest, Sha256};
use std::{collections::BTreeMap, fs, path::Path};

pub(crate) const INVENTORY: &str = "assets/delivery-assets.json";
pub(crate) const EXPORTS: &[&str] = &[
    "open",
    "status",
    "asset",
    "catalogue",
    "reject",
    "lifecycle",
    "metadata",
    "blob",
    "activate",
    "close",
];

pub(crate) fn prepare(app: &Path, modules: Option<&[u8]>, local: bool) -> Result<Option<Vec<u8>>> {
    let path = app.join("delivery.json");
    let raw = match fs::read(&path) {
        Ok(raw) => raw,
        Err(e) if e.kind() == std::io::ErrorKind::NotFound => return Ok(None),
        Err(e) => return Err(format!("read {}: {e}", path.display())),
    };
    let (mut cfg, _) =
        DeliveryBootstrap::parse_and_validate(&raw).map_err(|e| format!("delivery.json: {e}"))?;
    if cfg.target != "android-arm64"
        || cfg.plan_format != exact_plan::FORMAT_VERSION
        || cfg.runtime_abi != 1
    {
        return Err(
            "delivery.json must match the Android arm64 plan format and runtime ABI".into(),
        );
    }
    if !local && !cfg.origin.starts_with("https://") {
        return Err(
            "Android delivery requires HTTPS outside local --allow-cleartext builds".into(),
        );
    }
    if !cfg.linked_capabilities.is_empty() {
        return Err("delivery.json cannot grant linked capabilities; these come from the compiled providers".into());
    }
    if let Some(receipt) = modules {
        let release: Release = serde_json::from_slice(receipt).map_err(|e| e.to_string())?;
        if !release.protocol_routes.is_empty() {
            return Err(
                "Android delivery requires a standalone host without protocol routes".into(),
            );
        }
        cfg.linked_capabilities
            .extend(release.delivery_capabilities());
    }
    let canonical = serde_json::to_vec(&cfg).map_err(|e| e.to_string())?;
    DeliveryBootstrap::parse_and_validate(&canonical)
        .map_err(|e| format!("generated delivery.json: {e}"))?;
    Ok(Some(canonical))
}

pub(crate) fn inventory(plan: &[u8], ibc: &[u8]) -> Result<Vec<u8>> {
    let mut receipt = BTreeMap::new();
    for (key, file) in [("app.plan", plan), ("app.ibc", ibc)] {
        if file.is_empty() {
            return Err(format!("missing delivery input {key}"));
        }
        receipt.insert(
            key,
            Blob {
                sha256: Sha256::digest(file).into(),
                bytes: file.len() as u64,
            },
        );
    }
    serde_json::to_vec(&receipt).map_err(|e| e.to_string())
}

pub fn stage_hybrid_delivery(app: &Path, assets: &Path, local: bool) -> Result<()> {
    let read = |name: &str| fs::read(assets.join(name)).map_err(|e| format!("read {name}: {e}"));
    let modules = if assets.join("ExactModules.json").is_file() {
        Some(read("ExactModules.json")?)
    } else {
        None
    };
    let bootstrap = prepare(app, modules.as_deref(), local)?.ok_or("missing delivery.json")?;
    let receipt = inventory(&read("app.plan")?, &read("app.ibc")?)?;
    for (name, bytes) in [
        ("delivery.json", bootstrap),
        ("delivery-assets.json", receipt),
    ] {
        fs::write(assets.join(name), bytes).map_err(|e| format!("write {name}: {e}"))?;
    }
    Ok(())
}
