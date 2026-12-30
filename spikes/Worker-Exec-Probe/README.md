# Worker Exec Probe (ADFA-7281, spikes 1 to 5)

Throwaway plugin answering one question for AI-Agent-Local v2: **can a plugin start,
talk to and supervise a native executable it ships as `lib<name>.so`, from inside
Code on the Go's process?** If not, the worker-process design in ADFA-7281 needs
another way to start the worker.

It lives under `spikes/`, which `addons discover` does not search
(`tools/addons/src/addons/discover.py`), so it is never built by CI or published.

## What it ships

- `src/main/cpp/exec_probe.c`: a tiny PIE executable, compiled by the NDK's clang
  (the `buildExecProbe` task) to `lib/arm64-v8a/libcogo_exec_probe.so`.
- `ExecProbePlugin`: runs the checks below on activation and from the main menu
  item **Run worker exec probe (ADFA-7281)**.

The manifest declares `native.code` but deliberately **not** `system.commands`.

## Checks

| Check | What it proves for the worker design |
|---|---|
| exec `--identify` | the extracted `.so` can be executed (W^X, SELinux, mount flags) |
| same SELinux domain | the child gets no more and no less access than CoGo |
| `--env` | the socket name / build id can be passed in the environment |
| `--abort` → exit 134 | a `GGML_ASSERT`-style abort kills only the child |
| `--stdin-eof` | EOF on stdin works as the shutdown signal |
| `--socket` + `SO_PEERCRED` | abstract unix socket IPC works, and the peer uid authenticates the worker |
| build id matches `versionName` | the extracted binary is this build's, not a stale one |
| `Os.kill(pid, SIGKILL)` → 137 | the supervisor can hard-kill a wedged worker |
| spawn latency (10 runs) | cost of starting the worker, separate from loading a model |

## Running it

```sh
../../gradlew assemblePluginDebug        # -> build/plugin/worker-exec-probe-debug.cgp
adb push build/plugin/worker-exec-probe-debug.cgp /sdcard/Download/
```

Check the `.cgp` is about 17 MB before you install it. A repeat build once packaged only the changed files,
with no native libraries (112 kB). `../../gradlew :packageDebug --rerun assemblePluginDebug` rebuilds it whole.

Install it from the Plugin Manager, then either use the main menu item (the dialog
has a Copy button) or read logcat:

```sh
adb logcat -s CogoExecProbe
```

Also try it by hand from CoGo's terminal, which runs in the same app domain:

```sh
ls -l /data/data/org.appdevforall.codeonthego/app_plugin_native_libs/org.appdevforall.spikes.execprobe/
/data/data/org.appdevforall.codeonthego/app_plugin_native_libs/org.appdevforall.spikes.execprobe/libcogo_exec_probe.so --identify
```

Run it on the newest device you have (API 34–36) and the oldest one CoGo supports.

## Results

| Device | API | CoGo build | Result |
|---|---|---|---|
| Samsung Galaxy Z Fold5 (SM-F946U) | 37 | C-d-1020-1725 (debug, targetSdk 28) | **all checks pass**, on install, on Replace and after a cold restart |

Run on 2026-11-23. What it established for the worker design:

- **Exec works.** CoGo runs as `untrusted_app_27`. The extracted file is
  `-rwx--x--x` on an f2fs mount without `noexec`, and the child runs in the same SELinux
  domain and uid as the IDE. `start()` takes 4–5 ms; spawn, run and exit take about 8–13 ms
  (median of 10). Starting the worker costs nothing next to loading a model.
- **`system.commands` is not needed** to start a process: the probe declares only
  `native.code`. Whether to declare it for disclosure is still a policy decision.
- **An abort stays in the child.** The parent sees exit 134 and keeps running.
- **IPC:** abstract unix socket round trips work, and `LocalSocket.getPeerCredentials()`
  reports the child's pid and our uid. The worker can be authenticated by peer uid
  instead of a bearer token.
