package main

//#include "bridge.h"
import "C"

import (
	"strings"
	"sync"
	"time"
	"unsafe"

	"github.com/metacubex/mihomo/log"
)

type message struct {
	Level   string `json:"level"`
	Message string `json:"message"`
	Time    int64  `json:"time"`
}

func init() {
	go func() {
		sub := log.Subscribe()
		defer log.UnSubscribe(sub)

		for msg := range sub {
			cPayload := C.CString(msg.Payload)

			switch msg.LogLevel {
			case log.INFO:
				C.log_info(cPayload)
			case log.ERROR:
				C.log_error(cPayload)
			case log.WARNING:
				C.log_warn(cPayload)
			case log.DEBUG:
				C.log_debug(cPayload)
			case log.SILENT:
				C.log_verbose(cPayload)
			}
		}
	}()
}

// #6: live logcat subscriptions, keyed by the handle subscribeLogcat
// returns. The old code only exited a subscriber goroutine when the
// next log line made logcat_received fail, so every subscription
// leaked a goroutine plus the JNI global ref forever. unsubscribeLogcat
// closes the done channel instead, so the goroutine exits at once
// without waiting for the next log line.
var (
	logcatMu      sync.Mutex
	logcatNextID  int64
	logcatPending = make(map[int64]chan struct{})
)

//export subscribeLogcat
func subscribeLogcat(remote unsafe.Pointer) int64 {
	done := make(chan struct{})

	logcatMu.Lock()
	logcatNextID++
	id := logcatNextID
	logcatPending[id] = done
	logcatMu.Unlock()

	go func(id int64, remote unsafe.Pointer, done chan struct{}) {
		sub := log.Subscribe()
		defer log.UnSubscribe(sub)
		// Always drop this subscription from the registry on exit,
		// whichever path leaves first — a later unsubscribeLogcat
		// for the same id is then a no-op, never a double close.
		defer func() {
			logcatMu.Lock()
			delete(logcatPending, id)
			logcatMu.Unlock()
		}()

		for {
			select {
			case <-done:
				C.release_object(remote)

				log.Debugln("Logcat subscriber closed")

				return
			case msg, ok := <-sub:
				if !ok {
					C.release_object(remote)

					return
				}

				if msg.LogLevel < log.Level() && !strings.HasPrefix(msg.Payload, "[APP]") {
					continue
				}

				rMsg := &message{
					Level:   msg.LogLevel.String(),
					Message: msg.Payload,
					Time:    time.Now().UnixNano() / 1000 / 1000,
				}

				if C.logcat_received(remote, marshalJson(rMsg)) != 0 {
					C.release_object(remote)

					log.Debugln("Logcat subscriber closed")

					return
				}
			}
		}
	}(id, remote, done)

	log.Infoln("[APP] Logcat level: %s", log.Level().String())

	return id
}

//export unsubscribeLogcat
func unsubscribeLogcat(id int64) {
	logcatMu.Lock()
	if done, ok := logcatPending[id]; ok {
		delete(logcatPending, id)
		close(done)
	}
	logcatMu.Unlock()
}
