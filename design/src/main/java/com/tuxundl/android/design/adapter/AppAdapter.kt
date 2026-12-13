package com.tuxundl.android.design.adapter

import android.content.Context
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.tuxundl.android.design.databinding.AdapterAppBinding
import com.tuxundl.android.design.model.AppInfo
import com.tuxundl.android.design.util.AppIconCache
import com.tuxundl.android.design.util.layoutInflater
import com.tuxundl.android.design.util.root

class AppAdapter(
    private val context: Context,
    private val selected: MutableSet<String>,
) : RecyclerView.Adapter<AppAdapter.Holder>() {
    class Holder(val binding: AdapterAppBinding) : RecyclerView.ViewHolder(binding.root)

    var apps: List<AppInfo> = emptyList()

    fun rebindAll() {
        notifyItemRangeChanged(0, itemCount)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
        return Holder(
            AdapterAppBinding
                .inflate(context.layoutInflater, context.root, false)
        )
    }

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val current = apps[position]

        holder.binding.app = current
        // Row-lazy icon (bounded LruCache); AppInfo no longer
        // carries every installed app's Drawable.
        holder.binding.iconView.background =
            AppIconCache.load(context.packageManager, current.packageName)
        holder.binding.selected = current.packageName in selected
        holder.binding.root.setOnClickListener {
            if (holder.binding.selected) {
                selected.remove(current.packageName)
                holder.binding.selected = false
            } else {
                selected.add(current.packageName)
                holder.binding.selected = true
            }
        }
    }

    override fun getItemCount(): Int {
        return apps.size
    }
}