# Native dependencies: pins, bumps and the ggml backend contract

Two third-party projects are git submodules and real build inputs, and prebuilt binaries ship from
`workspace/src/main/jniLibs/`. A clone without `--recursive` cannot build (CMake and the Kotlin
compiler both read the submodules); in an existing clone run
`git submodule update --init --recursive`.

## What is pinned

The gitlinks in the tree are the only record of each pin:

```text
$ git ls-tree HEAD llama-cpp/native/llama.cpp material3/material-color-utilities
160000 commit 81bc6b83f827df746eb129235488d325c49cae52	llama-cpp/native/llama.cpp
160000 commit 6fd88eb3e95ba1d457842e2a2bf847d06b3a018a	material3/material-color-utilities
```

| Submodule | Upstream (`.gitmodules`) | Used by | Licence notice in the APK |
|---|---|---|---|
| `llama-cpp/native/llama.cpp` | https://github.com/ggml-org/llama.cpp | `llama-cpp/src/main/cpp/CMakeLists.txt` (`add_subdirectory`), linked into `libllamajni.so` | `assets/licenses/llama.cpp-MIT.txt`, copied from the submodule's `LICENSE` at build time |
| `material3/material-color-utilities` | https://github.com/material-foundation/material-color-utilities | `:material3` compiles its `kotlin/` sources (`kotlin.directories` in `material3/build.gradle.kts`) | `assets/licenses/material-color-utilities-Apache-2.0.txt`, the submodule's `LICENSE` (plus `NOTICE` if upstream adds one) |

llama.cpp's vendored nlohmann/json and cpp-httplib are compiled with its common library; their
notices are hand-written in `app/src/main/assets/licenses/` (`nlohmann-json-MIT.txt`,
`cpp-httplib-MIT.txt`) and still lack the copyright lines from the vendored headers.

The copy tasks (`generate<Variant>ThirdPartyNotice` in each module) fail the build if a submodule's
`LICENSE` is missing, so an APK cannot be built without the notice.

### Prebuilt binaries (not submodules)

- `libproot_exec.so` / `libproot_loader.so` (arm64-v8a, x86_64): PRoot, GPL-2.0-or-later, a
  Termux build carrying the version string `5.1.107.92`. Its notice,
  `app/src/main/assets/licenses/proot-GPL-2.0-or-later.txt`, records the SHA-256 of each binary
  and a written source offer. Replacing a binary means updating those hashes, and the exact
  corresponding source must stay obtainable for as long as the offer runs.
- `libaxonbridge.so` is built from this repository's own sources; see
  [termux-bridge.md](termux-bridge.md).

## Build configuration

`llama-cpp/build.gradle.kts` passes, after AGP's own arguments (so these win):

- `-DGGML_BACKEND_DL=ON -DGGML_CPU_ALL_VARIANTS=ON`: one CPU backend per instruction-set tier,
  chosen at run time (see below). The old fixed `GGML_CPU_ARM_ARCH` build crashed with SIGILL on
  cores without i8mm.
