package com.tuxundl.android.service.clash

import com.tuxundl.android.common.log.Log
import com.tuxundl.android.core.Clash
import com.tuxundl.android.service.clash.module.CriticalModuleException
import com.tuxundl.android.service.clash.module.Module
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private val globalLock = Mutex()

interface ClashRuntimeScope {
    fun <E, T : Module<E>> install(module: T): T
}

interface ClashRuntime {
    fun launch()
    fun requestGc()
}

private const val MODULE_JOIN_TIMEOUT_MS = 5_000L

fun CoroutineScope.clashRuntime(block: suspend ClashRuntimeScope.() -> Unit): ClashRuntime {
    return object : ClashRuntime {
        override fun launch() {
            launch(Dispatchers.IO) {
                globalLock.withLock {
                    Log.d("ClashRuntime: initialize")

                    val moduleJobs = mutableListOf<Job>()

                    try {
                        Clash.reset()
                        Clash.clearOverride(Clash.OverrideSlot.Session)

                        val runtimeJob = coroutineContext.job

                        // Modules run under a SupervisorJob (#5): one module
                        // throwing must not cancel the runtime and every
                        // other module with it. Uncaught failures are logged
                        // here; a critical module failing cancels the whole
                        // runtime so the service stops instead of running
                        // without configuration or TUN.
                        val moduleScope = CoroutineScope(
                            coroutineContext + SupervisorJob(runtimeJob) +
                                CoroutineExceptionHandler { _, e ->
                                    Log.e("ClashRuntime: uncaught module error: ${e.message}", e)

                                    if (e is CriticalModuleException) {
                                        // Job.cancel only takes a
                                        // CancellationException as the cause,
                                        // so carry the critical failure's
                                        // message in one: the service loop
                                        // reports it as the stop reason.
                                        runtimeJob.cancel(
                                            CancellationException(
                                                "Critical module ${e.moduleName} failed: " +
                                                    "${e.cause?.message}"
                                            )
                                        )
                                    }
                                }
                        )

                        val scope = object : ClashRuntimeScope {
                            override fun <E, T : Module<E>> install(module: T): T {
                                moduleJobs += moduleScope.launch {
                                    module.execute()
                                }

                                return module
                            }
                        }

                        scope.block()
                    } finally {
                        withContext(NonCancellable) {
                            // Join every module before reset and
                            // before globalLock is released (#2).
                            // Cancelling alone let module finally
                            // blocks (TunModule.requestStop,
                            // NetworkObserveModule clearing system
                            // DNS, SuspendModule unsuspending) land
                            // after the next round had already
                            // attached its TUN and received DNS,
                            // tearing the new connection down. The
                            // timeout only guards a module stuck in
                            // a blocking native call; it is logged,
                            // never silent.
                            moduleJobs.forEach { it.cancel() }

                            val joined = withTimeoutOrNull(MODULE_JOIN_TIMEOUT_MS) {
                                moduleJobs.joinAll()
                                true
                            }
                            if (joined == null) {
                                Log.w(
                                    "ClashRuntime: modules did not stop within " +
                                        "${MODULE_JOIN_TIMEOUT_MS}ms, resetting anyway"
                                )
                            }

                            Clash.reset()
                            Clash.clearOverride(Clash.OverrideSlot.Session)

                            Log.d("ClashRuntime: destroyed")
                        }
                    }
                }
            }
        }

        override fun requestGc() {
            Clash.forceGc()
        }
    }
}