- **Shutdown:** EOF on stdin works as the clean shutdown signal.
- **Gotcha: `Process.destroyForcibly()` sends SIGTERM on Android (exit 143), not SIGKILL.**
  The supervisor must hard-kill with `Os.kill(pid, OsConstants.SIGKILL)`, using the pid the
  worker reports in its hello (exit 137). The ~100 ms measured for the kill is the polling
  of `waitFor(timeout)`, not the kill itself.
- **Plugin updates re-extract native libs.** Replacing v0.1.0 with v0.1.1 through the
  installer replaced the binary (md5 changed, and the probe reports the new build id).
  Reading `PluginLoader.extractNativeLibs`, which returns early if the folder exists,
  had suggested otherwise, so the replace path must clear the folder somewhere (not traced).
  A plugin updated some other way could still differ. Keep the build-id
  check in the real `hello` anyway: it's cheap.
- **No orphans** after a restart (`ps -A` shows no probe processes).
- CPU: `dotprod` and `i8mm` present, no SVE, 4 KB pages, which is useful for choosing
  llama.cpp CPU flags.

Not covered here: a long-running child surviving CoGo being force-stopped (an
ADFA-7281 acceptance criterion), and an older device.

## Spike 2: handing the model file to the worker

Question: AI-Agent-Local opens the model through SAF and loads `/proc/self/fd/N`
(ADFA-5253). Inside a child process that path names the child's own fd table, so
the worker needs the fd itself. Can it be passed, and can the worker load from it?

`FdProbe` opens each source read-only and sends the fd to `--recv-fd` over an
abstract unix socket with **SCM_RIGHTS** (`LocalSocket.setFileDescriptorsForSend`).
It **closes its own copy right after sending**. The child then:

1. `mmap`s the received fd, checks the GGUF header and touches every page, as
   llama.cpp's mmap loader does;
2. reopens it as `/proc/self/fd/N`, the path it would hand `llama_model_load_from_file`;
3. tries the parent's `/proc/<ppid>/fd/<n>`;
4. opens the plain `/storage/emulated/0/Download/<name>` path, for comparison.

Sources: two SAF documents picked with the menu item **Pick model for fd probe (SAF)**
(persistable read grant, as AI-Agent-Local takes), and every `*.gguf` in Download
opened by path. Test files: `stories260K.gguf` (a real 1.2 MB GGUF, 48 tensors, 19 KVs)
and `zz-synthetic-2g.gguf` (a GGUF header plus 2 GiB of zeros, made with `dd`).

### Results (Galaxy Z Fold5, API 37, CoGo C-d-1020-1725), all pass

| Source | URI / fd target | Received fd mmap | `/proc/self/fd/N` in child |
|---|---|---|---|
| SAF, ExternalStorageProvider | `content://com.android.externalstorage.documents/document/primary%3ADownload%2Fstories260K.gguf` → `/mnt/user/0/emulated/0/Download/…` | PASS, GGUF v3 parsed | PASS |
| SAF, DownloadsProvider | `content://com.android.providers.downloads.documents/document/raw%3A%2Fstorage%2F…zz-synthetic-2g.gguf` → `/mnt/user/0/emulated/0/Download/…` | PASS, 2 GiB paged | PASS |
| Path, `ParcelFileDescriptor.open` | `/storage/emulated/0/Download/…` (both files) | PASS | PASS |

- **SCM_RIGHTS works, and the child's copy is independent:** the plugin closed its fd
  before the child mapped anything.
- **`/proc/self/fd/N` reopens by path inside the worker**, for SAF fds from both
  providers. So the worker can keep llama.cpp's path-based loader: it receives the fd
  and passes `/proc/self/fd/<received>`, exactly what the plugin does in-process today.
- **The persisted SAF grants survive a cold restart:** on activation the saved URIs
  reopened and passed again.
