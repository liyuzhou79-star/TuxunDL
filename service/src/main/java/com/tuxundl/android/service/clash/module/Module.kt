package com.tuxundl.android.service.clash.module

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import com.tuxundl.android.common.compat.registerReceiverCompat
import com.tuxundl.android.common.constants.Permissions
import com.tuxundl.android.common.log.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.selects.SelectClause1
import kotlinx.coroutines.withContext

/**
 * A failure in a module the service cannot run without (configuration,
 * TUN). Thrown by [Module.execute] for critical modules so the runtime
 * can stop the service instead of silently running without it (#5).
 */
class CriticalModuleException(val moduleName: String, cause: Throwable) :
    Exception("Critical module $moduleName failed: ${cause.message}", cause)

abstract class Module<E>(val service: Service) {
    private val events: Channel<E> = Channel(Channel.UNLIMITED)
    private val receivers: MutableList<BroadcastReceiver> = mutableListOf()

    /**
     * True for modules the service cannot run without. Only
     * [ConfigurationModule] and [TunModule] set this; every other module
     * failing must not take the whole service (and the network) down (#5).
     */
    protected open val critical: Boolean = false

    val onEvent: SelectClause1<E>
        get() = events.onReceive

    protected suspend fun enqueueEvent(event: E) {
        events.send(event)
    }

    protected fun receiveBroadcast(
        requireSelf: Boolean = true,
        capacity: Int = Channel.UNLIMITED,
        configure: IntentFilter.() -> Unit
    ): ReceiveChannel<Intent> {
        val filter = IntentFilter().apply(configure)
        val channel = Channel<Intent>(capacity)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (context == null || intent == null) {
                    channel.close()

                    return
                }

                channel.trySend(intent)
            }
        }

        if (requireSelf) {
            service.registerReceiverCompat(receiver, filter, Permissions.RECEIVE_SELF_BROADCASTS, null)
        } else {
            service.registerReceiverCompat(receiver, filter)
        }

        receivers.add(receiver)

        return channel
    }

    suspend fun execute() {
        val moduleName = this.javaClass.simpleName

        try {
            Log.d("$moduleName: initialize")

            run()
        } catch (e: CancellationException) {
            // Normal shutdown (service stopping): must propagate.
            throw e
        } catch (e: Exception) {
            if (critical)
                throw CriticalModuleException(moduleName, e)

            // A non-critical module (notification, app list cache,
            // time zone, network observe, ...) failing must not kill the
            // whole service: log it and let just this module end (#5).
            Log.e("$moduleName: failed: ${e.message}, module stopped", e)
        } finally {
            withContext(NonCancellable) {
                // #101: unregister each receiver on its own — one
                // throwing (e.g. never registered) must not skip the
                // rest or mask the module's own failure.
                receivers.forEach {
                    try {
                        it.onReceive(null, null)

                        service.unregisterReceiver(it)
                    } catch (e: Exception) {
                        Log.w("$moduleName: unregister receiver failed: ${e.message}")
                    }
                }

                Log.d("$moduleName: destroyed")
            }
        }
    }

    protected abstract suspend fun run()
}