//! Stage 2 of dictation: correct the already transcribed text with a local
//! llama.cpp model, inside its own `libllmclean.so`.
//!
//! One inference at a time per process (global mutex), one model + context per
//! call (never reused between dictations), and `""` on every failure — this
//! entry point must never abort the process nor throw into Java.

use std::ffi::{c_char, c_void, CString};
use std::sync::{Mutex, MutexGuard, Once};
use std::time::Instant;

use jni::objects::{JClass, JString};
use jni::sys::jstring;
use jni::JNIEnv;

/// Fallback system prompt, used when Java passes none (the app composes the
/// real one from its base meta-prompt plus the active mode's instruction).
const SYSTEM_PROMPT: &str = "Eres un corrector de transcripciones de voz. Recibirás texto en español o inglés. Devuelve ÚNICAMENTE el texto corregido: sin saludos, sin explicaciones, sin comillas envolventes, sin bloques de razonamiento tipo think. Tareas: (1) elimina muletillas y dudas habladas en ambos idiomas (español: este, eh, o sea, pues, bueno; inglés: um, uh, like) y las repeticiones accidentales de palabras; (2) corrige mayúsculas y signos de puntuación. NO traduzcas, NO resumas, NO cambies el vocabulario ni el tono del usuario. Si no puedes corregir, devuelve el texto tal cual.";

/// Context size in tokens, per the fixed contract.
const N_CTX: i32 = 512;
/// Logical batch size.
const N_BATCH: i32 = 512;
/// Hard cap on generated tokens.
const MAX_PREDICT: i32 = 512;

mod ffi {
    use super::*;

    extern "C" {
        pub fn lc_backend_init();
        pub fn lc_open(path: *const c_char, n_ctx: i32, n_batch: i32, n_threads: i32) -> *mut c_void;
        pub fn lc_close(session: *mut c_void);
        pub fn lc_format_prompt(
            session: *mut c_void,
            system_prompt: *const c_char,
            user_text: *const c_char,
            buf: *mut c_char,
            cap: i32,
        ) -> i32;
        pub fn lc_count_tokens(session: *mut c_void, text: *const c_char, len: i32) -> i32;
        pub fn lc_run(
            session: *mut c_void,
            prompt: *const c_char,
            n_predict: i32,
            out: *mut c_char,
            cap: i32,
        ) -> i32;
    }
}

#[cfg(target_os = "android")]
mod log {
    use std::ffi::{c_char, c_int, CString};

    const ANDROID_LOG_INFO: c_int = 4;
    const TAG: &str = "LLMCLEAN";

    extern "C" {
        fn __android_log_print(prio: c_int, tag: *const c_char, fmt: *const c_char, ...) -> c_int;
    }

    /// Evidence trail for the release: every stage logs, and every stage that
    /// opened a model logs its own free.
    pub fn info(msg: &str) {
        let (Ok(msg), Ok(tag)) = (CString::new(msg), CString::new(TAG)) else {
            return;
        };
        unsafe {
            __android_log_print(ANDROID_LOG_INFO, tag.as_ptr(), c"%s".as_ptr(), msg.as_ptr());
        }
    }
}

#[cfg(not(target_os = "android"))]
mod log {
    pub fn info(msg: &str) {
        eprintln!("LLMCLEAN {msg}");
    }
}

/// Serialises the whole stage-2 call: one inference in flight per process.
static BUSY: Mutex<()> = Mutex::new(());
/// `llama_backend_init()` must run exactly once per process.
static BACKEND: Once = Once::new();

/// Owning wrapper: closes the llama.cpp session and logs the free on every exit
/// path, success, failure and panic alike. A Java-side timeout only cancels the
/// Future: JNI inference keeps running, so this is where the text model is
/// actually released (no second session is opened meanwhile; WORKER serialises).
struct Session(*mut c_void);

impl Drop for Session {
    fn drop(&mut self) {
        unsafe { ffi::lc_close(self.0) };
        log::info("ctx+model freed");
    }
}

/// Opens a session, or returns `None` (already logged) without leaking anything.
fn open_session(model_path: &str, n_threads: i32) -> Option<Session> {
    let path = CString::new(model_path).ok()?;
    let session = unsafe { ffi::lc_open(path.as_ptr(), N_CTX, N_BATCH, n_threads) };
    if session.is_null() {
        log::info("model load failed");
        return None;
    }
    Some(Session(session))
}

/// Cheap GGUF guard: a wrong file would otherwise be mmapped and rejected deep
/// inside the loader, which is far more expensive than four bytes.
fn is_gguf(path: &str) -> bool {
    use std::io::Read;
    let mut magic = [0u8; 4];
    std::fs::File::open(path)
        .and_then(|mut f| f.read_exact(&mut magic))
        .is_ok_and(|_| &magic == b"GGUF")
}

/// llama.cpp cannot detect the host CPU when cross-compiling, so thread count
/// is explicit: one core left for the UI, between 2 and 4 workers.
fn worker_threads() -> i32 {
    let cores = std::thread::available_parallelism()
        .map(|n| n.get() as i32)
        .unwrap_or(2);
    (cores - 1).clamp(2, 4)
}