- **Paging speed:** the 2 GiB file paged through in about 1.6 s cold (≈1.3 GB/s, first
  run by path) and 140–175 ms warm. The file is all zeros, so treat these as upper bounds,
  not model-load times.
- `/proc/<ppid>/fd/<n>` from the child: **inconclusive**. The plugin had already closed
  that fd, so the results (`ENOENT`, `ENXIO`, `EACCES` when the number was reused)
  say nothing about access. It isn't needed: the design passes the fd.
- The plain path also worked, because CoGo holds all-files access. That is not true for
  every source (removable storage, cloud providers), which is why the design passes fds.

### Side finding: plugin-api default methods (setup issue, not the spike)

Built against the current `libs/plugin-api.jar`, a plugin that leaves `UIExtension`
methods to the interface defaults threw `AbstractMethodError` for `getEditorTabs()` on
CoGo C-d-1020-1725. The editor then failed to inflate (a black screen), and CoGo's crash
guard counted a plugin crash. Overriding every `UIExtension` method fixed it. The phone's
build is older than the jar, so a plugin built against a newer jar can likely fail this
way on any older CoGo still inside its `min_ide_version` range. Not investigated further.

## Spike 3: what the worker costs

Question: compared with running llama.cpp in-process, as AI-Agent-Local does today, what does
the worker cost to start, to load a model, to generate, and to stream tokens back?

**Setup.** `bench_core.cpp` runs unchanged in both places: over JNI in the IDE process
(`libcogo_bench_jni.so`) and in the worker (`libcogo_bench_worker.so`, launched with the model fd
as in spike 2). Both link the **production llama.cpp libraries copied from AI-Agent-Local's AAR**
(`libllama.so`, `libggml*.so`, the CPU variants, `libomp.so`) and use the headers of the pinned
submodule commit `c9058a7`. Settings: Qwen2.5 0.5B Q4_K_M from Get-AI-Models' catalog (SHA-256
checked), `n_ctx` 1024, a 52-token prompt, 128 tokens greedy, 6 threads (AI-Agent-Local's
`min(8, cores - 2)`), flash attention AUTO. Modes:

- `worker+stream`: spawn the worker, send the model fd, stream every token back over the socket
- `worker`: the same, with no per-token traffic
- `in-process`: the same core over JNI, with one callback per token

The mode order rotates each round, because the phone heats up and throttles during a run.

### Results (Galaxy Z Fold5, API 37), final run: 5 rounds, start temps 66–90 °C

| Mode | Load | Gen tok/s, median (range) | First token, wall | Wall, median |
|---|---|---|---|---|
| worker+stream | 382 ms | 27.4 (18.9–31.9) | 1489 ms | 6365 ms |
| worker | 389 ms | 29.4 (23.4–33.8) | – | 6071 ms |
| in-process | 352 ms | **32.7** (28.5–36.1) | 1066 ms | 5097 ms |

Across all four runs (39 timed runs):

- **Output is identical.** Every run, worker and in-process, produced the same text
  (hash `8ed64ba59e09bf10`).
- **Model load is the same:** about 260–390 ms in both. `spawn → hello` adds 11–33 ms.
- **The model leaves the IDE's memory.** The worker peaked at 446 MB RSS, all outside the IDE.
  Generating in-process took the IDE from about 480 MB to **about 930 MB**. For an IDE that also
  runs Gradle and language servers, that is the strongest argument for the worker.
- **Streaming tokens back costs almost nothing.** Delivery latency, from the native timestamp to
  the plugin, has a median of 0.2–0.3 ms (p95 under 1 ms) for the worker, against 0.02 ms over
  JNI. At about 30 ms per token, that is under 1 % of the time per token.
