package com.mitarsom.vpn.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.mitarsom.vpn.R
import com.mitarsom.vpn.data.ServerItem

class ServerAdapter(
    private val items: List<ServerItem>,
    private val onClick: (ServerItem) -> Unit
) : RecyclerView.Adapter<ServerAdapter.VH>() {

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val flag: TextView = v.findViewById(R.id.tvFlag)
        val name: TextView = v.findViewById(R.id.tvName)
        val proto: TextView = v.findViewById(R.id.tvProto)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_server, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        holder.flag.text = item.flag?.ifBlank { "🌐" } ?: "🌐"
        holder.name.text = item.name
        val country = item.country?.takeIf { it.isNotBlank() }?.let { " • $it" } ?: ""
        holder.proto.text = "${item.protocol}$country"
        holder.itemView.setOnClickListener { onClick(item) }
    }

    override fun getItemCount(): Int = items.size
}

