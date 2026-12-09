package com.monstock.app.ui

import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.firebase.firestore.ListenerRegistration
import com.monstock.app.adapter.SaleAdapter
import com.monstock.app.adapter.SaleListItem
import com.monstock.app.databinding.FragmentSalesBinding
import com.monstock.app.model.Sale
import com.monstock.app.util.BackgroundPrefs
import com.monstock.app.util.CurrencyFormatter
import com.monstock.app.util.DayPrefs
import com.monstock.app.util.FirebaseRepo
import com.monstock.app.util.ShopPrefs
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class SalesFragment : Fragment() {
    private var salesRepo: FirebaseRepo? = null


    private var _binding: FragmentSalesBinding? = null
    private val binding get() = _binding!!
    private lateinit var adapter: SaleAdapter
    private var listener: ListenerRegistration? = null

    private val pickBackground = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri != null) {
            try {
                val bitmap = MediaStore.Images.Media.getBitmap(requireContext().contentResolver, uri)
                BackgroundPrefs.saveCustomBackground(requireContext(), "sales", bitmap)
                binding.ivBackground.setImageBitmap(bitmap)
            } catch (e: Exception) {
                // Ignoré : l'utilisateur peut réessayer
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSalesBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val shopCode = ShopPrefs.getShopCode(requireContext()) ?: return
        val repo = FirebaseRepo(shopCode)
        salesRepo = repo

        BackgroundPrefs.applyBackground(requireContext(), "sales", binding.ivBackground)
        binding.btnChangeBackground.setOnClickListener { pickBackground.launch("image/*") }

        adapter = SaleAdapter(emptyList(), onRowClick = { onSaleClicked(it) })
        binding.recyclerViewSales.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerViewSales.adapter = adapter

        listener = repo.listenSales { sales ->
            adapter.updateData(buildGroupedList(sales))
            binding.tvEmptySales.visibility = if (sales.isEmpty()) View.VISIBLE else View.GONE
        }
    }

    /**
     * Regroupe les ventes (déjà triées du plus récent au plus ancien) par "journée métier" :
     * l'intervalle entre deux appuis sur "Terminer la journée" (Rapports), pas le jour calendaire.
     * Les ventes plus anciennes que la toute première frontière enregistrée (avant que cette
     * fonctionnalité existe) retombent sur un regroupement par jour calendaire, en dernier recours.
     */
    private fun buildGroupedList(sales: List<Sale>): List<SaleListItem> {
        val boundaries = DayPrefs.getBoundaries(requireContext()) // du plus ancien au plus récent
        val currentDayStart = DayPrefs.getDayStart(requireContext())
        val dayFmt = SimpleDateFormat("EEEE dd/MM/yyyy", Locale.FRENCH)
        val timeFmt = SimpleDateFormat("HH:mm", Locale.FRENCH)
        val result = mutableListOf<SaleListItem>()

        var currentBucketKey: String? = null
        var colorIndex = -1

        for (sale in groupSales(sales)) {
            val bucketKey = bucketKeyFor(sale.timestamp, boundaries, currentDayStart)
            if (bucketKey != currentBucketKey) {
                currentBucketKey = bucketKey
                colorIndex++
                val bucketSales = sales.filter { bucketKeyFor(it.timestamp, boundaries, currentDayStart) == bucketKey }
                val total = bucketSales.sumOf { it.total }
                val label = when {
                    bucketKey == "current" ->
                        "Aujourd'hui — Total: ${CurrencyFormatter.format(total)}"
                    bucketKey.startsWith("closed:") -> {
                        val endMillis = bucketKey.removePrefix("closed:").toLong()
                        "Journée terminée à ${timeFmt.format(Date(endMillis))} le ${dayFmt.format(Date(endMillis)).replaceFirstChar { it.uppercase() }} — Total: ${CurrencyFormatter.format(total)}"
                    }
                    else -> {
                        // Ventes antérieures à la 1ère frontière enregistrée : repli sur le jour calendaire.
                        val label0 = dayFmt.format(Date(sale.timestamp)).replaceFirstChar { it.uppercase() }
                        "$label0 — Total: ${CurrencyFormatter.format(total)}"
                    }
                }
                result.add(SaleListItem.Header(label, colorIndex))
            }
            result.add(SaleListItem.Row(sale))
        }
        return result
    }

    /** Touche une vente issue d'une commande en ligne : envoyer « Prêt » (reçu) ou « prise en charge » au client. */
    private fun onSaleClicked(sale: Sale) {
        val repo = salesRepo ?: return
        val members = if (sale.members.size > 1) sale.members else listOf(sale)
        val online = members.firstOrNull { it.onlineId.isNotBlank() } ?: return
        val ctx = context ?: return
        val digits = sale.customerPhone.filter { it.isDigit() }
        val lines = members.map { com.monstock.app.util.ClientMessages.Line(it.quantity, it.productName, it.options, it.total) }
        val total = members.sumOf { it.total }
        val number = com.monstock.app.util.ClientMessages.orderNumber(online.onlineId, online.id)
        fun open(msg: String) {
            if (digits.length < 8) {
                android.widget.Toast.makeText(ctx, "Pas de numéro WhatsApp pour ce client", android.widget.Toast.LENGTH_LONG).show()
                return
            }
            try {
                startActivity(
                    android.content.Intent(
                        android.content.Intent.ACTION_VIEW,
                        android.net.Uri.parse("https://wa.me/$digits?text=" + android.net.Uri.encode(msg))
                    )
                )
            } catch (e: Exception) {
                android.widget.Toast.makeText(ctx, "WhatsApp introuvable sur ce téléphone", android.widget.Toast.LENGTH_LONG).show()
            }
        }
        androidx.appcompat.app.AlertDialog.Builder(ctx)
            .setTitle(sale.customerName.ifBlank { "Commande en ligne" })
            .setItems(arrayOf("📲 Prêt : envoyer le reçu au client", "✅ Envoyer « prise en charge »")) { _, i ->
                if (i == 0) {
                    repo.markSalesState(members, "ready")
                    open(
                        com.monstock.app.util.ClientMessages.ready(
                            sale.customerName, number,
                            if (sale.orderTimestamp > 0) sale.orderTimestamp else sale.timestamp,
                            lines, total, sale.paymentMethod, members.all { it.paid }, sale.note
                        )
                    )
                } else {
                    repo.markSalesState(members, "taken")
                    open(com.monstock.app.util.ClientMessages.taken(sale.customerName, number, lines, total))
                }
            }
            .setNegativeButton("Fermer", null)
            .show()
    }

    /**
     * Regroupe les ventes prises ENSEMBLE (même commande, ou même panier) en une seule carte.
     * Les ventes d'une même action sont enregistrées à quelques millisecondes d'écart, par le même
     * employé, avec le même paiement : on regroupe celles qui se suivent à moins de 5 secondes.
     * Pour une commande prise (⏰ -> Prendre), il faut en plus la même heure de commande.
     */
    private fun groupSales(sales: List<Sale>): List<Sale> {
        val groups = mutableListOf<MutableList<Sale>>()
        for (s in sales) {
            val last = groups.lastOrNull()?.lastOrNull()
            val together = last != null &&
                last.employeeName == s.employeeName &&
                last.paymentMethod == s.paymentMethod &&
                last.fromOrder == s.fromOrder &&
                (!s.fromOrder || last.orderTimestamp == s.orderTimestamp) &&
                kotlin.math.abs(last.timestamp - s.timestamp) <= 5000
            if (together) groups.last().add(s) else groups.add(mutableListOf(s))
        }
        return groups.map { g ->
            if (g.size == 1) g[0] else {
                val first = g[0]
                first.copy(
                    productName = "",
                    quantity = g.sumOf { it.quantity },
                    total = g.sumOf { it.total },
                    customerName = g.firstOrNull { it.customerName.isNotBlank() }?.customerName ?: "",
                    customerPhone = g.firstOrNull { it.customerPhone.isNotBlank() }?.customerPhone ?: "",
                    note = g.firstOrNull { it.note.isNotBlank() }?.note ?: "",
                    paid = g.all { it.paid },
                    members = g.reversed()
                )
            }
        }
    }

    /**
     * Détermine à quelle "journée métier" appartient une vente :
     * - "current" : après la dernière frontière (journée en cours, pas encore terminée)
     * - "closed:<timestamp>" : entre deux frontières, <timestamp> étant celle qui l'a clôturée
     * - "legacy:<jour calendaire>" : antérieure à toute frontière connue (avant cette fonctionnalité)
     */
    private fun bucketKeyFor(timestamp: Long, boundaries: List<Long>, currentDayStart: Long): String {
        if (timestamp >= currentDayStart) return "current"
        // Cherche la plus petite frontière strictement supérieure au timestamp : c'est elle qui a clôturé cette vente.
        val closingBoundary = boundaries.firstOrNull { it > timestamp }
        return if (closingBoundary != null) "closed:$closingBoundary" else "legacy:${timestamp / 86_400_000}"
    }

    override fun onDestroyView() {
        super.onDestroyView()
        listener?.remove()
        _binding = null
    }
}