- **But generation and prompt processing are about 10–15 % slower in the worker.**
  In the final, rotated run, in-process was fastest in 4 of 5 rounds. `worker` and
  `worker+stream` are equally slow, so it is not the IPC. Ruled out:
  - CPU variant: both load `libggml-cpu-android_armv8.6_1.so` and the same `libomp.so`.
  - cgroups: the worker sits in the same `top-app` cpu/cpuset/cpuacct groups and the same v2
    node (`/apps/uid_<uid>/pid_<ide pid>`) as the IDE.
  - Scheduling: policy 0, prio 120 (nice 0) and uclamp 0/1024 for both sides' llama threads.
  - Affinity: masks lose one core while llama runs (`0-4,6-7`, `0-5,7`, …, a different core
    each time) **in both processes**. libomp narrows the calling thread too: the plugin's own
    thread went from `0-7` to `0-5,7` after an in-process run. A worker that resets its mask
    to every CPU is narrowed again. A red herring, not the cause.
  - Inherited OpenMP environment: the worker inherits `KMP_BLOCKTIME=200` and libomp's
    registration variable from the IDE. That is harmless, and the in-process path has the same.

  Still open: why the same threads run slower in a child process. A Perfetto or simpleperf
  trace of core residency and frequency for both paths would answer it. Possibly vendor
  per-app performance boosts that cover the app's own pid but not its children.
- **Thermal noise is large.** The same mode ranged 19–37 tok/s depending on temperature. Single
  runs are meaningless on this phone, so compare medians of rotated rounds.

### What it means for the design

- Keep the worker **resident** while a model is loaded (ModelResidencyEngine already decides
  residency). The extra spawn cost is about 25 ms plus library loading, paid once per load.
- The streaming protocol is fine as designed; no batching needed.
- The 10–15 % compute gap is the one real cost found. It is a trade against keeping about 450 MB
  out of the IDE and surviving native aborts. Find its cause before flipping the default to `worker`.

## Spike 4: why the worker computes 10–15 % slower

**Trace.** An `atrace` (sched + freq) capture across a full rotated run, parsed with a small
script (not committed; the Perfetto binaries were not available here), counted **1,149,048**
switch-ins for the worker's threads against **74,911** for the in-process llama threads,
about 7× more per run. The worker's threads are taken off the CPU far more often.

**Counters.** `bench_core` now records each thread's voluntary and involuntary context switches
during generation (`/proc/self/task/*/status`). Every run, in both paths, had 0 voluntary
switches. The difference is all **involuntary**, which is what a `sched_yield` counts as.
That points at libomp's spin loop, which yields when it believes it is oversubscribed. A guess
not yet checked: libomp counts available CPUs from the narrowed mask the worker starts with.

Run of 4 rotated rounds (Galaxy Z Fold5, API 37, start temps 58–79 °C). Every worker run has
a 90 s SIGKILL deadline:

| Mode | Involuntary switches per run | Gen tok/s, median (range) |
|---|---|---|
| in-process | 455–857 | **33.0** (30.5–34.7) |
| worker | 1,717–67,638 | 28.9 (22.8–36.0) |
| worker `OMP_WAIT_POLICY=active` | 19–20,880 (mostly < 5,000) | 31.1 (25.5–36.5) |
| worker `KMP_USE_YIELD=0` | 590–1,518 | 26.6 (23.8–33.6), **hung once** |

- Stopping libomp from yielding cuts the gap from about 13 % to about 6 %. Thermal noise
  makes the remainder uncertain.
- **`KMP_USE_YIELD=0` hung one run** inside context creation, right after `graph_reserve`.
  The deadline SIGKILLed it at 90 s and the run continued. Don't use it.
- `OMP_WAIT_POLICY=active` spins idle threads instead of sleeping them. A resident worker
  waiting between requests would burn CPU and battery, so it isn't a production fix either.
- **Recommended next step:** build the worker's ggml with `GGML_OPENMP=OFF`, so ggml's own
  thread pool runs and libomp's oversubscription logic is out of the picture. Then repeat
  this comparison.

**Supervision findings for the real design:**
- A worker can wedge with no output and no exit. Here it was libomp, in an earlier session
  something unknown (65 CPU-minutes before it was noticed). A per-request deadline that
  SIGKILLs by pid is required, not optional.
