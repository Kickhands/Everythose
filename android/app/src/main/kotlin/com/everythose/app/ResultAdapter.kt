package com.everythose.app

import android.content.res.ColorStateList
import android.graphics.Color
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ImageView
import android.widget.TextView

/** Rows with a small badge (folder icon or file type), the name, and one quiet line of detail. */
class ResultAdapter : BaseAdapter() {

    /** True while showing a folder's contents; false for search results. */
    var browsing = false

    /** Whether the item with this star key is ticked in selection mode. */
    var isSelected: (String) -> Boolean = { false }

    var result: SearchResult? = null
        set(value) { field = value; notifyDataSetChanged() }

    override fun getCount() = result?.hits?.size ?: 0
    override fun getItem(position: Int): Any = position
    override fun getItemId(position: Int) = position.toLong()

    override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
        val view = convertView ?: LayoutInflater.from(parent.context).inflate(R.layout.item_file, parent, false)
        val r = result!!
        val snap = r.snapshotAt(position)
        val i = r.hits[position]
        val isDir = snap.dirs[i]
        val detail = r.details?.getOrNull(position) ?: when {
            browsing -> if (isDir) Format.date(snap.mtimes[i])
                else "${Format.size(snap.sizes[i])}  ·  ${Format.date(snap.mtimes[i])}"
            else -> {
                val where = if (snap.remote) Format.remoteFolderOf(snap.paths[i], Remote.server?.name?.lowercase() ?: "pc")
                    else Format.folderOf(snap.paths[i])
                if (isDir) where else "$where  ·  ${Format.size(snap.sizes[i])}"
            }
        }
        bind(view, snap, i, detail)
        markSelected(view, isSelected(Stars.keyOf(snap, i)))
        return view
    }

    companion object {
        private class Holder(v: View) {
            val icon: ImageView = v.findViewById(R.id.icon)
            val ext: TextView = v.findViewById(R.id.ext)
            val name: TextView = v.findViewById(R.id.name)
            val detail: TextView = v.findViewById(R.id.detail)
        }

        /** Fills an item_file row. Also used for the recent files on the home screen. */
        fun bind(view: View, snap: Snapshot, i: Int, detail: String) {
            val h = view.tag as? Holder ?: Holder(view).also { view.tag = it }
            val name = snap.names[i]
            val isDir = snap.dirs[i]
            h.name.text = if (Stars.has(Stars.keyOf(snap, i))) "$name  ★" else name
            h.icon.visibility = if (isDir) View.VISIBLE else View.GONE
            h.ext.visibility = if (isDir) View.GONE else View.VISIBLE
            if (!isDir) h.ext.text = typeLabel(name)
            h.detail.text = detail
            h.detail.visibility = if (detail.isEmpty()) View.GONE else View.VISIBLE
        }

        /** A ticked row: solid badge with a check mark, and a grey background. Call after [bind]. */
        private fun markSelected(view: View, on: Boolean) {
            val h = view.tag as Holder
            val c = view.context
            if (on) {
                h.icon.visibility = View.GONE
                h.ext.visibility = View.VISIBLE
                h.ext.text = "\u2713"
            }
            h.ext.textSize = if (on) 18f else 10f
            h.ext.setTextColor(c.getColor(if (on) R.color.bg else R.color.fg))
            (h.ext.parent as View).backgroundTintList =
                if (on) ColorStateList.valueOf(c.getColor(R.color.fg)) else null
            view.setBackgroundColor(if (on) c.getColor(R.color.surface) else Color.TRANSPARENT)
            view.stateDescription = if (on) "selected" else null
        }

        /** "report.pdf" → "PDF"; no extension → "—". */
        fun typeLabel(name: String): String {
            val dot = name.lastIndexOf('.')
            if (dot <= 0 || dot == name.length - 1) return "—"
            return name.substring(dot + 1).take(4).uppercase()
        }
    }
}
