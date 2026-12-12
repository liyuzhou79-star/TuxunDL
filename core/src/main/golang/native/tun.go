package main

//#include "bridge.h"
import "C"

import (
	"context"
	"io"
	"sync"
	"sync/atomic"
	"time"
	"unsafe"

	"golang.org/x/sync/semaphore"

	"cfa/native/app"
	"cfa/native/tun"

	"github.com/metacubex/mihomo/log"
)

var rTunLock sync.Mutex
var rTun *remoteTun

// Socket-callback timeouts (#36). markSocket/querySocketUid call
// into Java (VpnService.protect / getConnectionOwnerUid) on Go
// threads, and close() waits for in-flight calls by acquiring the
// whole semaphore. A wedged Binder call used to block close()
// forever while it held rTunLock, so the service could neither
// stop nor start again. Every wait is now bounded: close() gives
// up after tunCloseTimeout and proceeds, and a query that cannot
// answer in tunQueryTimeout reports -1 (unknown uid) instead of
// stalling the connection path.
const (
	tunCloseTimeout = 5 * time.Second
	tunQueryTimeout = 5 * time.Second
)

type remoteTun struct {
	closer   io.Closer
	callback unsafe.Pointer

	closed atomic.Bool
	limit  *semaphore.Weighted
}

func (t *remoteTun) markSocket(fd int) {
	if t.closed.Load() {
		return
	}

	ctx, cancel := context.WithTimeout(context.Background(), tunQueryTimeout)
	defer cancel()

	if err := t.limit.Acquire(ctx, 1); err != nil {
		log.Warnln("TUN markSocket: timed out waiting for socket callbacks, socket %d left unprotected", fd)
		return
	}
	defer t.limit.Release(1)

	if t.closed.Load() {
		return
	}

	C.mark_socket(t.callback, C.int(fd))
}

func (t *remoteTun) querySocketUid(protocol int, source, target string) int {
	if t.closed.Load() {
		return -1
	}

	// The Java call runs on its own goroutine so a wedged Binder
	// call cannot stall the caller past the timeout; the buffered
	// channel lets that goroutine finish (and free its C strings)
	// whenever the call eventually returns.
	result := make(chan int, 1)
	go func() {
		ctx, cancel := context.WithTimeout(context.Background(), tunQueryTimeout)
		defer cancel()

		if err := t.limit.Acquire(ctx, 1); err != nil {
			result <- -1
			return
		}
		defer t.limit.Release(1)

		if t.closed.Load() {
			result <- -1
			return
		}

		cSource := C.CString(source)
		defer C.free(unsafe.Pointer(cSource))
		cTarget := C.CString(target)
		defer C.free(unsafe.Pointer(cTarget))

		result <- int(C.query_socket_uid(t.callback, C.int(protocol), cSource, cTarget))
	}()

	select {
	case uid := <-result:
		return uid
	case <-time.After(tunQueryTimeout):
		log.Warnln("TUN querySocketUid: timed out after %s, reporting unknown uid", tunQueryTimeout)
		return -1
	}
}

func (t *remoteTun) close() {
	if !t.closed.CompareAndSwap(false, true) {
		return
	}

	ctx, cancel := context.WithTimeout(context.Background(), tunCloseTimeout)
	defer cancel()

	if err := t.limit.Acquire(ctx, 4); err != nil {
		// In-flight Java callbacks did not drain in time. Close
		// the TUN and detach the context anyway so stop/start is
		// never wedged, but release the JNI callback only once
		// those calls actually return — releasing it underneath
		// a live call would be a use-after-release crash.
		log.Warnln("TUN close: socket callbacks still in flight after %s, closing anyway", tunCloseTimeout)

		go func() {
			_ = t.limit.Acquire(context.Background(), 4)
			defer t.limit.Release(4)

			C.release_object(t.callback)
		}()
	} else {
		defer t.limit.Release(4)
		defer C.release_object(t.callback)
	}

	if t.closer != nil {
		_ = t.closer.Close()
	}

	app.ApplyTunContext(nil, nil)
}

//export startTun
func startTun(fd C.int, stack, gateway, portal, dns C.c_string, callback unsafe.Pointer) C.int {
	rTunLock.Lock()
	defer rTunLock.Unlock()

	if rTun != nil {
		rTun.close()
		rTun = nil
	}

	f := int(fd)
	s := C.GoString(stack)
	g := C.GoString(gateway)
	p := C.GoString(portal)
	d := C.GoString(dns)

	remote := &remoteTun{callback: callback, limit: semaphore.NewWeighted(4)}

	app.ApplyTunContext(remote.markSocket, remote.querySocketUid)

	closer, err := tun.Start(f, s, g, p, d)
	if err != nil {
		remote.close()

		return 1
	}

	remote.closer = closer

	rTun = remote

	return 0
}

//export stopTun
func stopTun() {
	rTunLock.Lock()
	defer rTunLock.Unlock()

	if rTun != nil {
		rTun.close()
		rTun = nil
	}
}
