package com.mitarsom.vpn.ui

import android.app.Activity
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.appcompat.app.AlertDialog
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.mitarsom.vpn.R
import com.mitarsom.vpn.data.Prefs
import com.mitarsom.vpn.data.Theming
import com.mitarsom.vpn.databinding.DialogThemesBinding
import com.mitarsom.vpn.databinding.ItemThemeBinding

/** Emoji-first palette chooser, opened from the header sticker. */
object ThemePicker {

    fun show(activity: Activity) {
        val binding = DialogThemesBinding.inflate(activity.layoutInflater)
        val dialog = AlertDialog.Builder(activity).setView(binding.root).setNegativeButton(R.string.close_ok, null).create()
        binding.rvThemes.layoutManager = GridLayoutManager(activity, 4)
        binding.rvThemes.adapter = ThemeAdapter(Theming.NAMES) { name ->
            Prefs.theme = name
            // Marks the choice as local so the bot's app_theme default cannot silently replace it.
            Prefs.themeLocked = true
            dialog.dismiss()
            activity.recreate()
        }
        binding.btnThemeAuto.isSelected = Prefs.theme.isBlank() || Prefs.theme.equals("aurora", true)
        binding.btnThemeAuto.setOnClickListener {
            Prefs.theme = "aurora"
            Prefs.themeLocked = true
            dialog.dismiss()
            activity.recreate()
        }
        dialog.show()
    }

    private class ThemeAdapter(val names: List<String>, val onPick: (String) -> Unit) :
        RecyclerView.Adapter<ThemeAdapter.Holder>() {

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
            Holder(ItemThemeBinding.inflate(LayoutInflater.from(parent.context), parent, false))

        override fun getItemCount() = names.size

        override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(names[position], onPick)

        class Holder(val item: ItemThemeBinding) : RecyclerView.ViewHolder(item.root) {
            fun bind(name: String, onPick: (String) -> Unit) {
                val ctx = item.root.context
                item.themeLabel.text = Theming.label(name)
                // The admin's own artwork for this palette wins; the built-in emoji is the fallback.
                Stickers.set(item.themeEmoji,
                    UiText.themeAsset(ctx, name, Theming.EMOJI[name] ?: "sticker.json"))
                item.themeEmoji.loop(true)
                item.themeEmoji.playAnimation()
                val active = Prefs.theme.equals(name, ignoreCase = true)
                item.themeChip.isSelected = active
                item.themeLabel.setTextColor(
                    Theming.attr(ctx, if (active) R.attr.appAccent else R.attr.appTextMuted, 0xFFFFFFFF.toInt())
                )
                item.root.setOnClickListener { onPick(name) }
            }
        }
    }
}
