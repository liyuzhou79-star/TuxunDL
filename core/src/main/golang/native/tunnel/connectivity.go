package tunnel

import (
	"context"
	"sync"
	"time"

	"github.com/metacubex/mihomo/adapter/outboundgroup"
	C "github.com/metacubex/mihomo/constant"
	"github.com/metacubex/mihomo/constant/provider"
	"github.com/metacubex/mihomo/log"
	"github.com/metacubex/mihomo/tunnel"
)

// #47: bounds for group health checks. A custom test URL used to
// fan out one goroutine per node with no limit (hundreds of
// simultaneous URLTests on a big subscription), and HealthCheckAll
// fired one goroutine per group without waiting. Now at most
// healthCheckConcurrency URLTests run at once across every group
// check, HealthCheckAll runs a few groups at a time and waits for
// them, and every check has a total timeout as a backstop.
const (
	healthCheckConcurrency       = 15
	healthCheckAllGroupParallel  = 4
	healthCheckTotalTimeout      = 60 * time.Second
	healthCheckAllTotalTimeout   = 180 * time.Second
	healthCheckPerProxyTimeout   = 5 * time.Second
)

// healthCheckSem is shared by every group check so overlapping
// checks (manual test + quality probe + test-all) cannot multiply
// past the concurrency bound.
var healthCheckSem = make(chan struct{}, healthCheckConcurrency)

// #48: when each proxy's delay was last measured through this
// package (epoch millis), so the UI can mark old delays stale
// instead of presenting them as current. Provider health checks
// and direct URLTests both record here; tests the core runs on
// its own schedule are not recorded and report 0 (unknown),
// which the UI treats as not stale.
var (
	delayTestedAtMu sync.Mutex
	delayTestedAt   = make(map[string]int64)
)

func recordDelayTested(name string) {
	delayTestedAtMu.Lock()
	delayTestedAt[name] = time.Now().UnixMilli()
	delayTestedAtMu.Unlock()
}

func delayTestedAtMillis(name string) int64 {
	delayTestedAtMu.Lock()
	defer delayTestedAtMu.Unlock()

	return delayTestedAt[name]
}

// HealthCheck tests every proxy of a group. With the default test
// URL (or an empty one) it runs the providers' own health checks,
// exactly as before. With a custom test URL the providers would
// keep using the subscription's URLs, so every proxy of the group
// is probed directly with the chosen URL instead — the same
// per-proxy URLTest the single-node test uses. Either way the
// results land in the proxies' delay histories.
func HealthCheck(name string, testURL string) {
	p := tunnel.Proxies()[name]

	if p == nil {
		log.Warnln("Request health check for `%s`: not found", name)

		return
	}

	g, ok := p.Adapter().(outboundgroup.ProxyGroup)
	if !ok {
		log.Warnln("Request health check for `%s`: invalid type %s", name, p.Type().String())

		return
	}

	ctx, cancel := context.WithTimeout(context.Background(), healthCheckTotalTimeout)
	defer cancel()

	wg := &sync.WaitGroup{}

	if testURL == "" || testURL == C.DefaultTestURL {
		for _, pr := range g.Providers() {
			// Bound concurrent provider checks too; the provider's
			// own internal fan-out is mihomo's and cannot be capped
			// from here.
			select {
			case healthCheckSem <- struct{}{}:
			case <-ctx.Done():
				log.Warnln("Health check for `%s`: total timeout, remaining providers skipped", name)
				waitHealthCheck(ctx, wg, name)

				return
			}

			wg.Add(1)

			go func(provider provider.ProxyProvider) {
				defer wg.Done()
				defer func() { <-healthCheckSem }()

				provider.HealthCheck()

				for _, px := range provider.Proxies() {
					recordDelayTested(px.Name())
				}
			}(pr)
		}
	} else {
	launch:
		for _, pr := range g.Providers() {
			for _, px := range pr.Proxies() {
				// Acquire before launching so queued nodes do not
				// pile up as goroutines either (#47).
				select {
				case healthCheckSem <- struct{}{}:
				case <-ctx.Done():
					log.Warnln("Health check for `%s`: total timeout, remaining proxies skipped", name)
					break launch
				}

				wg.Add(1)

				go func(proxy C.Proxy) {
					defer wg.Done()
					defer func() { <-healthCheckSem }()

					proxyCtx, proxyCancel := context.WithTimeout(ctx, healthCheckPerProxyTimeout)
					defer proxyCancel()

					if _, err := proxy.URLTest(proxyCtx, testURL, nil); err != nil {
						log.Warnln("Delay test for `%s` via %s: %s", proxy.Name(), testURL, err.Error())
					}

					recordDelayTested(proxy.Name())
				}(px)
			}
		}
	}

	waitHealthCheck(ctx, wg, name)
}

// waitHealthCheck waits for wg, but no longer than the total
// timeout: provider health checks take no context, so a stuck one
// must not hang the caller forever. Stragglers keep running in
// the background, still bounded by the semaphore.
func waitHealthCheck(ctx context.Context, wg *sync.WaitGroup, name string) {
	done := make(chan struct{})

	go func() {
		wg.Wait()
		close(done)
	}()

	select {
	case <-done:
	case <-ctx.Done():
		log.Warnln("Health check for `%s`: total timeout waiting for completion", name)
	}
}

// HealthCheckProxy runs a delay test for exactly one proxy — the
// native equivalent of GET /proxies/{name}/delay, as opposed to
// HealthCheck above, which re-tests every node of a group through
// its providers. The result lands in the proxy's delay history and
// is read back through QueryProxyGroup like any other test.
func HealthCheckProxy(name string, testURL string) {
	p := tunnel.Proxies()[name]

	if p == nil {
		log.Warnln("Request delay test for `%s`: not found", name)

		return
	}

	if _, isGroup := p.Adapter().(outboundgroup.ProxyGroup); isGroup {
		// Groups keep the provider health check.
		HealthCheck(name, testURL)

		return
	}

	if testURL == "" {
		testURL = C.DefaultTestURL
	}

	ctx, cancel := context.WithTimeout(context.Background(), healthCheckPerProxyTimeout)
	defer cancel()

	if _, err := p.URLTest(ctx, testURL, nil); err != nil {
		log.Warnln("Delay test for `%s`: %s", name, err.Error())
	}

	recordDelayTested(name)
}

// HealthCheckAll checks every group with bounded parallelism and
// waits for completion (#47); it used to fire one goroutine per
// group and return immediately, so callers could not tell when
// delays were fresh and big subscriptions fanned out unbounded.
func HealthCheckAll() {
	ctx, cancel := context.WithTimeout(context.Background(), healthCheckAllTotalTimeout)
	defer cancel()

	sem := make(chan struct{}, healthCheckAllGroupParallel)
	wg := &sync.WaitGroup{}

launch:
	for _, g := range QueryProxyGroupNames(false) {
		select {
		case sem <- struct{}{}:
		case <-ctx.Done():
			log.Warnln("Health check all: total timeout, remaining groups skipped")
			break launch
		}

		wg.Add(1)

		go func(group string) {
			defer wg.Done()
			defer func() { <-sem }()

			HealthCheck(group, "")
		}(g)
	}

	done := make(chan struct{})

	go func() {
		wg.Wait()
		close(done)
	}()

	select {
	case <-done:
	case <-ctx.Done():
		log.Warnln("Health check all: total timeout waiting for completion")
	}
}
