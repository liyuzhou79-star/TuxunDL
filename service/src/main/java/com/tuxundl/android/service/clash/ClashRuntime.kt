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

fun CoroutineScope.clashRuntime(block: suspend ClashRuntimeScope.() -> Unit): ClashRuntime {
    return object : ClashRuntime {
        override fun launch() {
            launch(Dispatchers.IO) {
                globalLock.withLock {
                    Log.d("ClashRuntime: initialize")

                    try {
                        val modules = mutableListOf<Module<*>>()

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
                                moduleScope.launch {
                                    modules.add(module)

                                    module.execute()
                                }

                                return module
                            }
                        }

                        scope.block()

                        cancel()
                    } finally {
                        withContext(NonCancellable) {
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