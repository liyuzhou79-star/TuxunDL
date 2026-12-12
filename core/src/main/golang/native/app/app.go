package app

import (
	"strconv"
	"strings"
	"sync/atomic"
	"time"
)

var appVersionName string
var platformVersion int
// installedAppsUid holds a map[int]string replaced wholesale by
// NotifyInstallAppsChanged and read on connection goroutines by
// QueryAppByUid (#5). A plain map variable raced: concurrent map
// read/write is a fatal error recover cannot catch, and it fired
// exactly when an app install/uninstall coincided with a new
// connection. atomic.Value makes the swap and the read safe; the
// stored map is never mutated after Store.
var installedAppsUid atomic.Value

func ApplyVersionName(versionName string) {
	appVersionName = versionName
}

func ApplyPlatformVersion(version int) {
	platformVersion = version
}

func VersionName() string {
	return appVersionName
}

func PlatformVersion() int {
	return platformVersion
}

func NotifyInstallAppsChanged(uidList string) {
	uids := map[int]string{}

	for _, item := range strings.Split(uidList, ",") {
		kv := strings.Split(item, ":")
		if len(kv) == 2 {
			uid, err := strconv.Atoi(kv[0])
			if err != nil {
				continue
			}

			uids[uid] = kv[1]
		}
	}

	installedAppsUid.Store(uids)
}

func QueryAppByUid(uid int) string {
	uids, _ := installedAppsUid.Load().(map[int]string)

	return uids[uid]
}

func NotifyTimeZoneChanged(name string, offset int) {
	time.Local = time.FixedZone(name, offset)
}