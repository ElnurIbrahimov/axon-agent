# Termux fast bridge (axon-bridge)

Settings → Termux → **Fast bridge (experimental)**, off by default. When on, Termux commands go to
a small helper inside Termux instead of one RUN_COMMAND intent each:

- each call takes about 10–50 ms instead of a few hundred;
- output is streamed;
- there is no 100K cap.

RUN_COMMAND stays the fallback for every call.

## Pieces

- `tools/axon-bridge/axon_bridge.c` is a C99 program with no dependencies.
  `tools/build-axon-bridge.sh` builds it with the NDK as a static binary for arm64-v8a and
  x86_64 into `workspace/src/main/jniLibs/<abi>/libaxonbridge.so`. The APK extracts it to the
  native library folder, which is where Axon reads the bytes.
- **Shared test vectors.** `vectors.inc` holds the SHA-256, RFC 4231 HMAC and frame vectors. Two
  things check them: the helper's `--self-test` and `TermuxBridgeFramesTest`.
- **Binaries match their sources.** `SOURCES.sha256` records the hash of the sources the binaries
  were built from, with CR line endings removed. The same test fails until the build script is
  re-run after a source change.
- `TermuxBridgeFrames` is the codec and the proofs. `TermuxBridgeClient` is one connection, with
  calls told apart by frame id. `TermuxBridge` starts the helper and routes calls:
  `runCommandCapture` asks it first, unless the caller passes `viaBridge = false`.

## Start

`TermuxBridge.connected` works in this order:

1. Ask Termux, over RUN_COMMAND, for the SHA-256 of `~/.axon/bin/axon-bridge`.
2. If it differs from the packaged binary, write the binary with the checked chunked writer, then
   `chmod 700` it.
3. Make a random port (20000–59999) and a 32-byte token. Start the helper as a Termux background
   task with `"PORT TOKENHEX\n"` on `RUN_COMMAND_STDIN`. The token is never in argv or on disk,
   and is made fresh for each Axon process.
4. Connect for up to 4 s.

A failed start is retried after a minute, and calls use RUN_COMMAND in the meantime. When the
setting is turned off, the connection is dropped and the helper exits after 30 idle minutes.

A new helper stops the one before it through `~/.axon/bridge.pid`, after checking that pid's
cmdline. The old helper's runs keep going.

## Wire and trust

A frame is `u32 length | u8 type | u32 id | payload`, big-endian.

- **HELLO.** The helper sends its protocol version, a nonce, and `axon-bridge 1 <sha256 of
  /proc/self/exe>`.
- **AUTH.** The client sends its nonce and `HMAC(token, "AXB1C" | helper nonce | client nonce)`.
  A wrong proof closes the socket. Only one unauthenticated connection is held at a time, for at
  most 5 s.
- **AUTH_OK.** The helper answers with `HMAC(token, "AXB1S" | client nonce | helper nonce)`. The
  client checks it before sending anything else, so a squatter on the port never gets a command
  (`TermuxBridgeClientTest`).
- **Address.** The helper listens on 127.0.0.1 only, and only one authenticated client is kept.

## Runs

- **EXEC** carries `[run_id, workdir, on_done, flags, argv…]`.
- **The helper** forks, calls `setsid`, sets stdin to `/dev/null`, and sends stdout and stderr to
  `~/.axon/runs/<run>/{out,err}`. It writes `pgid` and `start`. This is the Step 2 layout, so the
  reconciler, `exec_job_read` and `exec_job_stop` work the same on either path.
- **Axon** runs every command under `RUN_WRAP`, which also writes `exit` if the helper has died.
  If the helper that started the run is gone by its end (replaced after an Axon restart, or
  killed), `RUN_WRAP` also fires the run's `on_done` itself. The helper passes it in
  `AXON_ON_DONE`.
- **Working folder.** A named working folder must exist: otherwise the helper answers
  `workdir_missing` before forking, and the call fails with "working_dir does not exist". It
  never runs in `~` instead. Axon expands `~` and relative folders to Termux's home on both
  paths.
- **Refused before starting.** If the helper refuses a run before starting it (`run_exists`,
  `too_many_runs`, cannot open files), nothing ran, so RUN_COMMAND takes the call. A request
  over 1 MiB is never sent over the bridge.
- **Streaming.** While attached, the helper sends OUT and ERR from those files, then EXIT.
- **Stop** sends TERM to the group, waits 2 s for the end, then sends KILL. If the bridge is gone
  by then, the RUN_COMMAND `killScript` is used.
- **Timeout.** An internal call is killed. A user's command is DETACHED: it keeps running as the
  job, and the reconciler settles its record from `exit`.
- **Detaching.** When a run is detached, or its client is lost, the helper writes `detached`. At
  the end it runs the run's `on_done` with `ec`.
- **Ephemeral runs.** Incognito chats and internal calls set flag `e`. The helper deletes the run
  folder once it has sent the end.
- **Lost connection.** If the connection drops after the command was sent, the call returns
  `bridge_lost` with the run id. A sent command is never re-run. The job record stays RUNNING:
  the run's end (or the reconciler) settles it. Only that connection is dropped; a newer one
  made meanwhile is kept.
- **Model view.** The model gets the start and end of each stream within the same budgets as
  before (`HeadTail`), with the full sizes.
- **Live output.** While a foreground `termux_run_command` runs, its card shows the last 4,000
  characters of output, refreshed at most every 150 ms (`TermuxLive`, snapshot state keyed by
  the command text). A timeout hands what was printed so far to the model as `output_so_far`.
- **A left-running job's end.** The tool passes the job's finish broadcast as `on_done`. The
  helper runs it when a detached run ends.
- **Files.** With the bridge connected, file reads take 768 KiB pieces instead of 36 KB, and
  writes send 8 base64 pieces per call instead of 1. The same checksum checks apply.

## Tests on Windows

`WslBridge` runs the x86_64 helper in WSL; it is a static bionic binary, so it runs on plain
Linux. `TermuxBridgeClientTest` and `TermuxBridgeCaptureTest` use it. They skip where WSL is
missing.

## Phone checks before default-on

- `~/.axon/bin/axon-bridge --self-test` passes.
- `/proc/net/tcp` shows the port on 127.0.0.1 only.
- Ten `true` runs take tens of milliseconds each.
- Exiting Termux during `sleep 120` gives `bridge_lost` and the job reconciles.
- Record → transcribe still works.
