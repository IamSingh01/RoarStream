# Performance and Codebase Audit — Phase 1

**Branch:** `audit/performance-safe-cleanup`  
**Audit date:** 2026-12-03  
**Target:** Intel x86_64 macOS, with macOS 11 as the intended minimum  
**Baseline commit:** `da85b3a39c87d3ab3b7ce1367a5f6029ffe1e2c4`  
**Audited branch head before this report:** `6fd3a2fca445a245c169596c12fac6074fe7cfdf`

## Scope

Static review covered the desktop application core, startup and navigation, Home/catalog loading, provider and extension execution, source collection and playback, stream proxying, image and HTTP caching, persistence, and Gradle/macOS packaging configuration. Existing tests and the previously collected macOS process diagnostics were also reviewed.

This is a source audit and a diagnostic baseline, not a statistically controlled benchmark. No build or test run has been performed on the audit branch in this environment.

## Runtime baseline supplied from the user's Intel Mac

| Observation | Captured value |
|---|---:|
| Idle process CPU | approximately 2.3% |
| Active process CPU | approximately 4.2% |
| Later process CPU sample | approximately 1.8% |
| Resident memory samples | approximately 546–670 MB |
| G1 heap used / committed | approximately 224.5 MB / 416 MB |
| Java threads | 95 |
| OkHttp connection-reader threads | 44 |
| Default coroutine dispatcher workers | 21 |
| Extension worker threads | 4 |

Interpretation:

- The single idle and active samples show low CPU use; they do not establish frame-time or scrolling performance.
- RSS is materially higher than the Java heap because it also includes JavaFX/native graphics, VLC/mpv/JNA, mapped libraries, and other native allocations. The samples alone do not prove a leak.
- Most observed threads were parked or waiting. The 44 OkHttp readers were predominantly waiting for network frames; this is consistent with pooled HTTP connections, not 44 busy CPU workers.
- JIT compiler CPU accumulated during the observed warm-up interval. That is not evidence of sustained application work.
- The one thread snapshot did not show an obvious deadlock, but one snapshot cannot rule out intermittent stalls.

## Findings

### Confirmed strengths / bounded systems

- The extension execution pool is bounded to 4–12 workers, avoiding unbounded extension CPU threads.
- OkHttp has explicit global/per-host request limits, timeouts, a 100 MB HTTP cache, and a bounded connection pool.
- Home snapshots are bounded to 80 entries, 1.5 MB per response, and a seven-day age window.
- Search pagination has a 100-page safety cap.
- Image memory caching is LRU-bounded to 500 decoded images, and concurrent duplicate downloads are single-flight. The keyed-lock map was changed to release entries when the last owner/waiter exits.
- Provider source sessions are cached for 20 minutes and completed stale sessions are pruned when a new session is created.
- Plugin loading already separates parallel translation/loading from serialized global registration, and failed registrations have rollback handling. These safeguards should be preserved.

### Confirmed issues to address in later phases

| Priority | Area | Finding | Follow-up |
|---|---|---|---|
| High | Stream proxy | `StreamProxy.targets` retains a target for every distinct proxied URL. Live HLS playlists continually introduce new segment URLs, so the map can grow for the lifetime of the process. | Add safe idle-expiry/cleanup that does not evict actively requested stream targets; add regression tests. |
| Medium | Image disk cache | Image files are written to the disk cache, but the reviewed implementation has no total-size or age eviction policy. | Add a bounded disk-cache policy and test eviction. |
| Medium | Stream proxy diagnostics/pages | The `logged` ID set and generated `pages` map have no cleanup policy. The current playlist-log guard stops logging after its threshold but still inserts new IDs, so the set can continue growing. | Bound/expire these registries; avoid breaking pages still in use. |
| Fixed in Phase 2 | Persistent cookies | Expired cookies previously left stale keys in the companion persistence map. Cleanup now removes the cookie and its metadata together under the jar lock. Regression tests cover expired-cookie removal and valid-cookie retention. | Implemented on the audit branch; tests added but not yet run. |
| Low–Medium | Source sessions | Completed source sessions are pruned only when another session is requested. An idle app can retain old completed sessions longer than the nominal cache window. | Consider scheduled or opportunistic cleanup without introducing a permanent timer. |
| Review | Player lifecycle | Player teardown releases the selected engine asynchronously. Timelines, source collection, and background HLS-quality lookup need a complete lifecycle pass and runtime testing. | Finish Phase 5 review; verify no callbacks mutate a closed player. |

### Areas reviewed where aggressive optimization is not justified yet

- The 4–12 worker extension pool and OkHttp concurrency limits should not be lowered based only on the current thread snapshot.
- Home catalog requests are launched concurrently but execute on the bounded extension dispatcher; cached Home rows are painted before provider refreshes. The splash recovery path was adjusted so it does not cancel an in-progress Home request.
- Home cache limits and the 100-page search guard are already explicit; further cache reductions need user-visible latency measurements.
- The image decoder already performs downloads and decoding off the JavaFX UI thread and caps concurrent downloads at eight. The disk-cache retention policy is the clearer outstanding issue.
- Existing plugin registration locking and rollback logic are correctness safeguards, not redundant synchronization.
- The SSL-certificate bypass in the explicitly insecure client is security-sensitive compatibility behavior. It must not be removed as a performance cleanup without a separate compatibility/security review.

## Test evidence and limitations

- The user previously ran `./gradlew :app:test --rerun-tasks` successfully on the baseline working tree; Kotlin production/test compilation completed and the test task passed.
- A prior first run had one transient `SearchPageUiTest` failure; an isolated rerun passed. The full rerun then passed. This remains a UI-test flakiness note, not a confirmed product defect.
- The audit-branch changes have not yet been built or tested. No GitHub Actions run was found for the latest audit-branch commit at the time of review.
- No controlled cold-start, warm-start, scrolling, image-cache, or long-duration HLS benchmark has been run. The runtime figures above are observational samples only.

## Phase 1 conclusion

The source and runtime baseline review is complete enough to prioritize the next work. The strongest verified memory-retention candidates are the stream-proxy registries and the image disk cache; the cookie metadata map is a smaller cleanup. No broad thread-pool or concurrency retuning is justified by the available measurements.

**Phase 1 status: complete as a static audit and observational baseline.** The findings above become work items for Phases 2–5. Build, regression, and macOS 11 packaging verification remain Phase 6 work.


## Phase 2 update — safe cleanup completed so far

- Removed a duplicated View All pagination guard by delegating to the shared `SearchPaginationState.canLoadNext` rule; added a regression test for the 100-page cap.
- Fixed expired-cookie metadata retention in `PersistentCookieJar`. Cookie entries and their persistence flags are now removed together while synchronized against concurrent updates.
- Added tests for expired-cookie removal and valid-cookie retention.
- No additional deletion was made where repository-wide usage could not be established. In particular, apparent extension/settings helpers and provider lifecycle methods are referenced by active code paths and were retained.

**Phase 2 status: partial.** Confirmed duplication and cookie cleanup are addressed; a full unused-symbol proof and execution of the new tests remain outstanding.
