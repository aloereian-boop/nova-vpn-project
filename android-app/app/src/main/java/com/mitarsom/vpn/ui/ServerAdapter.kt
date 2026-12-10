package com.mitarsom.vpn.ui

import android.annotation.SuppressLint
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.mitarsom.vpn.R
import com.mitarsom.vpn.data.ServerItem
import com.mitarsom.vpn.data.Theming

class ServerAdapter(
    val items: List<ServerItem>,
    private val onClick: (ServerItem) -> Unit
) : RecyclerView.Adapter<ServerAdapter.VH>() {

    private val pings = HashMap<Int, Long>()
    private var showingPings = false

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val flag: TextView = v.findViewById(R.id.tvFlag)
        val name: TextView = v.findViewById(R.id.tvName)
        val proto: TextView = v.findViewById(R.id.tvProto)
        val ping: TextView = v.findViewById(R.id.tvPing)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_server, parent, false)
        return VH(v)
    }

    @SuppressLint("SetTextI18n")
    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        holder.flag.text = item.flag?.ifBlank { "🌐" } ?: "🌐"
        holder.name.text = item.name
        val country = item.country?.takeIf { it.isNotBlank() }?.let { " • $it" } ?: ""
        holder.proto.text = "${protoEmoji(item.protocol)} ${item.protocol}$country"
        holder.itemView.setOnClickListener { onClick(item) }

        holder.ping.visibility = if (showingPings) View.VISIBLE else View.GONE
        if (!showingPings) return
        val ctx = holder.itemView.context
        when (val ms = pings[item.id]) {
            null -> {
                holder.ping.text = ctx.getString(R.string.ping_pending)
                holder.ping.setTextColor(ContextCompat.getColor(ctx, R.color.white))
            }
            in 1..Long.MAX_VALUE -> {
                holder.ping.text = "${ms} ms"
                val ctx2 = holder.itemView.context
                val attr = when {
                    ms <= 120 -> R.attr.appSuccess
                    ms <= 350 -> R.attr.appAccent
                    else -> R.attr.appDanger
                }
                holder.ping.setTextColor(Theming.attr(ctx2, attr, 0xFFFFFFFF.toInt()))
            }
            else -> {
                holder.ping.text = ctx.getString(R.string.ping_dead)
                holder.ping.setTextColor(Theming.attr(ctx, R.attr.appDanger, 0xFFFF6B7A.toInt()))
            }
        }
    }

    override fun getItemCount(): Int = items.size

    /** Reveals the ping column; every row starts as "pending" until a result arrives. */
    fun beginPingCheck() {
        showingPings = true
        pings.clear()
        notifyDataSetChanged()
    }

    fun reportPing(id: Int, ms: Long) {
        pings[id] = ms
        val position = items.indexOfFirst { it.id == id }
        if (position >= 0) notifyItemChanged(position)
    }

    companion object {
        /** Every protocol gets its own glyph, matching the emoji-everywhere look of the menus. */
        fun protoEmoji(protocol: String?): String = when (protocol?.trim()?.lowercase()) {
            "vless" -> "🚀"
            "vmess" -> "🛰"
            "trojan" -> "🛡"
            "shadowsocks", "ss" -> "🧦"
            "wireguard", "wg" -> "⚡️"
            else -> "🌐"
        }
    }
}
