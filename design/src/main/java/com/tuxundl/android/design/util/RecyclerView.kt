package com.tuxundl.android.design.util

import android.content.Context
import android.view.View
import androidx.core.view.children
import androidx.databinding.Observable
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.tuxundl.android.design.BR
import com.tuxundl.android.design.ui.Surface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.WeakHashMap
import kotlin.reflect.KMutableProperty0

/**
 * #236: one lock per adapter serialising every swap/patch of
 * that adapter's dataset. Callers are plain suspend functions
 * with no serialisation of their own (search-as-you-type,
 * profile/provider refreshes and the proxy page can all overlap
 * on the same adapter), and both operations compute on
 * Dispatchers.Default against a snapshot before dispatching on
 * Main: an interleaved second update made the first one's
 * diff/positions describe a list that no longer existed, which
 * RecyclerView reports as an inconsistency crash. Weak keys so
 * a discarded adapter does not leak its lock.
 */
private val datasetLocks = WeakHashMap<RecyclerView.Adapter<*>, Mutex>()

private fun RecyclerView.Adapter<*>.datasetLock(): Mutex =
    synchronized(datasetLocks) { datasetLocks.getOrPut(this) { Mutex() } }

fun RecyclerView.applyLinearAdapter(context: Context, adapter: RecyclerView.Adapter<*>) {
    this.layoutManager = LinearLayoutManager(context)
    this.adapter = adapter
}

suspend fun <H : RecyclerView.ViewHolder, T> RecyclerView.Adapter<H>.swapDataSet(
    property: KMutableProperty0<List<T>>,
    newDataset: List<T>,
    compareEquals: Boolean = true
) {
    // #236: hold the adapter's dataset lock across the
    // compare-on-Default and the dispatch-on-Main, so the list
    // compared is still the list being replaced.
    datasetLock().withLock {
        val ignore = withContext(Dispatchers.Default) {
            compareEquals && property.get() == newDataset
        }

        if (ignore) return

        withContext(Dispatchers.Main) {
            if (property.get().size == newDataset.size) {
                property.set(newDataset)

                notifyItemRangeChanged(0, newDataset.size)
            } else {
                notifyItemRangeRemoved(0, property.get().size)

                property.set(newDataset)

                notifyItemRangeInserted(0, newDataset.size)
            }
        }
    }
}

suspend fun <H : RecyclerView.ViewHolder, T> RecyclerView.Adapter<H>.patchDataSet(
    property: KMutableProperty0<List<T>>,
    newDataset: List<T>,
    detectMove: Boolean = false,
    id: (T) -> Any? = { it }
) {
    // #236: same serialisation as swapDataSet — the diff is
    // computed against property.get() on Default and dispatched
    // on Main; no other update of this adapter may land between
    // the two, or the diff positions stop matching the dataset.
    datasetLock().withLock {
        val result = withContext(Dispatchers.Default) {
            property.get().diffWith(newDataset, detectMove, id)
        }

        withContext(Dispatchers.Main) {
            property.set(newDataset)
            result.dispatchUpdatesTo(this@patchDataSet)
        }
    }
}

fun RecyclerView.invalidateChildren() {
    children.forEach {
        it.postInvalidate()
    }
}

fun RecyclerView.bindInsets(surface: Surface, top: Int = 0, bottom: Int = 0) {
    fun applyInsets() {
        val t = surface.insets.top + top
        val b = surface.insets.bottom + bottom

        setPaddingRelative(0, t, 0, b)
    }

    surface.addOnPropertyChangedCallback(object : Observable.OnPropertyChangedCallback() {
        override fun onPropertyChanged(sender: Observable?, propertyId: Int) {
            if (propertyId == BR.insets) {
                applyInsets()
            }
        }
    })

    applyInsets()
}

fun RecyclerView.addScrolledToBottomObserver(listener: (RecyclerView, Boolean) -> Unit) {
    val observer = object : RecyclerView.OnScrollListener() {
        override fun onScrollStateChanged(recyclerView: RecyclerView, newState: Int) {
            if (newState == RecyclerView.SCROLL_STATE_IDLE) {
                listener(this@addScrolledToBottomObserver, recyclerView.isBottom)
            }
        }
    }

    addOnScrollListener(observer)
}

val RecyclerView.firstVisibleView: View?
    get() {
        return when (val mgr = layoutManager) {
            is LinearLayoutManager ->
                mgr.findViewByPosition(mgr.findFirstVisibleItemPosition())
            else ->
                throw UnsupportedOperationException("unsupported manager: $mgr")
        }
    }

val RecyclerView.isTop: Boolean
    get() = computeHorizontalScrollOffset() == 0 && computeVerticalScrollOffset() == 0

val RecyclerView.isBottom: Boolean
    get() {
        return when (val mgr = layoutManager) {
            is GridLayoutManager -> {
                mgr.findFirstVisibleItemPosition() != 0 &&
                        mgr.findLastVisibleItemPosition() == adapter!!.itemCount - 1
            }
            else -> {
                throw UnsupportedOperationException("unsupported layout manager")
            }
        }
    }