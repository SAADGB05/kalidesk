//! JNI surface for `com.kalidesk.app.core.NativeCore`.
//!
//! Every exported function catches panics and reports failures through a
//! negative return value plus `nativeLastError()`.

use jni::objects::{JByteArray, JClass, JObject, JString, JValue};
use jni::sys::{jint, jlong};
use jni::JNIEnv;

use std::panic::{catch_unwind, AssertUnwindSafe};
use std::path::Path;
use std::sync::Mutex;

mod diag;
mod extract;
mod proot;
mod session;
#[cfg(test)]
mod tests;

static LAST_ERROR: Mutex<String> = Mutex::new(String::new());

fn set_error(msg: impl Into<String>) {
    if let Ok(mut g) = LAST_ERROR.lock() {
        *g = msg.into();
    }
}

fn clear_error() {
    if let Ok(mut g) = LAST_ERROR.lock() {
        g.clear();
    }
}

fn jstring_to_rust(env: &mut JNIEnv, s: &JString) -> Result<String, String> {
    env.get_string(s)
        .map(|v| v.to_string_lossy().into_owned())
        .map_err(|e| format!("jni get_string failed: {e}"))
}

fn finish(res: Result<(), String>) -> jint {
    match res {
        Ok(()) => {
            clear_error();
            0
        }
        Err(e) => {
            diag::log(format!("native error: {e}"));
            set_error(e);
            -1
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_kalidesk_app_core_NativeCore_nativeExtract<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    archive: JString<'local>,
    dest: JString<'local>,
    cb: JObject<'local>,
) -> jint {
    let out = catch_unwind(AssertUnwindSafe(|| -> Result<(), String> {
        let archive = jstring_to_rust(&mut env, &archive)?;
        let dest = jstring_to_rust(&mut env, &dest)?;
        diag::log(format!("extract: {archive} -> {dest}"));

        // The callback is only ever invoked synchronously on this thread, which
        // owns `env` for the whole call, so sharing the pointer into the closure
        // is sound.
        let env_ptr: *mut JNIEnv<'local> = &mut env;
        let progress = move |done: u64, total: u64| {
            let env = unsafe { &mut *env_ptr };
            let _ = env.call_method(
                &cb,
                "onProgress",
                "(JJ)V",
                &[JValue::Long(done as jlong), JValue::Long(total as jlong)],
            );
        };

        extract::extract_xz_tar(Path::new(&archive), Path::new(&dest), &progress)
    }));

    match out {
        Ok(r) => finish(r),
        Err(_) => {
            set_error("panic in nativeExtract");
            -2
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_kalidesk_app_core_NativeCore_nativeInstallProot<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    native_lib_dir: JString<'local>,
    files_dir: JString<'local>,
) -> jint {
    let out = catch_unwind(AssertUnwindSafe(|| -> Result<(), String> {
        let native_lib_dir = jstring_to_rust(&mut env, &native_lib_dir)?;
        let files_dir = jstring_to_rust(&mut env, &files_dir)?;
        diag::log(format!(
            "installProot: nativeLibDir={native_lib_dir} filesDir={files_dir}"
        ));
        let r = proot::install(Path::new(&native_lib_dir), Path::new(&files_dir));
        if r.is_ok() {
            diag::log("installProot: ok");
        }
        r
    }));
    match out {
        Ok(r) => finish(r),
        Err(_) => {
            set_error("panic in nativeInstallProot");
            -2
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_kalidesk_app_core_NativeCore_nativeStartSession<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    rootfs: JString<'local>,
    files_dir: JString<'local>,
    cols: jint,
    rows: jint,
) -> jlong {
    let out = catch_unwind(AssertUnwindSafe(|| -> Result<i64, String> {
        let rootfs = jstring_to_rust(&mut env, &rootfs)?;
        let files_dir = jstring_to_rust(&mut env, &files_dir)?;
        session::start(&rootfs, &files_dir, cols, rows)
    }));
    match out {
        Ok(Ok(handle)) => {
            clear_error();
            handle as jlong
        }
        Ok(Err(e)) => {
            set_error(e);
            -1
        }
        Err(_) => {
            set_error("panic in nativeStartSession");
            -2
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_kalidesk_app_core_NativeCore_nativeStartCommand<'local>(
    mut env: JNIEnv<'local>,
    _class: JClass<'local>,
    rootfs: JString<'local>,
    files_dir: JString<'local>,
    script: JString<'local>,
) -> jlong {
    let out = catch_unwind(AssertUnwindSafe(|| -> Result<i64, String> {
        let rootfs = jstring_to_rust(&mut env, &rootfs)?;
        let files_dir = jstring_to_rust(&mut env, &files_dir)?;
        let script = jstring_to_rust(&mut env, &script)?;
        session::start_command(&rootfs, &files_dir, 120, 40, &script)
    }));
    match out {
        Ok(Ok(handle)) => {
            clear_error();
            handle as jlong
        }
        Ok(Err(e)) => {
            set_error(e);
            -1
        }
        Err(_) => {
            set_error("panic in nativeStartCommand");
            -2
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_kalidesk_app_core_NativeCore_nativeRead<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    buf: JByteArray<'local>,
) -> jint {
    let out = catch_unwind(AssertUnwindSafe(|| -> Result<jint, String> {
        let len = env
            .get_array_length(&buf)
            .map_err(|e| format!("get_array_length: {e}"))?;
        if len <= 0 {
            return Err("empty buffer".into());
        }
        let mut tmp = vec![0i8; len as usize];
        let n = session::read(handle, &mut tmp)?;
        if n > 0 {
            env.set_byte_array_region(&buf, 0, &tmp[..n])
                .map_err(|e| format!("set_byte_array_region: {e}"))?;
        }
        Ok(n as jint)
    }));
    match out {
        Ok(Ok(n)) => n,
        Ok(Err(e)) => {
            set_error(e);
            -1
        }
        Err(_) => {
            set_error("panic in nativeRead");
            -2
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_kalidesk_app_core_NativeCore_nativeWrite<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    buf: JByteArray<'local>,
) -> jint {
    let out = catch_unwind(AssertUnwindSafe(|| -> Result<jint, String> {
        let len = env
            .get_array_length(&buf)
            .map_err(|e| format!("get_array_length: {e}"))?;
        if len <= 0 {
            return Ok(0);
        }
        let mut tmp = vec![0i8; len as usize];
        env.get_byte_array_region(&buf, 0, &mut tmp)
            .map_err(|e| format!("get_byte_array_region: {e}"))?;
        let bytes = unsafe { std::slice::from_raw_parts(tmp.as_ptr() as *const u8, tmp.len()) };
        let n = session::write(handle, bytes)?;
        Ok(n as jint)
    }));
    match out {
        Ok(Ok(n)) => n,
        Ok(Err(e)) => {
            set_error(e);
            -1
        }
        Err(_) => {
            set_error("panic in nativeWrite");
            -2
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_kalidesk_app_core_NativeCore_nativeResize<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
    cols: jint,
    rows: jint,
) -> jint {
    match session::resize(handle, cols, rows) {
        Ok(()) => {
            clear_error();
            0
        }
        Err(e) => {
            set_error(e);
            -1
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_kalidesk_app_core_NativeCore_nativeStop<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jint {
    match session::stop(handle) {
        Ok(()) => {
            clear_error();
            0
        }
        Err(e) => {
            set_error(e);
            -1
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_kalidesk_app_core_NativeCore_nativeSessionExit<'local>(
    _env: JNIEnv<'local>,
    _class: JClass<'local>,
    handle: jlong,
) -> jint {
    match session::exit_info(handle) {
        Ok(code) => code,
        Err(e) => {
            set_error(e);
            -3
        }
    }
}

#[no_mangle]
pub extern "system" fn Java_com_kalidesk_app_core_NativeCore_nativeDrainLog<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jni::sys::jstring {
    let text = diag::drain();
    match env.new_string(text) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

#[no_mangle]
pub extern "system" fn Java_com_kalidesk_app_core_NativeCore_nativeLastError<'local>(
    env: JNIEnv<'local>,
    _class: JClass<'local>,
) -> jni::sys::jstring {
    let msg = LAST_ERROR
        .lock()
        .map(|g| g.clone())
        .unwrap_or_else(|_| "unknown error".into());
    match env.new_string(msg) {
        Ok(s) => s.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}
