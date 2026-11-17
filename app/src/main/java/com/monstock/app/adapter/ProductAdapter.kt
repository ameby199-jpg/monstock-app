package com.monstock.app.adapter

import android.graphics.BitmapFactory
import android.util.Base64
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.monstock.app.R
import com.monstock.app.databinding.ItemProductBinding
import com.monstock.app.model.Product
import com.monstock.app.util.CardStylePrefs
import com.monstock.app.util.CurrencyFormatter

class ProductAdapter(
    private var items: List<Product>,
    private val onSell: (Product) -> Unit,
    private val onDelete: (Product) -> Unit,
    private val onPhoto: ((Product) -> Unit)? = null,
    private val onEdit: ((Product) -> Unit)? = null,
    private val onEditComposants: ((Product) -> Unit)? = null
) : RecyclerView.Adapter<ProductAdapter.VH>() {

    inner class VH(val binding: ItemProductBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemProductBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val product = items[position]
        val label = if (product.isDerived) "${product.name} 🧩" else product.name
        holder.binding.tvName.text = if (product.available) label else "⛔ $label"
        holder.binding.tvDetails.text = "Qté: ${product.quantity}  •  ${CurrencyFormatter.format(product.price)}"
        holder.binding.tvComposants.text = if (product.composants.isBlank()) {
            "Composants : appuyer pour renseigner"
        } else {
            "Composants : ${product.composants}"
        }
        if (onEditComposants != null) {
            holder.binding.tvComposants.setOnClickListener { onEditComposants.invoke(product) }
        }

        val context = holder.binding.root.context
        holder.binding.tvName.setTextColor(CardStylePrefs.getNameColor(context))
        holder.binding.tvDetails.setTextColor(CardStylePrefs.getPriceColor(context))

        val bitmap = decodePhoto(product.photoBase64)
        if (bitmap != null) {
            holder.binding.ivPhoto.setImageBitmap(bitmap)
        } else {
            holder.binding.ivPhoto.setImageResource(R.drawable.ic_product_placeholder)
        }

        // Le bouton sert maintenant à marquer la RUPTURE d'un produit (ou à le remettre DISPO).
        holder.binding.btnSell.text = if (product.available) "RUPTURE" else "DISPO"
        holder.binding.btnSell.backgroundTintList = android.content.res.ColorStateList.valueOf(
            android.graphics.Color.parseColor(if (product.available) "#E53935" else "#43A047")
        )
        holder.binding.root.alpha = if (product.available) 1f else 0.5f
        holder.binding.btnSell.setOnClickListener { onSell(product) }
        holder.binding.btnDelete.setOnClickListener { onDelete(product) }
        if (onPhoto != null) {
            holder.binding.ivPhoto.setOnClickListener { onPhoto.invoke(product) }
        }
        if (onEdit != null) {
            holder.binding.btnEdit.setOnClickListener { onEdit.invoke(product) }
        }
    }

    override fun getItemCount() = items.size

    fun updateData(newItems: List<Product>) {
        items = newItems
        notifyDataSetChanged()
    }

    /** Force le réaffichage (utilisé après un changement de couleur dans les réglages). */
    fun refresh() {
        notifyDataSetChanged()
    }

    private fun decodePhoto(base64: String) = try {
        if (base64.isEmpty()) null
        else {
            val bytes = Base64.decode(base64, Base64.DEFAULT)
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        }
    } catch (e: Exception) {
        null
    }
}
