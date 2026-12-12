# Android audit medium batch 1 (1.7.27) — core + privacy

Baseline: main 5791cc73 (1.7.26 high batch done). Audit table: 240 items, medium 107.
This batch: 29 items, prioritising "silently ineffective / pretends to work".
Remaining medium after this batch: 78 (Tor #52-60, privacy/backup rest #61-65,#67-72,
UI #73-96, i18n #97-100, supplement #176-197, core leftovers #37-39,#42,#47-49).

## Leg A — service state machine / blackhole (service/**)
- #17 blackhole broadcast receiver registered too late: resident receiver + intent state
  consumed on entering wait.
- #18 state machine / ProfileManager / Global scope exception handlers: log + controlled
  stop/blackhole path, never uncaught crash closing blackhole fd silently.
- #29 blackhole must not bypass private networks: blackhole builder forces full routes.
- #32 ConfigurationModule UUID parse inside try; bad broadcast ignored.
- #33 ClashService CancellationException not reported as failure reason.
- #34 stopSelf(startId) in TunService/ClashService (global-lock scoping deferred: lock
  now guards join-cleanup from #2; narrowing risks reintroducing race — recorded).
- #35 StatusProvider @Volatile, marker file IO off main thread, clear currentProfile on stop.

## Leg B — subscription / provider (service Profile* )
- #16 subscription-via-proxy only when config loaded & not blackhole; port from runtime
  state, not regex guess; refuse rather than leak token to foreign listener.
- #26 provider bad/empty file deleted & refetched; URL parse failure counts as failed.
- #27 update() snapshot check like apply(); deleted/changed => explicit cancel error.
- #28 ProfileWorker job list serialised, stopSelf(startId), CancellationException rethrown,
  post-success handling separated from fetch failure.
- #31 Age key: serialise ProfileProcessor vs ConfigurationModule with shared lock
  (per-call key plumbing through JNI deferred, recorded).
- #51 missing subscription-userinfo fields keep old values (apply + update).

## Leg C — DNS / override / rules (app util+ui, service util, core override)
- #20 DnsAntiLeak enable/disable ordering: snapshot+pending first, override.json atomic.
- #21 dnsHijacking write & clearOverride notify DnsAntiLeak; clearOverride broadcasts.
- #22 override.go close files, tmp+rename, parse failure refuses overwrite, unknown
  fields preserved, sessionOverride locked.
- #30 custom DNS per-column activation; missing column filled by preset; policy fields
  cleared/flagged when anti-leak on.
- #40 NetworkObserve onAvailable notifies DNS; work off callback thread.
- #41 override-changed debounce 400ms coalescing reloads.
- #43 flow-style rules: cn-direct skip gets visible state (sidecar + settings subtitle
  via existing string pattern; new string keys reported to coordinator for 7 locales).
- #44 custom DNS address validation at save with line numbers.
- #45 custom rules validation (type/comma/target/cr) at save and injection.
- #46 DNS becoming empty notified to core.
- #66 reconcile/matchesPreset also check dnsHijacking==true.

## Leg D — Go core misc (core/**)
- #19 cn-direct provider missing/corrupt: Go defines empty inline provider fallback so
  RULE-SET references never kill config; extract tmp+rename + hash/size recheck.
- #23 healthCheck JNI global refs released after complete.
- #24 PatchSelector Set error returns false, no connection close.
- #25 log scrubbing: dns config summary only, LinkProperties DNS only, blackhole reason
  scrubUrl before persist/notify.
- #36 TUN close semaphore acquire timeout 5s; querySocketUid timeout returns -1.

## Rules
- No file overlap between legs (C owns app strings requests; coordinator adds 7 locales).
- New strings: legs report keys + zh/en text; coordinator fills all 7 locales in wrap.
- Wrap: version 1.7.27/107027, CHANGELOG entry + 1.7.26 marked released,
  release-notes-v1.7.27.md (Win 1.6.23/Linux 1.1.2/Mac 1.0.2). CI green, stop before release.
