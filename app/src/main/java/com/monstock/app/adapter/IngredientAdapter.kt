package com.monstock.app.adapter

import android.graphics.Color
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.DiffUtil
import androidx.recyclerview.widget.RecyclerView
import com.monstock.app.databinding.ItemIngredientBinding
import com.monstock.app.model.Ingredient
import com.monstock.app.util.CurrencyFormatter
import com.monstock.app.util.TableZoom
import kotlin.math.abs

class IngredientAdapter(
    private var items: List<Ingredient>,
    private val onEdit: (Ingredient) -> Unit,
    private val onDelete: (Ingredient) -> Unit,
    private val onEditStockActuel: (Ingredient) -> Unit,
    private val onEditAchat: (Ingredient) -> Unit,
    private val onEditNouveauStock: (Ingredient) -> Unit,
    private val onRename: (Ingredient) -> Unit = {}
) : RecyclerView.Adapter<IngredientAdapter.VH>() {

    inner class VH(val binding: ItemIngredientBinding) : RecyclerView.ViewHolder(binding.root) {
        var appliedZoom = -1f
    }

    // Zoom de l'affichage (voir TableZoom) : appliqué aux lignes au fur et à mesure qu'elles s'affichent.
    var zoom: Float = 1f
        set(value) {
            if (field != value) {
                field = value
                notifyDataSetChanged()
            }
        }

    // Les mêmes montants reviennent souvent : on garde leur texte pour ne pas le recalculer à chaque affichage.
    private val fmtCache = HashMap<Double, String>()
    private fun fmt(v: Double): String {
        if (fmtCache.size > 3000) fmtCache.clear()
        return fmtCache.getOrPut(v) { CurrencyFormatter.format(v) }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemIngredientBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        val holder = VH(binding)
        // Les clics sont branchés une seule fois (plus fluide que de les recréer à chaque défilement).
        fun item(): Ingredient? = items.getOrNull(holder.bindingAdapterPosition)
        binding.tvName.setOnClickListener { item()?.let(onRename) }
        binding.tvStockActuel.setOnClickListener { item()?.let(onEditStockActuel) }
        binding.tvAchat.setOnClickListener { item()?.let(onEditAchat) }
        binding.tvNouveauStock.setOnClickListener { item()?.let(onEditNouveauStock) }
        binding.btnEdit.setOnClickListener { item()?.let(onEdit) }
        binding.btnDelete.setOnClickListener { item()?.let(onDelete) }
        return holder
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val ing = items[position]
        if (holder.appliedZoom != zoom) {
            TableZoom.apply(holder.binding.root as ViewGroup, zoom, 13f, 10f, 10f)
            holder.appliedZoom = zoom
        }
        holder.binding.tvName.text = ing.name
        holder.binding.tvStockActuel.text = fmt(ing.stockActuel)
        holder.binding.tvAchat.text = fmt(ing.achatDuJour)
        holder.binding.tvNouveauStock.text = fmt(ing.nouveauStock)

        // Chiffres = Nouveau stock - Stock actuel, calculé automatiquement comme dans Excel.
        val diff = ing.chiffreValue
        if (diff >= 0) {
            holder.binding.tvChiffres.text = "BNF ${fmt(diff)}"
            holder.binding.tvChiffres.setTextColor(Color.parseColor("#2E7D32"))
        } else {
            holder.binding.tvChiffres.text = "− ${fmt(abs(diff))}"
            holder.binding.tvChiffres.setTextColor(Color.parseColor("#C62828"))
        }
    }

    override fun getItemCount() = items.size

    /** Ne met à jour que les lignes qui ont changé (au lieu de tout redessiner à chaque modification). */
    fun updateData(newItems: List<Ingredient>) {
        val old = items
        val diff = DiffUtil.calculateDiff(object : DiffUtil.Callback() {
            override fun getOldListSize() = old.size
            override fun getNewListSize() = newItems.size
            override fun areItemsTheSame(o: Int, n: Int) = old[o].id == newItems[n].id
            override fun areContentsTheSame(o: Int, n: Int) = old[o] == newItems[n]
        })
        items = newItems
        diff.dispatchUpdatesTo(this)
    }
}