- After a run ends, a worker that hasn't exited within 5 s is SIGKILLed and recorded. No run
  needed it.

## Spike 5: does the gap close without OpenMP?

**Status: run on a Pixel 6 Pro only.** The deciding run is still the Galaxy Z Fold5, where spikes 3 and 4 found
the gap.

`GGML_OPENMP` only affects ggml's CPU backend, so only the four `libggml-cpu-*` libraries are rebuilt
with it off (`copyNoOmpCpu`; needs the llama.cpp submodule, NDK 27.0.12077973 and CMake 3.22.1). They ship
as `libggml-cpu-noomp-*` beside the production ones. `libllama`, `libggml` and `libggml-base` are the
production files in every mode.

| Mode | CPU libraries | Threads |
|---|---|---|
| `worker` | production | OpenMP |
| `worker COGO_NO_OPENMP=1` | OpenMP off | ggml starts and joins its threads **for every graph**, so for every token |
| `worker COGO_NO_OPENMP=1 COGO_THREADPOOL=1` | OpenMP off | one ggml threadpool, attached for the whole run |
| `in-process` | production | OpenMP, as AI-Agent-Local today |

The two OpenMP-off modes are separate because the build flag alone is not a fair test: AI-Agent-Local
attaches no threadpool today, so a worker built with the flag off would also need code to create one.

**Control check.** Rebuilding the production variants with the same settings and OpenMP on gives the same
instruction sequence as the AAR's (checked for `armv8.0_1` and `armv8.6_1`; only addresses differ). So OpenMP
is the only difference between the two sets.

**New in the report**
- `PASS every run used the CPU library its mode names`, from the backend's own feature list.
- CPU time and context switches for the whole process. Spike 4's per-thread counts miss threads that have
  exited, which is all of them in the no-pool mode. For `in-process` these include the rest of the IDE.
- `idle cpu`: CPU time burned in 1 s with the model loaded and nothing to do. This was the objection to
  `OMP_WAIT_POLICY=active`.

**To run:** put `Qwen2.5-0.5B.Q4_K_M.gguf` in `Download/`, install the plugin, and run the bench that includes
the in-process mode from its menu. It takes about 2 minutes.

**What decides it:** if the pooled mode's median is within thermal noise of `in-process`, with low idle CPU and
identical output, build the worker with `GGML_OPENMP=OFF` and a threadpool.

### Trial run: Pixel 6 Pro (API 37, CoGo C-r-1224-1152), 4 rotated rounds

| Mode | Gen tok/s, median (range) | Wall, median | CPU in the 1 s after generating |
|---|---|---|---|
| in-process | **26.9** (26.1–27.2) | 5.8 s | not measured |
| worker | 26.4 (14.6–26.5) | 5.9 s | ~990 ms |
| worker, OpenMP off, threadpool | 24.5 (24.0–27.0) | 6.3 s | ~70 ms |
| worker, OpenMP off, no pool | 7.8 (6.5–9.5) | 17.6 s | ~0 ms |

- All 16 runs gave identical text and used the intended library. No timeouts or exit hangs.
- **Turning OpenMP off without a threadpool is about 3x slower.** Don't ship that combination.
- **This phone does not show the Fold5's gap.** Three of four OpenMP worker runs were within about 2 % of
  in-process. The fourth, the first timed run, dropped to 14.6 tok/s with 766,479 involuntary switches, the
  libomp yielding from spike 4.
- The pooled worker had no such outlier and the fewest switches (492-726), but its median is about 9 %
  below in-process. With four runs per mode, treat that as indicative.
- The ~990 ms after generating fits five libomp threads spinning for `KMP_BLOCKTIME=200` ms each, then sleeping,
  rather than a continuous drain. The 1 s window can't tell the two apart.
- The phone exposed no readable thermal zone, so there are no start temperatures.
- Spikes 1 and 2 also pass on this device (spike 2 with a plain path only, not SAF).
