package com.steadyplayer.app

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.steadyplayer.app.databinding.ItemMediaBinding

/** One list line: either a folder or a media file. */
data class Row(
    /** Folder key or media Uri string; also used for the "now playing" highlight. */
    val key: String,
    val title: String,
    val subtitle: String,
    val trailing: String,
    val isFolder: Boolean,
)

class MediaAdapter(
    private val onClick: (position: Int) -> Unit,
) : RecyclerView.Adapter<MediaAdapter.Holder>() {

    var items: List<Row> = emptyList()
        set(value) {
            field = value
            notifyDataSetChanged()
        }

    /** Key of the row to highlight: the playing file, or the folder that contains it. */
    var playingKey: String? = null
        set(value) {
            if (field == value) return
            val old = field
            field = value
            items.forEachIndexed { i, r ->
                if (r.key == old || r.key == value) notifyItemChanged(i)
            }
        }

    inner class Holder(val b: ItemMediaBinding) : RecyclerView.ViewHolder(b.root) {
        init {
            b.root.setOnClickListener {
                val pos = bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) onClick(pos)
            }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int) =
        Holder(ItemMediaBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun getItemCount() = items.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val r = items[position]
        holder.b.icon.visibility = if (r.isFolder) View.VISIBLE else View.GONE
        holder.b.title.text = r.title
        holder.b.subtitle.text = r.subtitle
        holder.b.subtitle.visibility = if (r.subtitle.isEmpty()) View.GONE else View.VISIBLE
        holder.b.duration.text = r.trailing
        if (r.key == playingKey) {
            holder.b.root.setBackgroundColor(ContextCompat.getColor(holder.b.root.context, R.color.playing_highlight))
        } else {
            holder.b.root.setBackgroundResource(android.R.color.transparent)
        }
    }
}
