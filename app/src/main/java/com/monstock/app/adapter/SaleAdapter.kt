package com.monstock.app.adapter

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.RecyclerView
import com.monstock.app.R
import com.monstock.app.databinding.ItemSaleBinding
import com.monstock.app.databinding.ItemSaleHeaderBinding
import com.monstock.app.util.CurrencyFormatter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val TYPE_HEADER = 0
private const val TYPE_ROW = 1

class SaleAdapter(
    private var items: List<SaleListItem>,
    private val onRowClick: (com.monstock.app.model.Sale) -> Unit = {}
) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

    inner class HeaderVH(val binding: ItemSaleHeaderBinding) : RecyclerView.ViewHolder(binding.root)
    inner class RowVH(val binding: ItemSaleBinding) : RecyclerView.ViewHolder(binding.root)

    override fun getItemViewType(position: Int) = when (items[position]) {
        is SaleListItem.Header -> TYPE_HEADER
        is SaleListItem.Row -> TYPE_ROW
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        return if (viewType == TYPE_HEADER) {
            HeaderVH(ItemSaleHeaderBinding.inflate(LayoutInflater.from(parent.context), parent, false))
        } else {
            RowVH(ItemSaleBinding.inflate(LayoutInflater.from(parent.context), parent, false))
        }
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        when (val item = items[position]) {
            is SaleListItem.Header -> {
                val h = holder as HeaderVH
                val colorRes = DAY_COLOR_PALETTE[item.colorIndex % DAY_COLOR_PALETTE.size]
                val color = ContextCompat.getColor(h.itemView.context, colorRes)
                h.binding.tvDateLabel.text = item.label
                h.binding.root.setCardBackgroundColor(color)
            }
            is SaleListItem.Row -> {
                val r = holder as RowVH
                val sale = item.sale
                val timeFmt = SimpleDateFormat("HH:mm", Locale.FRANCE)
                val context = r.itemView.context

                if (sale.members.size > 1) {
                    bindGroup(r, sale, timeFmt)
                } else {
                    // Les ventes issues d'une commande prise (⏰ -> Prendre) sont marquées ici.
                    r.binding.tvSaleName.text = if (sale.fromOrder) {
                        "${profilePrefix(sale.customerProfile)}${sale.productName} x${sale.quantity}  🕑 Commande"
                    } else {
                        "${profilePrefix(sale.customerProfile)}${sale.productName} x${sale.quantity}"
                    }

                    r.binding.tvSaleDetails.text = if (sale.fromOrder && sale.orderTimestamp > 0) {
                        "${CurrencyFormatter.format(sale.total)}  •  Commandé: ${timeFmt.format(Date(sale.orderTimestamp))}  •  Prise: ${timeFmt.format(Date(sale.timestamp))}${employeeSuffix(sale.employeeName)}${customerSuffix(sale)}"
                    } else {
                        "${CurrencyFormatter.format(sale.total)}  •  ${timeFmt.format(Date(sale.timestamp))}${employeeSuffix(sale.employeeName)}"
                    }
                    if (sale.customerName.isNotBlank()) {
                        r.binding.tvSaleDetails.text = r.binding.tvSaleDetails.text.toString().let { t ->
                            if (t.contains("🌐")) t else t + customerSuffix(sale)
                        }
                    }
                    if (sale.note.isNotBlank()) {
                        r.binding.tvSaleDetails.text = r.binding.tvSaleDetails.text.toString() + "\n📝 " + sale.note
                    }
                    if (sale.options.isNotBlank()) {
                        r.binding.tvSaleDetails.text = r.binding.tvSaleDetails.text.toString() + "\n   ↳ " + sale.options
                    }
                }
                r.binding.tvSalePayment.text = (if (sale.paid) "✅ " else "") + sale.paymentMethod
                r.binding.root.setOnClickListener { onRowClick(sale) }

                val colorRes = when (sale.paymentMethod) {
                    "Orange Money" -> R.color.orange_money
                    "Wave" -> R.color.wave
                    else -> R.color.cash
                }
                val color = ContextCompat.getColor(context, colorRes)
                r.binding.tvSalePayment.setTextColor(color)
                r.binding.viewPaymentDot.background.setTint(color)
            }
        }
    }

    override fun getItemCount() = items.size

    /** Carte « prises ensemble » : toutes les lignes, le total et les informations dans la même carte. */
    private fun bindGroup(r: RowVH, sale: com.monstock.app.model.Sale, timeFmt: SimpleDateFormat) {
        val articles = sale.members.sumOf { it.quantity }
        r.binding.tvSaleName.text = "🧾 $articles article(s)  •  ${CurrencyFormatter.format(sale.total)}" +
            if (sale.fromOrder) "  🕑 Commande" else ""
        val sb = StringBuilder()
        sale.members.sortedBy { it.timestamp }.forEach { m ->
            sb.append("• ${profilePrefix(m.customerProfile)}${m.productName} x${m.quantity} — ${CurrencyFormatter.format(m.total)}\n")
            if (m.options.isNotBlank()) sb.append("     ↳ ${m.options}\n")
        }
        val parts = mutableListOf<String>()
        if (sale.fromOrder && sale.orderTimestamp > 0) {
            parts.add("Commandé: ${timeFmt.format(Date(sale.orderTimestamp))}")
            parts.add("Prise: ${timeFmt.format(Date(sale.timestamp))}")
        } else {
            parts.add(timeFmt.format(Date(sale.timestamp)))
        }
        if (sale.employeeName.isNotBlank()) parts.add("👤 ${sale.employeeName}")
        if (sale.customerName.isNotBlank() || sale.customerPhone.isNotBlank()) {
            val phone = if (sale.customerPhone.isNotBlank()) " · ${sale.customerPhone}" else ""
            parts.add("🌐 ${sale.customerName}$phone")
        }
        sb.append(parts.joinToString("  •  "))
        if (sale.note.isNotBlank()) sb.append("\n📝 ${sale.note}")
        r.binding.tvSaleDetails.text = sb.toString()
    }

    private fun employeeSuffix(name: String) = if (name.isBlank()) "" else "  •  👤 $name"

    private fun profilePrefix(profile: String) = if (profile.isBlank()) "" else "$profile "

    fun updateData(newItems: List<SaleListItem>) {
        items = newItems
        notifyDataSetChanged()
    }
}

/** Pour une vente issue d'une commande en ligne : « 🌐 Nom · téléphone ». */
private fun customerSuffix(sale: com.monstock.app.model.Sale): String {
    if (sale.customerName.isBlank() && sale.customerPhone.isBlank()) return ""
    val phone = if (sale.customerPhone.isNotBlank()) " · ${sale.customerPhone}" else ""
    return "  •  🌐 ${sale.customerName}$phone"
}
