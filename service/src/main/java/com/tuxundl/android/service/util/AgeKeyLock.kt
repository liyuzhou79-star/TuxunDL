package com.tuxundl.android.service.util

import kotlinx.coroutines.sync.Mutex

/**
 * The one lock serialising use of the Go-global Age secret key
 * (#31). Clash.setAgeSecretKey writes a process-wide variable in
 * the core, so whoever sets it must hold this lock until the
 * parse/decrypt that relies on it has finished:
 *
 * - ProfileProcessor holds it across setAgeSecretKey +
 *   fetchAndValid in apply()/update();
 * - ConfigurationModule must hold it across setAgeSecretKey +
 *   Clash.load (inside its existing profileFilesLock section).
 *
 * Without a common lock, updating subscription B while the active
 * subscription A reloads could decrypt either config with the
 * other's key. Lock ordering: ConfigurationModule nests
 * profileFilesLock -> ageKeyLock; ProfileProcessor never holds
 * both at once (ageKeyLock is released before the
 * profileFilesLock swap), so the two cannot deadlock.
 */
val ageKeyLock = Mutex()
