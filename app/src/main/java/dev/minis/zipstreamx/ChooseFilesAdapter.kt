package dev.minis.zipstreamx

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import dev.minis.zipstreamx.databinding.ItemChooseFileBinding

/** Checkbox list of archive entries with search and select-all/none. */
class ChooseFilesAdapter(
    val entries: List<Pair<String, Long>>,
    private val onChange: () -> Unit,
) : RecyclerView.Adapter<ChooseFilesAdapter.Holder>() {

    val selected: MutableSet<String> = entries.map { it.first }.toMutableSet()
    private var filtered: List<Pair<String, Long>> = entries

    class Holder(val binding: ItemChooseFileBinding) : RecyclerView.ViewHolder(binding.root)

    fun filter(query: String) {
        filtered = if (query.isBlank()) entries else entries.filter { it.first.contains(query, true) }
        notifyDataSetChanged()
    }

    fun selectAll() {
        filtered.forEach { selected.add(it.first) }
        notifyDataSetChanged()
        onChange()
    }

    fun selectNone() {
        filtered.forEach { selected.remove(it.first) }
        notifyDataSetChanged()
        onChange()
    }

    fun selectedSize(): Long = entries.filter { it.first in selected }.sumOf { it.second }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
        Holder(ItemChooseFileBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun getItemCount(): Int = filtered.size

    override fun onBindViewHolder(holder: Holder, position: Int) {
        val (name, size) = filtered[position]
        val b = holder.binding
        b.fileName.text = name
        b.fileSize.text = android.text.format.Formatter.formatFileSize(b.root.context, size)
        b.check.setOnCheckedChangeListener(null)
        b.check.isChecked = name in selected
        b.check.setOnCheckedChangeListener { _, checked ->
            if (checked) selected.add(name) else selected.remove(name)
            onChange()
        }
        b.root.setOnClickListener { b.check.isChecked = !b.check.isChecked }
    }
}
