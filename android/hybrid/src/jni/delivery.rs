//! The single-window hybrid host owns one pinned HostSession. Kotlin confines
//! the handle to its serial delivery worker, which also closes it exactly once.
//! No trust or activation policy lives in JNI.
use super::{
    new_byte_array, read_byte_array, throw_refusal, JBoolean, JByteArray, JClass, JInt, JLong,
    JNIEnv,
};
use exact_delivery::{decode_hex, host::HostSession, ActiveRelease, PriorTermination, ReleaseId};
use std::{
    path::PathBuf,
    time::{SystemTime, UNIX_EPOCH},
};

type Result<T> = std::result::Result<T, String>;

unsafe fn read(env: JNIEnv, bytes: JByteArray) -> Result<Vec<u8>> {
    read_byte_array(env, bytes).ok_or_else(|| "missing Android delivery input".into())
}

unsafe fn run<T: Default>(
    env: JNIEnv,
    handle: JLong,
    operation: impl FnOnce(&mut HostSession) -> Result<T>,
) -> T {
    let result = (handle as *mut HostSession)
        .as_mut()
        .ok_or_else(|| "closed Android delivery host".to_string())
        .and_then(operation);
    match result {
        Ok(value) => value,
        Err(error) => {
            throw_refusal(env, &error);
            T::default()
        }
    }
}

fn unix_now() -> Option<u64> {
    Some(SystemTime::now().duration_since(UNIX_EPOCH).ok()?.as_secs())
}

unsafe fn release(env: JNIEnv, id: JByteArray) -> Result<ReleaseId> {
    serde_json::from_slice(&read(env, id)?).map_err(|error| error.to_string())
}

#[no_mangle]
pub unsafe extern "C" fn Java_exact_android_UpdateNative_open(
    env: JNIEnv,
    _class: JClass,
    bootstrap: JByteArray,
    path: JByteArray,
    assets: JByteArray,
) -> JLong {
    let open = || -> Result<HostSession> {
        let dir = PathBuf::from(String::from_utf8(read(env, path)?).map_err(|e| e.to_string())?);
        if !dir.is_absolute() {
            return Err("expected a private app directory".into());
        }
        HostSession::launch_bootstrap_assets_json(
            &read(env, bootstrap)?,
            dir.join("store"),
            dir.join("embedded"),
            &read(env, assets)?,
            PriorTermination::Unknown,
        )
        .map_err(|e| e.to_string())
    };
    match open() {
        Ok(host) => Box::into_raw(Box::new(host)) as JLong,
        Err(error) => {
            throw_refusal(env, &error);
            0
        }
    }
}

#[no_mangle]
pub unsafe extern "C" fn Java_exact_android_UpdateNative_status(
    env: JNIEnv,
    _class: JClass,
    handle: JLong,
) -> JBoolean {
    run(env, handle, |host| {
        Ok(u8::from(matches!(
            host.active_release(),
            ActiveRelease::Staged(_)
        )))
    })
}

#[no_mangle]
pub unsafe extern "C" fn Java_exact_android_UpdateNative_asset(
    env: JNIEnv,
    _class: JClass,
    handle: JLong,
    plan: JBoolean,
) -> JByteArray {
    run(env, handle, |host| {
        let bytes = host
            .open_asset(if plan != 0 { "app.plan" } else { "app.ibc" })
            .map_err(|e| e.to_string())?;
        Ok(new_byte_array(env, &bytes))
    })
}

// Site numbers are local to a compiled plan. Never pair a staged plan with
// vectors.bin baked for another generation. Font caches are application-wide.
#[no_mangle]
pub unsafe extern "C" fn Java_exact_android_UpdateNative_catalogue(
    env: JNIEnv,
    _class: JClass,
    handle: JLong,
    fonts: JByteArray,
    has_vectors: JBoolean,
) -> JByteArray {
    run(env, handle, |host| {
        let bytes = host.open_asset("app.plan").map_err(|e| e.to_string())?;
        let plan = exact_plan::Plan::decode(&bytes).map_err(|e| e.to_string())?;
        let expected = exact_core_link::serialize_custom_font_stacks(&plan).unwrap_or_default();
        if expected != read(env, fonts)? {
            return Err("update requires a different native font registry".into());
        }
        if exact_core_link::plan_uses_vectors(&plan) && has_vectors == 0 {
            return Err("update requires an unlinked vector renderer".into());
        }
        let data = exact_vector::bake_android(&plan)?;
        Ok(new_byte_array(env, &data))
    })
}

#[no_mangle]
pub unsafe extern "C" fn Java_exact_android_UpdateNative_reject(
    env: JNIEnv,
    _class: JClass,
    handle: JLong,
) {
    run(env, handle, |host| {
        host.reject_launch().map(drop).map_err(|e| e.to_string())
    });
}

#[no_mangle]
pub unsafe extern "C" fn Java_exact_android_UpdateNative_lifecycle(
    env: JNIEnv,
    _class: JClass,
    handle: JLong,
    event: JInt,
    now: JLong,
) {
    run(env, handle, |host| {
        let ms = u64::try_from(now).map_err(|e| e.to_string())?;
        match event {
            1 => host.mark_first_pixel(ms),
            2 => host.mark_healthy(ms),
            3 => host.suspend(),
            4 => host.resume(),
            5 => host.mark_clean_exit(),
            6 => host.mark_abnormal_exit(ms),
            _ => return Err("invalid delivery lifecycle event".into()),
        }
        .map_err(|e| e.to_string())
    });
}

#[no_mangle]
pub unsafe extern "C" fn Java_exact_android_UpdateNative_metadata(
    env: JNIEnv,
    _class: JClass,
    handle: JLong,
    metadata: JByteArray,
) -> JByteArray {
    run(env, handle, |host| {
        let reply = host
            .stage_metadata_reply_json(
                &read(env, metadata)?,
                unix_now().ok_or("missing host clock")?,
            )
            .map_err(|e| e.to_string())?;
        Ok(new_byte_array(env, reply.as_bytes()))
    })
}

#[no_mangle]
pub unsafe extern "C" fn Java_exact_android_UpdateNative_blob(
    env: JNIEnv,
    _class: JClass,
    handle: JLong,
    id: JByteArray,
    digest: JByteArray,
    bytes: JByteArray,
) {
    run(env, handle, |host| {
        let digest = String::from_utf8(read(env, digest)?).map_err(|e| e.to_string())?;
        let digest = decode_hex(&digest).ok_or("invalid SHA-256 digest")?;
        let data = read(env, bytes)?;
        host.stage_blob_reader(release(env, id)?, digest, data.as_slice())
            .map_err(|e| e.to_string())
    });
}

#[no_mangle]
pub unsafe extern "C" fn Java_exact_android_UpdateNative_activate(
    env: JNIEnv,
    _class: JClass,
    handle: JLong,
    id: JByteArray,
) {
    run(env, handle, |host| {
        host.activate(release(env, id)?, unix_now)
            .map_err(|e| e.to_string())
    });
}

#[no_mangle]
pub unsafe extern "C" fn Java_exact_android_UpdateNative_close(
    _env: JNIEnv,
    _class: JClass,
    handle: JLong,
) {
    if handle != 0 {
        drop(Box::from_raw(handle as *mut HostSession));
    }
}