- `-DGGML_NATIVE=OFF`: never tune for the build machine.
- `-DCMAKE_BUILD_TYPE=RelWithDebInfo`: llama.cpp is optimised in every variant, debug included
  (AGP's default for debuggable variants is `Debug`, unoptimised). Release variants already used
  RelWithDebInfo. Each configure logs `C/C++: CMAKE_BUILD_TYPE=...`. To step through the JNI at
  `-O0` locally, drop the argument in a local change; do not commit that.

## The ggml backend-loading contract

With `GGML_BACKEND_DL` no compute backend is linked into the libraries
`System.loadLibrary("llamajni")` loads: the CPU backend ships as `libggml-cpu-<tier>.so` files,
and ggml registers the best one this device's cores support only when asked.
`llama_backend_init()` does not ask, and a model load with no backend registered fails. ggml's
default search path (the executable's directory and the working directory) is `/system/bin` and
`/` in an app, so the directory is passed in:

1. `LlamaCppJni.loadBackends(context.applicationInfo.nativeLibraryDir)` must succeed before any
   `nativeLoadModel`. `LlamaCppProvider` calls it, through `LlamaCppRuntime.loadBackends`, on
   every request before it loads or reuses a model; it is thread-safe and only the first
   successful call registers anything (`ggml_backend_load_all_from_path`, once, under a lock).
   It returns the registered names; the CPU backend is `"CPU"`.
2. Native libraries must be extracted at install time, or the directory is empty:
   `useLegacyPackaging = true` in `:app`, and in `:llama-cpp` for its own test APK.
3. A missing backend fails with its own message, not as "failed to load model: <path>":
   - `no ggml backend could be loaded from <dir>: ...` when no `libggml-cpu-*.so` in the directory
     loads (not packaged, not extracted, or no variant this CPU supports);
   - `no ggml backend is registered: call LlamaCppJni.loadBackends(...)` when a model load comes
     first.

`LlamaCppNativeSmokeTest` checks this on a device or emulator: `"CPU"` registers from the
instrumentation target's `nativeLibraryDir`, a second call returns the same list, and
`llama_print_system_info` then reports CPU feature flags.

## Bumping a submodule

Do it in a normal clone with network access, one submodule per commit, naming the old and new
commit in the message.

1. `git -C llama-cpp/native/llama.cpp fetch origin`, then `git -C llama-cpp/native/llama.cpp
   checkout <commit>` and `git add llama-cpp/native/llama.cpp` (same pattern for
   `material3/material-color-utilities`).
2. llama.cpp: check the JNI's API surface against the new headers before building.
   `llama_jni.cpp` calls the model, context, vocab, memory and batch API in `include/llama.h`; the
   chat, sampling and tokenize helpers in `common/` (`common_chat_*`, `common_sampler_*`,
   `common_tokenize`, `common_grammar`); the `gguf_*` reader; and `ggml_backend_load_all_from_path`,
   `ggml_backend_reg_count`, `ggml_backend_reg_get` and `ggml_backend_reg_name` from
   `ggml/include/ggml-backend.h`. `git -C llama-cpp/native/llama.cpp diff <old> <new> --
   include/llama.h ggml/include/ggml-backend.h common/chat.h common/sampling.h` shows what moved.
   Check that the CMake options and targets used here still exist: `GGML_BACKEND_DL`,
   `GGML_CPU_ALL_VARIANTS` and `GGML_NATIVE` (build.gradle.kts); `LLAMA_BUILD_TESTS`,
   `LLAMA_BUILD_EXAMPLES`, `LLAMA_BUILD_SERVER`, `LLAMA_BUILD_TOOLS`, `LLAMA_CURL`,
   `LLAMA_BUILD_COMMON`, `GGML_OPENMP`, `GGML_LLAMAFILE` and `GGML_OPENCL` (CMakeLists.txt); and
   the `llama` and `llama-common` targets the JNI links.
3. Build both ABIs: `./gradlew :llama-cpp:assembleDebug :app:assembleFullDebug`.
4. On an emulator or device: `./gradlew :llama-cpp:connectedDebugAndroidTest`. With a small GGUF
   pushed to `/data/local/tmp/llamacpp-test.gguf` the model-load, template and generate tests run
   too (they skip without it); note that `LlamaCppModelLoadTest` asserts the Qwen3 0.6B Q4_0
   fixture's exact metadata.
5. App smoke for llama.cpp: install `:app:installFullDebug`, add a small model under Settings →
   Providers → Local · llama.cpp, and have one chat turn stream a reply.
6. Licences: the copied `LICENSE` follows the pin automatically. If llama.cpp vendors a different
   set of libraries, update the hand-written notices in `app/src/main/assets/licenses/`.
7. Material Color Utilities: `./gradlew :material3:compileDebugKotlin :app:assembleFullDebug`.
   Its API (`dynamiccolor`, `hct`, `palettes`) is used by
   `material3/src/main/java/me/rerere/material3/DynamicSchemeExt.kt` and
   `app/src/main/java/me/rerere/rikkahub/ui/theme/CustomTheme.kt`.
