//! Build: llama.cpp + ggml as static libraries, compiled into `libllmclean.so`.
//!
//! llama.cpp is vendored under `third_party/llama.cpp` and built with its own
//! CMake project (that is the only supported way to build it). Every opt-in
//! backend is disabled, the C/C++ symbols are hidden, and the resulting
//! archives are linked into this crate's cdylib plus a small C shim that owns
//! all `llama.h` struct handling (`src/shim.c`).

use std::env;
use std::path::{Path, PathBuf};
use std::process::Command;

fn main() {
    println!("cargo:rerun-if-changed=build.rs");
    println!("cargo:rerun-if-changed=src/shim.c");
    println!("cargo:rerun-if-changed=src/lib.rs");
    println!("cargo:rerun-if-changed=third_party/llama.cpp/CMakeLists.txt");

    let out = PathBuf::from(env::var("OUT_DIR").unwrap());
    let manifest = PathBuf::from(env::var("CARGO_MANIFEST_DIR").unwrap());
    let target = env::var("TARGET").unwrap();
    let android = target.contains("android");

    let build = out.join("llama-build");
    let mut cmake = Command::new("cmake");
    cmake
        .arg("-S")
        .arg(manifest.join("third_party/llama.cpp"))
        .arg("-B")
        .arg(&build)
        .arg("-G")
        .arg("Ninja")
        .arg("-DCMAKE_BUILD_TYPE=Release")
        .arg("-DBUILD_SHARED_LIBS=OFF")
        .arg("-DGGML_OPENMP=OFF")
        .arg("-DGGML_VULKAN=OFF")
        .arg("-DGGML_CUDA=OFF")
        .arg("-DGGML_BACKEND_DL=OFF")
        .arg("-DGGML_NATIVE=OFF")
        .arg("-DLLAMA_CURL=OFF")
        .arg("-DLLAMA_BUILD_TESTS=OFF")
        .arg("-DLLAMA_BUILD_EXAMPLES=OFF")
        .arg("-DLLAMA_BUILD_SERVER=OFF")
        .arg("-DLLAMA_BUILD_TOOLS=OFF")
        .arg("-DLLAMA_BUILD_COMMON=OFF")
        .arg("-DLLAMA_BUILD_APP=OFF")
        .arg("-DLLAMA_BUILD_MTMD=OFF")
        .arg("-DCMAKE_C_FLAGS=-fvisibility=hidden")
        .arg("-DCMAKE_CXX_FLAGS=-fvisibility=hidden -fvisibility-inlines-hidden");

    if android {
        let ndk = ["ANDROID_NDK_HOME", "ANDROID_NDK_ROOT", "ANDROID_NDK"]
            .iter()
            .find_map(|k| env::var(k).ok())
            .expect("NDK path not set (ANDROID_NDK_HOME)");
        let abi = if target.starts_with("aarch64") {
            "arm64-v8a"
        } else if target.starts_with("x86_64") {
            "x86_64"
        } else {
            panic!("unsupported Android target {target}");
        };
        cmake
            .arg(format!("-DCMAKE_TOOLCHAIN_FILE={ndk}/build/cmake/android.toolchain.cmake"))
            .arg(format!("-DANDROID_ABI={abi}"))
            .arg("-DANDROID_PLATFORM=android-26");
        if abi == "arm64-v8a" {
            // Same kernels the speech engine uses; baseline armv8-a would be
            // several times slower for the quantized matmuls.
            cmake.arg("-DGGML_CPU_ARM_ARCH=armv8.2-a+dotprod+fp16");
        }
    }

    run(&mut cmake);
    run(Command::new("cmake")
        .arg("--build")
        .arg(&build)
        .arg("--target")
        .arg("llama")
        .arg("-j")
        .arg(env::var("NUM_JOBS").unwrap_or_else(|_| "4".into())));

    // llama -> ggml (dispatcher) -> ggml-cpu (backend) -> ggml-base, listed
    // twice because static archives resolve symbols in one pass.
    for lib in ["llama", "ggml", "ggml-cpu", "ggml-base"] {
        match find_archive(&build, lib) {
            Some(dir) => println!("cargo:rustc-link-search=native={}", dir.display()),
            None => panic!("lib{lib}.a not produced by the llama.cpp build"),
        }
    }
    for _ in 0..2 {
        for lib in ["llama", "ggml", "ggml-cpu", "ggml-base"] {
            println!("cargo:rustc-link-lib=static={lib}");
        }
    }

    if android {
        println!("cargo:rustc-link-lib=dylib=c++_shared");
        println!("cargo:rustc-link-lib=dylib=log");
        println!("cargo:rustc-link-lib=dylib=android");
    } else {
        println!("cargo:rustc-link-lib=dylib=stdc++");
        println!("cargo:rustc-link-lib=dylib=pthread");
    }
    // Only our JNI entry point survives in the dynamic symbol table.
    println!("cargo:rustc-link-arg=-Wl,--exclude-libs,ALL");

    // C shim: keeps every llama.h struct layout on the C side.
    cc::Build::new()
        .file("src/shim.c")
        .include(manifest.join("third_party/llama.cpp/include"))
        .include(manifest.join("third_party/llama.cpp/ggml/include"))
        .flag_if_supported("-fvisibility=hidden")
        .warnings(false)
        .compile("llmclean_shim");
}

fn find_archive(root: &Path, name: &str) -> Option<PathBuf> {
    let file = format!("lib{name}.a");
    let mut stack = vec![root.to_path_buf()];
    while let Some(dir) = stack.pop() {
        let entries = std::fs::read_dir(&dir).ok()?;
        for entry in entries.flatten() {
            let path = entry.path();
            if path.is_dir() {
                stack.push(path);
            } else if path.file_name().is_some_and(|f| f == file.as_str()) {
                return path.parent().map(Path::to_path_buf);
            }
        }
    }
    None
}

fn run(cmd: &mut Command) {
    let status = cmd
        .status()
        .unwrap_or_else(|e| panic!("failed to run {cmd:?}: {e}"));
    assert!(status.success(), "{cmd:?} failed: {status}");
}