/// Formats the prompt, shrinking the *user* text (never the system prompt) until
/// it fits `budget` tokens, which leaves room for the answer. Returns `None`
/// when not even an empty user fits.
fn build_prompt(
    session: &Session,
    system_prompt: &str,
    user: &str,
    budget: i32,
) -> Option<(String, i32)> {
    let system = CString::new(system_prompt).ok()?;
    let mut text = user.to_string();

    loop {
        let user_c = CString::new(text.as_str()).ok()?;
        let len = unsafe {
            ffi::lc_format_prompt(
                session.0,
                system.as_ptr(),
                user_c.as_ptr(),
                std::ptr::null_mut(),
                0,
            )
        };
        if len <= 0 {
            return None;
        }
        let mut buf = vec![0u8; len as usize + 1];
        let written = unsafe {
            ffi::lc_format_prompt(
                session.0,
                system.as_ptr(),
                user_c.as_ptr(),
                buf.as_mut_ptr() as *mut c_char,
                buf.len() as i32,
            )
        };
        if written <= 0 {
            return None;
        }
        let prompt = String::from_utf8_lossy(&buf[..written as usize]).into_owned();
        let tokens = unsafe {
            ffi::lc_count_tokens(session.0, buf.as_ptr() as *const c_char, written)
        };
        if tokens <= 0 {
            return None;
        }
        if tokens <= budget {
            return Some((prompt, tokens));
        }
        // Over budget: drop the tail of the user text and retry.
        let keep = text.chars().count() * 3 / 4;
        if keep == 0 {
            return None;
        }
        text = text.chars().take(keep).collect();
    }
}

fn clean_with(raw: &str, model_path: &str, system_prompt: &str) -> String {
    if raw.trim().is_empty() || model_path.is_empty() || !is_gguf(model_path) {
        log::info("skipped: no text or no GGUF model at the given path");
        return String::new();
    }

    BACKEND.call_once(|| unsafe { ffi::lc_backend_init() });

    let Some(session) = open_session(model_path, worker_threads()) else {
        return String::new();
    };
    log::info("model loaded");

    let n_predict = (raw.chars().count() as i32 * 2).min(MAX_PREDICT).max(1);
    // Half the context at most goes to the answer, so the prompt cannot eat it.
    let budget = N_CTX - n_predict.min(N_CTX / 2);

    // The prompt is Java's to compose: only the empty/null case falls back.
    let system_prompt = if system_prompt.is_empty() {
        SYSTEM_PROMPT
    } else {
        system_prompt
    };
    let Some((prompt, tokens)) = build_prompt(&session, system_prompt, raw.trim(), budget) else {
        return String::new();
    };
    log::info(&format!("prompt tokens {tokens}"));

    let Some(prompt) = CString::new(prompt).ok() else {
        return String::new();
    };
    let mut out = vec![0u8; 8192];
    let written = unsafe {
        ffi::lc_run(
            session.0,
            prompt.as_ptr(),
            n_predict,
            out.as_mut_ptr() as *mut c_char,
            out.len() as i32,
        )
    };
    if written <= 0 {
        log::info("decode produced no output");
        return String::new();
    }
    log::info("decode ok");
    String::from_utf8_lossy(&out[..written as usize]).into_owned()
}

/// Entry point used by the JNI wrapper: never panics, never blocks on a second
/// caller (the mutex serialises them), always returns owned text.
fn clean(raw: &str, model_path: &str, system_prompt: &str) -> String {
    let _guard: MutexGuard<()> = BUSY.lock().unwrap_or_else(|e| e.into_inner());
    log::info("stage2 begin");
    let started = Instant::now();
    let result = std::panic::catch_unwind(std::panic::AssertUnwindSafe(|| {
        clean_with(raw, model_path, system_prompt)
    }))
    .unwrap_or_default();
    log::info(&format!(
        "stage2 end: {} chars out, {} ms",
        result.chars().count(),
        started.elapsed().as_millis()
    ));
    result
}

#[no_mangle]
pub unsafe extern "system" fn Java_dev_notune_transcribe_cleanup_CleanupNative_nativeClean(
    mut env: JNIEnv,
    _class: JClass,
    text: JString,
    model_path: JString,
    system_prompt: JString,
) -> jstring {
    let text: String = env.get_string(&text).map(Into::into).unwrap_or_default();
    let model_path: String = env
        .get_string(&model_path)
        .map(Into::into)
        .unwrap_or_default();
    // A null jstring fails here and becomes "", which means "use the fallback".
    let system_prompt: String = env
        .get_string(&system_prompt)
        .map(Into::into)
        .unwrap_or_default();
    match env.new_string(clean(&text, &model_path, &system_prompt)) {
        Ok(out) => out.into_raw(),
        Err(_) => std::ptr::null_mut(),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn missing_or_invalid_model_is_empty() {
        assert_eq!(
            clean("hola, este, eh, qué tal", "/nonexistent/model.gguf", ""),
            ""
        );
        let not_gguf = std::env::temp_dir().join("llmclean-not-a-model.gguf");
        std::fs::write(&not_gguf, b"NOTAGGUFFILE").unwrap();
        assert_eq!(clean("hola", not_gguf.to_str().unwrap(), "sys"), "");
        std::fs::remove_file(not_gguf).ok();
    }

    #[test]
    fn no_text_is_empty() {
        assert_eq!(clean("   ", "/whatever.gguf", ""), "");
    }

    #[test]
    fn threads_are_bounded() {
        assert!((2..=4).contains(&worker_threads()));
    }

    /// Opt-in end-to-end run against a real GGUF (`LLMCLEAN_TEST_MODEL`), so the
    /// normal test run stays hermetic and fast.
    #[test]
    fn real_model_generates() {
        let Ok(model) = std::env::var("LLMCLEAN_TEST_MODEL") else {
            return;
        };
        let out = clean(
            "este, eh, the cat, the cat sat on, um, the mat",
            &model,
            "",
        );
        println!("LLMCLEAN test output: {out:?}");
        assert!(!out.is_empty(), "expected generated text");
    }
}
