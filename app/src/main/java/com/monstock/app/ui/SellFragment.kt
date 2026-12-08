package com.monstock.app.ui

import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.firebase.firestore.ListenerRegistration
import com.monstock.app.R
import com.monstock.app.adapter.OrderAdapter
import com.monstock.app.adapter.SellProductAdapter
import com.monstock.app.databinding.DialogCartBinding
import com.monstock.app.databinding.DialogColorPickerBinding
import com.monstock.app.databinding.DialogOrdersBinding
import com.monstock.app.databinding.DialogSellBinding
import com.monstock.app.databinding.DialogSettingsBinding
import com.monstock.app.databinding.DialogThemePickerBinding
import com.monstock.app.databinding.FragmentSellBinding
import com.monstock.app.OnlineOrderService
import com.monstock.app.model.OnlineOrder
import com.monstock.app.model.clientKey
import com.monstock.app.model.Order
import com.monstock.app.model.OrderLine
import com.monstock.app.model.Product
import com.monstock.app.model.Sale
import com.monstock.app.util.BackgroundPrefs
import com.monstock.app.util.Brand
import com.monstock.app.util.CardStylePrefs
import com.monstock.app.util.CurrencyFormatter
import com.monstock.app.util.EmployeeSession
import com.monstock.app.util.FirebaseRepo
import com.monstock.app.util.OrderButtonPrefs
import com.monstock.app.util.SecureLogin
import com.monstock.app.util.ShopPrefs
import com.monstock.app.util.ThemePrefs

class SellFragment : Fragment() {

    private var _binding: FragmentSellBinding? = null
    private val binding get() = _binding!!
    private lateinit var repo: FirebaseRepo
    private lateinit var adapter: SellProductAdapter
    private var productsListener: ListenerRegistration? = null
    private var salesListener: ListenerRegistration? = null
    private var ordersListener: ListenerRegistration? = null

    private var latestProducts: List<Product> = emptyList()
    private var salesCountByProductId: Map<String, Long> = emptyMap()
    private var latestOrders: List<Order> = emptyList()

    // Commandes en ligne (lien WhatsApp) : actif seulement après activation dans Réglages.
    private var publicId: String? = null
    private var onlineListener: ListenerRegistration? = null
    private var latestOnline: List<OnlineOrder> = emptyList()
    private val importingOnline = mutableSetOf<String>()
    private var clientsListener: ListenerRegistration? = null
    private var configListener: ListenerRegistration? = null
    private var blockedKeys: Set<String> = emptySet()
    private var shopOpen = true
    private var shopMessage = ""

    // Index alphabétique : (lettre, position du premier produit de cette lettre dans la grille affichée).
    private var alphaPositions: List<Pair<String, Int>> = emptyList()
    private val alphaPalette = listOf(
        "#FF5252", "#FFAB40", "#FFEB3B", "#69F0AE", "#40C4FF",
        "#B388FF", "#FF80AB", "#18FFFF", "#B2FF59", "#FF9E80"
    )
    private fun alphaColor(i: Int): Int = Color.parseColor(alphaPalette[i % alphaPalette.size])

    // Panier en cours de construction : plusieurs produits peuvent être ajoutés avant de
    // valider la commande en une seule fois.
    private val draftCart = mutableListOf<OrderLine>()

    // Tant que la fenêtre des commandes en attente est ouverte, on la tient à jour en direct.
    private var ordersDialogAdapter: OrderAdapter? = null

    private val askNotifPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val pickBackground = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri != null) {
            try {
                val bitmap = MediaStore.Images.Media.getBitmap(requireContext().contentResolver, uri)
                BackgroundPrefs.saveCustomBackground(requireContext(), "home", bitmap)
                binding.ivBackground.setImageBitmap(bitmap)
            } catch (e: Exception) {
                // Ignoré : l'utilisateur peut réessayer
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = FragmentSellBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val shopCode = ShopPrefs.getShopCode(requireContext()) ?: return
        repo = FirebaseRepo(shopCode)

        BackgroundPrefs.applyBackground(requireContext(), "home", binding.ivBackground)
        binding.cardOrders.setCardBackgroundColor(OrderButtonPrefs.getColor(requireContext()))
        binding.btnSettings.setOnClickListener { showSettingsDialog() }
        binding.btnValidateCart.setOnClickListener { showCartDialog() }
        updateCartButton()

        adapter = SellProductAdapter(emptyList()) { product ->
            if (!product.available) {
                android.widget.Toast.makeText(requireContext(), "⛔ ${product.name} est en rupture", android.widget.Toast.LENGTH_SHORT).show()
            } else {
                showSellDialog(product)
            }
        }
        binding.recyclerView.layoutManager = GridLayoutManager(requireContext(), 2)
        binding.recyclerView.adapter = adapter
        setupAlphaIndexTouch()

        productsListener = repo.listenProducts { products ->
            latestProducts = products
            refreshList()
            publicId?.let { repo.syncCatalog(it, products) }
            processOnlineOrders()
        }
        clientsListener = repo.listenClients { list ->
            blockedKeys = list.filter { it.blocked }.map { clientKey(it.phone) }.filter { it.isNotBlank() }.toSet()
            processOnlineOrders()
        }
        repo.getPublicId { pid -> if (pid != null && _binding != null) startOnlineOrders(pid) }
        salesListener = repo.listenSales { sales ->
            salesCountByProductId = sales.groupBy { it.productId }.mapValues { (_, list) -> list.sumOf { it.quantity } }
            refreshList()
        }

        binding.btnOrders.setOnClickListener { showOrdersDialog() }
        ordersListener = repo.listenOrders { orders ->
            latestOrders = orders
            if (orders.isEmpty()) {
                binding.tvOrdersBadge.visibility = View.GONE
            } else {
                binding.tvOrdersBadge.visibility = View.VISIBLE
                binding.tvOrdersBadge.text = orders.size.toString()
            }
            // Si la fenêtre des commandes est ouverte, on la met à jour tout de suite
            // (sinon une commande "prise" ou "annulée" restait affichée jusqu'à réouverture).
            ordersDialogAdapter?.updateData(orders)
        }
    }

    /** Les produits les plus vendus apparaissent en premier ; les jamais vendus restent en bas. */
    private fun refreshList() {
        val inStock = latestProducts.filter { it.quantity > 0 }
        val sorted = inStock.sortedWith(
            compareByDescending<Product> { salesCountByProductId[it.id] ?: 0L }
                .thenBy { it.name.lowercase() }
        )
        adapter.updateData(sorted)
        binding.tvEmpty.visibility = if (sorted.isEmpty()) View.VISIBLE else View.GONE
        updateAlphaIndex(sorted)
    }

    /** Première lettre du nom, sans accent et en majuscule ("Norvège" -> "N", "épices" -> "E"). */
    private fun initialOf(name: String): String {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return "#"
        val decomposed = java.text.Normalizer.normalize(trimmed.substring(0, 1), java.text.Normalizer.Form.NFD)
        val c = decomposed.firstOrNull { it.isLetterOrDigit() } ?: return "#"
        return c.uppercaseChar().toString()
    }

    /**
     * Raccourcis à droite de la grille : seulement les lettres par lesquelles commencent les produits
     * (pas de A à Z complet). Toucher ou glisser le doigt sur une lettre saute au premier produit
     * qui commence par cette lettre.
     */
    private fun updateAlphaIndex(sorted: List<Product>) {
        val firstPositions = linkedMapOf<String, Int>()
        sorted.forEachIndexed { index, product ->
            val letter = initialOf(product.name)
            if (!firstPositions.containsKey(letter)) firstPositions[letter] = index
        }
        alphaPositions = firstPositions.entries.sortedBy { it.key }.map { it.key to it.value }

        val strip = binding.llAlphaIndex
        strip.removeAllViews()
        if (alphaPositions.size < 2) {
            strip.visibility = View.GONE
            return
        }
        val density = resources.displayMetrics.density
        // Beaucoup de lettres : on réduit un peu la taille pour que la bande tienne à l'écran.
        val letterSize = if (alphaPositions.size > 14) 12f else 16f
        val letterPad = if (alphaPositions.size > 14) 2 else 5
        alphaPositions.forEachIndexed { i, (letter, _) ->
            strip.addView(TextView(requireContext()).apply {
                text = letter
                textSize = letterSize
                gravity = android.view.Gravity.CENTER
                setTextColor(alphaColor(i))
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                )
                setPadding(0, (letterPad * density).toInt(), 0, (letterPad * density).toInt())
            })
        }
        strip.visibility = View.VISIBLE
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    private fun setupAlphaIndexTouch() {
        val strip = binding.llAlphaIndex
        strip.setOnTouchListener { v, event ->
            if (alphaPositions.isEmpty()) return@setOnTouchListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    val height = v.height.toFloat().coerceAtLeast(1f)
                    val index = ((event.y / height) * alphaPositions.size).toInt()
                        .coerceIn(0, alphaPositions.size - 1)
                    val (letter, position) = alphaPositions[index]
                    (binding.recyclerView.layoutManager as? GridLayoutManager)
                        ?.scrollToPositionWithOffset(position, 0)
                    binding.tvAlphaBubble.text = letter
                    binding.tvAlphaBubble.backgroundTintList =
                        android.content.res.ColorStateList.valueOf(alphaColor(index))
                    binding.tvAlphaBubble.visibility = View.VISIBLE
                    for (i in 0 until strip.childCount) {
                        (strip.getChildAt(i) as? TextView)?.apply {
                            setTextColor(if (i == index) Color.WHITE else alphaColor(i))
                            textSize = if (i == index) 22f else (if (alphaPositions.size > 14) 12f else 16f)
                        }
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    binding.tvAlphaBubble.visibility = View.GONE
                    for (i in 0 until strip.childCount) {
                        (strip.getChildAt(i) as? TextView)?.apply {
                            setTextColor(alphaColor(i))
                            textSize = if (alphaPositions.size > 14) 12f else 16f
                        }
                    }
                    true
                }
                else -> false
            }
        }
    }

    private fun updateCartButton() {
        if (draftCart.isEmpty()) {
            binding.btnValidateCart.visibility = View.GONE
        } else {
            val total = draftCart.sumOf { it.unitPrice * it.quantity }
            binding.btnValidateCart.text = "🛒 Valider (${draftCart.size}) — ${CurrencyFormatter.format(total)}"
            binding.btnValidateCart.visibility = View.VISIBLE
        }
    }

    /**
     * Fenêtre de vente d'un produit. Le gros bouton ✅ VENDRE conclut la vente tout de suite.
     * Deux façons de le mettre en attente plutôt que de le vendre tout de suite :
     * - 🕑 Commande : ce produit seul est envoyé directement dans la liste d'attente ⏰.
     * - 🛒 Panier : ce produit rejoint le panier en cours, pour former une commande à plusieurs
     *   produits une fois que le client a fini de choisir (bouton 🛒 flottant en bas).
     */
    private fun showSellDialog(product: Product) {
        val dialogBinding = DialogSellBinding.inflate(layoutInflater)
        dialogBinding.tvAvailableStock.text = "En stock : ${product.quantity} unité(s)"
        dialogBinding.tvUnitPrice.text = "Prix unitaire : ${CurrencyFormatter.format(product.price)}"
        dialogBinding.etQuantitySold.setText("1")

        // Profil client : 👨 sélectionné par défaut, l'utilisateur peut choisir un autre avant de valider.
        var selectedProfile = "👨🏿"
        val profileViews = listOf(
            dialogBinding.tvProfileMan, dialogBinding.tvProfileWoman,
            dialogBinding.tvProfileBoy, dialogBinding.tvProfileGirl
        )
        fun selectProfile(view: android.widget.TextView) {
            selectedProfile = view.text.toString()
            profileViews.forEach { it.background = if (it == view) ContextCompat.getDrawable(requireContext(), R.drawable.bg_profile_selected) else null }
        }
        profileViews.forEach { view -> view.setOnClickListener { selectProfile(view) } }

        // Produits dérivés (suppléments) : on peut les parcourir et les ajouter ici, sans quitter la
        // fenêtre ni passer par le panier. Touche = +1 (dans la limite du stock), appui long = retirer.
        val derivedCounts = mutableMapOf<String, Long>()
        // Tous les articles ajoutables en plus du produit principal : dérivés ET produits normaux,
        // rangés dans deux onglets (🧩 Dérivés / 🛍️ Produits), avec les mêmes quantités partagées.
        val derivedProducts = latestProducts
            .filter { it.quantity > 0 && it.available && it.id != product.id }
            .sortedBy { it.name.lowercase() }
        var showDerivedTab = true

        fun derivedTotal(): Double = derivedProducts.sumOf { (derivedCounts[it.id] ?: 0L) * it.price }

        fun updateTotal() {
            val qty = dialogBinding.etQuantitySold.text.toString().toLongOrNull() ?: 0L
            dialogBinding.tvTotalPrice.text = "Total : ${CurrencyFormatter.format(qty * product.price + derivedTotal())}"
        }
        updateTotal()

        val density = resources.displayMetrics.density
        fun styleDerivedRow(row: TextView, item: Product) {
            val count = derivedCounts[item.id] ?: 0L
            val label = if (count > 0) "✓ ×$count  ${item.name}" else item.name
            row.text = "$label\n${CurrencyFormatter.format(item.price)}"
            row.setBackgroundColor(Color.parseColor(if (count > 0) "#554CAF50" else "#22FFFFFF"))
        }
        fun renderExtrasList() {
            val list = dialogBinding.llDerivedList
            list.removeAllViews()
            val selectedColor = Color.parseColor("#554CAF50")
            dialogBinding.tvTabDerived.setBackgroundColor(if (showDerivedTab) selectedColor else Color.parseColor("#22FFFFFF"))
            dialogBinding.tvTabOthers.setBackgroundColor(if (!showDerivedTab) selectedColor else Color.parseColor("#22FFFFFF"))
            val shown = derivedProducts.filter { it.isDerived == showDerivedTab }
            if (shown.isEmpty()) {
                list.addView(TextView(requireContext()).apply {
                    text = if (showDerivedTab)
                        "Aucun dérivé pour l'instant. Coche « Dérivé » sur un produit dans Stock."
                    else "Aucun autre produit en stock."
                    textSize = 10f
                    setTextColor(Color.parseColor("#9E9E9E"))
                })
                return
            }
            shown.forEach { item ->
                val row = TextView(requireContext()).apply {
                    textSize = 12f
                    setPadding((8 * density).toInt(), (6 * density).toInt(), (8 * density).toInt(), (6 * density).toInt())
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = (4 * density).toInt() }
                }
                styleDerivedRow(row, item)
                row.setOnClickListener {
                    val current = derivedCounts[item.id] ?: 0L
                    if (current < item.quantity) {
                        derivedCounts[item.id] = current + 1
                        styleDerivedRow(row, item)
                        updateTotal()
                    } else {
                        android.widget.Toast.makeText(requireContext(), "Stock maximum atteint pour ${item.name}", android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
                row.setOnLongClickListener {
                    derivedCounts.remove(item.id)
                    styleDerivedRow(row, item)
                    updateTotal()
                    true
                }
                list.addView(row)
            }
        }
        dialogBinding.tvTabDerived.setOnClickListener { showDerivedTab = true; renderExtrasList() }
        dialogBinding.tvTabOthers.setOnClickListener { showDerivedTab = false; renderExtrasList() }
        // Au départ : l'onglet Dérivés, sauf s'il est vide et qu'il y a d'autres produits.
        if (derivedProducts.none { it.isDerived } && derivedProducts.isNotEmpty()) showDerivedTab = false
        renderExtrasList()

        dialogBinding.btnMinus.setOnClickListener {
            val current = dialogBinding.etQuantitySold.text.toString().toLongOrNull() ?: 1L
            if (current > 1) dialogBinding.etQuantitySold.setText((current - 1).toString())
        }
        dialogBinding.btnPlus.setOnClickListener {
            val current = dialogBinding.etQuantitySold.text.toString().toLongOrNull() ?: 0L
            if (current < product.quantity) dialogBinding.etQuantitySold.setText((current + 1).toString())
        }
        dialogBinding.etQuantitySold.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) { updateTotal() }
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })

        val dialog = AlertDialog.Builder(requireContext())
            .setTitle("Vendre : ${product.name}")
            .setView(dialogBinding.root)
            .setNegativeButton(R.string.cancel, null)
            .create()

        fun currentPaymentMethod(): String = when (dialogBinding.rgPayment.checkedRadioButtonId) {
            dialogBinding.rbOrangeMoney.id -> "Orange Money"
            dialogBinding.rbWave.id -> "Wave"
            else -> "Espèces"
        }

        fun derivedLines(): List<OrderLine> = derivedProducts.mapNotNull { item ->
            val count = derivedCounts[item.id] ?: 0L
            if (count > 0) OrderLine(item.id, item.name, count, item.price, item.costPrice, selectedProfile, currentPaymentMethod()) else null
        }
        fun extrasLabel(): String {
            val n = derivedCounts.values.sum()
            return if (n > 0) " + $n article(s) en plus" else ""
        }

        dialogBinding.btnSellNow.setOnClickListener {
            val qtySold = dialogBinding.etQuantitySold.text.toString().toLongOrNull() ?: 0L
            val paymentMethod = currentPaymentMethod()
            if (qtySold in 1..product.quantity) {
                val employee = EmployeeSession.getCurrentName(requireContext())
                val onSaleError: (String) -> Unit = { msg ->
                    android.widget.Toast.makeText(requireContext(), msg, android.widget.Toast.LENGTH_LONG).show()
                }
                repo.recordSale(
                    product, qtySold, paymentMethod,
                    employeeName = employee,
                    customerProfile = selectedProfile,
                    onError = onSaleError
                )
                // Chaque dérivé sélectionné est vendu avec le même client, le même paiement et le même employé.
                derivedProducts.forEach { item ->
                    val count = derivedCounts[item.id] ?: 0L
                    if (count in 1..item.quantity) {
                        repo.recordSale(
                            item, count, paymentMethod,
                            employeeName = employee,
                            customerProfile = selectedProfile,
                            onError = onSaleError
                        )
                    }
                }
                android.widget.Toast.makeText(
                    requireContext(),
                    "✅ Vente réussie : ${product.name} x$qtySold${extrasLabel()}",
                    android.widget.Toast.LENGTH_LONG
                ).show()
                dialog.dismiss()
            }
        }

        // Commande simple : un seul produit, envoyé directement dans la liste d'attente ⏰.
        dialogBinding.btnOrderSingle.setOnClickListener {
            val qty = dialogBinding.etQuantitySold.text.toString().toLongOrNull() ?: 0L
            if (qty in 1..product.quantity) {
                repo.addOrder(
                    listOf(OrderLine(product.id, product.name, qty, product.price, product.costPrice, selectedProfile, currentPaymentMethod())) + derivedLines(),
                    onError = { msg ->
                        android.widget.Toast.makeText(requireContext(), msg, android.widget.Toast.LENGTH_LONG).show()
                    },
                    onSuccess = {
                        android.widget.Toast.makeText(
                            requireContext(),
                            "✅ Commande enregistrée : ${product.name} x$qty${extrasLabel()}",
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                    }
                )
                dialog.dismiss()
            }
        }

        // Panier : ce produit rejoint une commande à plusieurs produits, à valider plus tard.
        dialogBinding.btnAddToCart.setOnClickListener {
            val qty = dialogBinding.etQuantitySold.text.toString().toLongOrNull() ?: 0L
            if (qty in 1..product.quantity) {
                draftCart.add(OrderLine(product.id, product.name, qty, product.price, product.costPrice, selectedProfile, currentPaymentMethod()))
                draftCart.addAll(derivedLines())
                updateCartButton()
                android.widget.Toast.makeText(
                    requireContext(),
                    "🛒 Ajouté au panier : ${product.name} x$qty${extrasLabel()}",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
                dialog.dismiss()
            }
        }

        dialog.show()
    }

    /** Résumé du panier en cours : un ou plusieurs produits, à valider en une seule commande. */
    private fun showCartDialog() {
        val dialogBinding = DialogCartBinding.inflate(layoutInflater)
        dialogBinding.llCartItems.removeAllViews()
        draftCart.forEach { line ->
            val row = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            val nameView = TextView(requireContext()).apply {
                text = "${line.productName} x${line.quantity}"
                textSize = 15f
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val priceView = TextView(requireContext()).apply {
                text = CurrencyFormatter.format(line.unitPrice * line.quantity)
                textSize = 15f
                setTextColor(Color.parseColor("#666666"))
            }
            row.addView(nameView)
            row.addView(priceView)
            dialogBinding.llCartItems.addView(row)
        }
        val total = draftCart.sumOf { it.unitPrice * it.quantity }
        dialogBinding.tvCartTotal.text = "Total : ${CurrencyFormatter.format(total)}"

        AlertDialog.Builder(requireContext())
            .setTitle("Commande en cours")
            .setView(dialogBinding.root)
            .setPositiveButton("Valider la commande") { _, _ ->
                val itemsToSend = draftCart.toList()
                repo.addOrder(
                    itemsToSend,
                    onError = { msg ->
                        android.widget.Toast.makeText(requireContext(), msg, android.widget.Toast.LENGTH_LONG).show()
                    },
                    onSuccess = {
                        android.widget.Toast.makeText(
                            requireContext(),
                            "✅ Commande envoyée (${itemsToSend.size} article(s))",
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                    }
                )
                draftCart.clear()
                updateCartButton()
            }
            .setNegativeButton("Vider le panier") { _, _ ->
                draftCart.clear()
                updateCartButton()
            }
            .setNeutralButton("Continuer les achats", null)
            .show()
    }

    private fun showOrdersDialog() {
        val dialogBinding = DialogOrdersBinding.inflate(layoutInflater)
        val ordersAdapter = OrderAdapter(
            latestOrders,
            onPay = { order, action -> handlePayAction(order, action) },
            onReady = { order ->
                repo.markOrderReady(order)
                val digits = order.customerPhone.filter { it.isDigit() }
                val msg = buildReceipt(order)
                if (digits.length >= 8) {
                    try {
                        startActivity(
                            android.content.Intent(
                                android.content.Intent.ACTION_VIEW,
                                Uri.parse("https://wa.me/$digits?text=" + Uri.encode(msg))
                            )
                        )
                    } catch (e: Exception) {
                        android.widget.Toast.makeText(requireContext(), "WhatsApp introuvable sur ce téléphone", android.widget.Toast.LENGTH_LONG).show()
                    }
                } else {
                    android.widget.Toast.makeText(requireContext(), "✅ Marquée prête (pas de numéro WhatsApp)", android.widget.Toast.LENGTH_LONG).show()
                }
            },
            onCancel = { order ->
                repo.setOnlineStatus(order, "cancelled")
                repo.cancelOrder(order.id) { msg ->
                    android.widget.Toast.makeText(requireContext(), msg, android.widget.Toast.LENGTH_LONG).show()
                }
                android.widget.Toast.makeText(
                    requireContext(),
                    "✅ Commande annulée",
                    android.widget.Toast.LENGTH_SHORT
                ).show()
            },
            onTake = { order ->
                // Les quantités viennent des données déjà en mémoire (pas d'appel réseau) :
                // ça marche donc même sans connexion, et la commande disparaît tout de suite.
                val quantities = order.items.associate { line ->
                    line.productId to (latestProducts.firstOrNull { it.id == line.productId }?.quantity ?: 0L)
                }
                repo.takeOrder(
                    order, quantities,
                    employeeName = EmployeeSession.getCurrentName(requireContext()),
                    onError = { msg ->
                        android.widget.Toast.makeText(requireContext(), msg, android.widget.Toast.LENGTH_LONG).show()
                    },
                    onSuccess = {
                        val summary = order.items.joinToString(", ") { "${it.productName} x${it.quantity}" }
                        android.widget.Toast.makeText(
                            requireContext(),
                            "✅ Achat réalisé : $summary",
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                        // Commande en ligne : le client reçoit « prise en charge » (WhatsApp prêt à envoyer).
                        val digits = order.customerPhone.filter { it.isDigit() }
                        if (order.source == "web" && digits.length >= 8) {
                            val lines = order.items.map {
                                com.monstock.app.util.ClientMessages.Line(it.quantity, it.productName, it.options, it.unitPrice * it.quantity)
                            }
                            val msg = com.monstock.app.util.ClientMessages.taken(
                                order.customerName,
                                com.monstock.app.util.ClientMessages.orderNumber(order.onlineId, order.id),
                                lines, orderTotal(order)
                            )
                            try {
                                startActivity(
                                    android.content.Intent(
                                        android.content.Intent.ACTION_VIEW,
                                        Uri.parse("https://wa.me/$digits?text=" + Uri.encode(msg))
                                    )
                                )
                            } catch (e: Exception) { /* WhatsApp introuvable */ }
                        }
                    }
                )
            }
        )
        ordersDialogAdapter = ordersAdapter
        dialogBinding.recyclerViewOrders.layoutManager = LinearLayoutManager(requireContext())
        dialogBinding.recyclerViewOrders.adapter = ordersAdapter
        dialogBinding.tvOrdersEmpty.visibility = if (latestOrders.isEmpty()) View.VISIBLE else View.GONE

        val dialog = AlertDialog.Builder(requireContext())
            .setTitle("Commandes en attente")
            .setView(dialogBinding.root)
            .setNegativeButton("Fermer", null)
            .create()
        dialog.setOnDismissListener { ordersDialogAdapter = null }
        dialog.show()
    }


    // ---------- Commandes en ligne ----------

    private fun startOnlineOrders(pid: String) {
        if (publicId == pid && onlineListener != null) return
        publicId = pid
        if (latestProducts.isNotEmpty()) repo.syncCatalog(pid, latestProducts)
        onlineListener?.remove()
        onlineListener = repo.listenOnlineOrders(pid) { list ->
            latestOnline = list
            processOnlineOrders()
        }
        configListener?.remove()
        configListener = repo.listenShopConfig(pid) { cfg ->
            shopOpen = cfg.open
            if (cfg.message.isNotBlank()) shopMessage = cfg.message
        }
        // Notifications même app fermée : service d'arrière-plan (sauf si l'utilisateur l'a arrêté).
        requestNotifPermissionIfNeeded()
        context?.let { OnlineOrderService.start(it.applicationContext, pid, false) }
    }

    private fun requestNotifPermissionIfNeeded() {
        val ctx = context ?: return
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            askNotifPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    // ---------- Paiement à distance avec « Envoi de lien » de Wave Business ----------

    private fun orderTotal(order: Order): Double = order.items.sumOf { it.unitPrice * it.quantity }

    private fun handlePayAction(order: Order, action: String) {
        val ctx = context ?: return
        when (action) {
            "open" -> {
                // 1) le montant exact est copié ; 2) Wave Business s'ouvre : « Envoi de lien », coller le montant.
                val total = orderTotal(order).toLong()
                val cm = ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                cm.setPrimaryClip(android.content.ClipData.newPlainText("total", total.toString()))
                val opened = openWaveBusiness()
                android.widget.Toast.makeText(
                    ctx,
                    (if (opened) "" else "Ouvre Wave Business. ") +
                        "Montant ${CurrencyFormatter.format(total.toDouble())} copié : dans « Envoi de lien », colle-le. Puis copie le lien créé et reviens ici.",
                    android.widget.Toast.LENGTH_LONG
                ).show()
            }
            "send" -> {
                // Le lien copié dans Wave Business est repris dans un message WhatsApp avec le récapitulatif.
                val cm = ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                val clip = cm.primaryClip
                val text = if (clip != null && clip.itemCount > 0) clip.getItemAt(0).coerceToText(ctx).toString() else ""
                val link = Regex("https?://\\S*wave\\.com\\S*").find(text)?.value
                val digits = order.customerPhone.filter { it.isDigit() }
                if (link == null) {
                    android.widget.Toast.makeText(
                        ctx, "Copie d'abord le lien de paiement créé dans Wave Business (« Envoi de lien »), puis reviens ici.",
                        android.widget.Toast.LENGTH_LONG
                    ).show()
                } else if (digits.length < 8) {
                    android.widget.Toast.makeText(ctx, "Pas de numéro WhatsApp pour ce client.", android.widget.Toast.LENGTH_LONG).show()
                } else {
                    val msg = buildPayMessage(order, link)
                    try {
                        startActivity(
                            android.content.Intent(
                                android.content.Intent.ACTION_VIEW,
                                Uri.parse("https://wa.me/$digits?text=" + Uri.encode(msg))
                            )
                        )
                    } catch (e: Exception) {
                        android.widget.Toast.makeText(ctx, "WhatsApp introuvable sur ce téléphone", android.widget.Toast.LENGTH_LONG).show()
                    }
                }
            }
            "paid" -> {
                // À toucher après avoir vérifié le paiement dans Wave Business / Orange Money.
                val newPaid = !order.paid
                repo.setOrderPaid(order, newPaid)
                android.widget.Toast.makeText(
                    ctx, if (newPaid) "✅ Marqué payé : le client le voit sur sa page" else "Paiement retiré", android.widget.Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    /** Ouvre l'application Wave Business (ou à défaut Wave) si elle est installée. */
    private fun openWaveBusiness(): Boolean {
        val ctx = context ?: return false
        val pm = ctx.packageManager
        val main = android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(main, 0)
        fun label(info: android.content.pm.ResolveInfo) = info.loadLabel(pm).toString().lowercase()
        val target = apps.firstOrNull { label(it).contains("wave") && (label(it).contains("business") || label(it).contains("marchand")) }
            ?: apps.firstOrNull { label(it).contains("wave") }
        val launch = target?.activityInfo?.packageName?.let { pm.getLaunchIntentForPackage(it) } ?: return false
        startActivity(launch)
        return true
    }

    private fun buildPayMessage(order: Order, link: String): String {
        val number = order.onlineId.ifBlank { order.id }.takeLast(5).uppercase()
        val sb = StringBuilder()
        if (order.customerName.isNotBlank()) sb.append("Bonjour ${order.customerName} 👋\n\n")
        sb.append("🧾 *${Brand.NAME}* — commande N° $number\n")
        order.items.forEach { l ->
            sb.append("${l.quantity} × ${l.productName}\n")
            if (l.options.isNotBlank()) sb.append("   ↳ ${l.options}\n")
        }
        sb.append("\n💰 *Total à payer : ${CurrencyFormatter.format(orderTotal(order))}*\n\n")
        sb.append("💳 Payez avec Wave (montant déjà rempli) :\n$link\n\nMerci de votre confiance !")
        return sb.toString()
    }

    /** Reçu envoyé au client sur WhatsApp quand on touche « Prêt ». */
    private fun buildReceipt(order: Order): String {
        val dateFmt = java.text.SimpleDateFormat("dd/MM/yyyy 'à' HH:mm", java.util.Locale.FRENCH)
        val total = order.items.sumOf { it.unitPrice * it.quantity }
        val number = order.onlineId.ifBlank { order.id }.takeLast(5).uppercase()
        val sb = StringBuilder()
        if (order.customerName.isNotBlank()) sb.append("Bonjour ${order.customerName} 👋\n\n")
        sb.append("🧾 *${Brand.NAME}* — Reçu\n")
        sb.append("N° $number • ${dateFmt.format(java.util.Date(order.timestamp))}\n")
        sb.append("━━━━━━━━━━━━\n")
        order.items.forEach { l ->
            sb.append("${l.quantity} × ${l.productName} — ${CurrencyFormatter.format(l.unitPrice * l.quantity)}\n")
            if (l.options.isNotBlank()) sb.append("   ↳ ${l.options}\n")
        }
        sb.append("━━━━━━━━━━━━\n")
        sb.append(
            if (order.paid) "✅ *PAYÉ : ${CurrencyFormatter.format(total)}*\n"
            else "💰 *Total à payer : ${CurrencyFormatter.format(total)}*\n"
        )
        val pay = order.items.firstOrNull()?.paymentMethod
        if (!pay.isNullOrBlank()) sb.append("Paiement : $pay\n")
        if (order.note.isNotBlank()) sb.append("📝 ${order.note}\n")
        sb.append("\n✅ Votre commande est prête. Merci de votre confiance !")
        return sb.toString()
    }

    private fun showOpenCloseDialog() {
        val act = activity ?: return
        val pid = publicId
        if (pid == null) {
            android.widget.Toast.makeText(act, "Active d'abord « 🌐 Commandes en ligne » dans les Réglages.", android.widget.Toast.LENGTH_LONG).show()
            return
        }
        val defaultMessage = "Bonjour 👋 Désolé 🙏 ${Brand.NAME} est fermé pour le moment et ne prend pas de commandes. Merci de votre compréhension, à très bientôt !"
        val input = android.widget.EditText(act).apply {
            setText(shopMessage.ifBlank { defaultMessage })
            minLines = 3
            gravity = android.view.Gravity.TOP
        }
        val density = act.resources.displayMetrics.density
        val box = android.widget.FrameLayout(act).apply {
            setPadding((20 * density).toInt(), (8 * density).toInt(), (20 * density).toInt(), 0)
            addView(input)
        }
        AlertDialog.Builder(act)
            .setTitle(if (shopOpen) "🟢 Boutique ouverte" else "🔴 Boutique fermée")
            .setMessage("Message d'excuse affiché aux clients (page de commande) :")
            .setView(box)
            .setPositiveButton(if (shopOpen) "🔴 Fermer" else "🟢 Rouvrir") { _, _ ->
                val msg = input.text.toString().trim().ifBlank { defaultMessage }
                val newOpen = !shopOpen
                repo.setShopConfig(pid, newOpen, msg) { err ->
                    android.widget.Toast.makeText(act, err, android.widget.Toast.LENGTH_LONG).show()
                }
                shopOpen = newOpen
                shopMessage = msg
                android.widget.Toast.makeText(
                    act,
                    if (newOpen) "🟢 Boutique rouverte : les clients peuvent commander" else "🔴 Boutique fermée : les clients voient ton message",
                    android.widget.Toast.LENGTH_LONG
                ).show()
            }
            .setNeutralButton("📲 WhatsApp") { _, _ ->
                val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(android.content.Intent.EXTRA_TEXT, input.text.toString().trim().ifBlank { defaultMessage })
                }
                startActivity(android.content.Intent.createChooser(send, "Envoyer le message d'excuse"))
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun showSecureLoginDialog() {
        val act = activity ?: return
        val signedIn = SecureLogin.isSignedIn()
        AlertDialog.Builder(act)
            .setTitle("🔐 Connexion sécurisée")
            .setMessage(
                (if (signedIn) "✅ Ce téléphone est connecté au compte boutique." else "⚠️ Ce téléphone n'est pas connecté.") +
                    "\n\nLe mot de passe boutique protège tes ventes, ton stock et tes commandes. À faire une fois sur chaque téléphone."
            )
            .setPositiveButton(if (signedIn) "Se reconnecter" else "Se connecter") { _, _ ->
                SecureLogin.showDialog(act, onSuccess = { act.recreate() }, onLater = {})
            }
            .setNeutralButton("Se déconnecter") { _, _ ->
                SecureLogin.signOut()
                act.recreate()
            }
            .setNegativeButton("Fermer", null)
            .show()
    }

    private fun showKeepAliveDialog() {
        val ctx = context ?: return
        AlertDialog.Builder(ctx)
            .setTitle("🔔 Notifications app fermée")
            .setMessage(
                "Pour être prévenu à chaque commande même quand Monstock est fermé, ouvre les réglages de l'app et vérifie :\n\n" +
                    "1. Notifications : autorisées.\n" +
                    "2. Batterie : « Aucune restriction ».\n" +
                    "3. Démarrage automatique : activé (Xiaomi).\n\n" +
                    "Astuce Xiaomi : dans la liste des applications récentes, verrouille Monstock avec le cadenas.\n\n" +
                    "Une petite notification fixe reste affichée : c'est normal, elle garde la surveillance active."
            )
            .setPositiveButton("Ouvrir les réglages") { _, _ ->
                try {
                    startActivity(
                        android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                            .setData(Uri.parse("package:" + ctx.packageName))
                    )
                } catch (e: Exception) { /* réglages introuvables */ }
            }
            .setNegativeButton("Fermer", null)
            .show()
    }

    /** Chaque commande reçue du web devient une vraie commande en attente (⏰) avec bip + message. */
    private fun processOnlineOrders() {
        val pid = publicId ?: return
        if (latestProducts.isEmpty()) return
        latestOnline.forEach { online ->
            // Client bloqué : sa commande est refusée automatiquement.
            if (online.phone.isNotBlank() && clientKey(online.phone) in blockedKeys) {
                if (importingOnline.add(online.id)) repo.rejectOnlineOrder(pid, online)
                return@forEach
            }
            if (importingOnline.add(online.id)) {
                repo.importOnlineOrder(pid, online, latestProducts) { ok ->
                    importingOnline.remove(online.id)
                    val ctx = context
                    if (ok && ctx != null && _binding != null) {
                        try {
                            android.media.RingtoneManager.getRingtone(
                                ctx, android.media.RingtoneManager.getDefaultUri(android.media.RingtoneManager.TYPE_NOTIFICATION)
                            ).play()
                        } catch (e: Exception) { /* pas de son, tant pis */ }
                        val who = if (online.name.isNotBlank()) " de ${online.name}" else ""
                        android.widget.Toast.makeText(ctx, "🌐 Nouvelle commande en ligne$who !", android.widget.Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    private fun showOnlineOrdersDialog() {
        repo.getOrCreatePublicId { pid ->
            val ctx = context ?: return@getOrCreatePublicId
            if (pid == null || _binding == null) {
                android.widget.Toast.makeText(ctx, "Impossible d'activer pour l'instant (vérifie la connexion internet).", android.widget.Toast.LENGTH_LONG).show()
                return@getOrCreatePublicId
            }
            startOnlineOrders(pid)
            requestNotifPermissionIfNeeded()
            OnlineOrderService.start(ctx.applicationContext, pid, true)
            val link = "$ONLINE_ORDER_BASE_URL?s=$pid"
            AlertDialog.Builder(ctx)
                .setTitle("🌐 Commandes en ligne")
                .setMessage(
                    "Envoie ce lien à tes clients sur WhatsApp. Ils choisissent leurs produits et leur commande arrive ici, dans ⏰ Commandes en attente.\n\n" +
                        "$link\n\n" +
                        "🔔 Tu seras prévenu par notification à chaque commande, même quand l'app est fermée. Voir « Notifications : garder actives » dans les Réglages."
                )
                .setPositiveButton("📲 WhatsApp") { _, _ ->
                    val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(android.content.Intent.EXTRA_TEXT, "🍽️ ${Brand.NAME} : commandez en ligne ici 👉 $link")
                    }
                    startActivity(android.content.Intent.createChooser(send, "Envoyer le lien"))
                }
                .setNeutralButton("📋 Copier") { _, _ ->
                    val cm = ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("lien", link))
                    android.widget.Toast.makeText(ctx, "Lien copié", android.widget.Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("Fermer", null)
                .show()
        }
    }

    private fun showSettingsDialog() {
        val dialogBinding = DialogSettingsBinding.inflate(layoutInflater)
        val dialog = AlertDialog.Builder(requireContext())
            .setTitle("Réglages")
            .setView(dialogBinding.root)
            .setNegativeButton("Fermer", null)
            .create()

        dialogBinding.optOpenClose.text = if (shopOpen) "🟢  Boutique ouverte (toucher pour fermer)" else "🔴  Boutique fermée (toucher pour rouvrir)"
        dialogBinding.optOpenClose.setOnClickListener {
            dialog.dismiss()
            showOpenCloseDialog()
        }
        dialogBinding.optSecureLogin.setOnClickListener {
            dialog.dismiss()
            showSecureLoginDialog()
        }
        dialogBinding.optKeepAlive.setOnClickListener {
            dialog.dismiss()
            showKeepAliveDialog()
        }
        dialogBinding.optOnlineOrders.setOnClickListener {
            dialog.dismiss()
            showOnlineOrdersDialog()
        }
        dialogBinding.optBackground.setOnClickListener {
            dialog.dismiss()
            pickBackground.launch("image/*")
        }
        dialogBinding.optBackgroundColor.setOnClickListener {
            dialog.dismiss()
            showColorPickerDialog { color ->
                BackgroundPrefs.saveCustomColor(requireContext(), "sell", color)
                BackgroundPrefs.applyBackground(requireContext(), "sell", binding.ivBackground)
            }
        }
        dialogBinding.optTheme.setOnClickListener {
            dialog.dismiss()
            showThemePickerDialog()
        }
        dialogBinding.optNameColor.setOnClickListener {
            dialog.dismiss()
            showColorPickerDialog { color ->
                CardStylePrefs.setNameColor(requireContext(), color)
                adapter.refresh()
            }
        }
        dialogBinding.optPriceColor.setOnClickListener {
            dialog.dismiss()
            showColorPickerDialog { color ->
                CardStylePrefs.setPriceColor(requireContext(), color)
                adapter.refresh()
            }
        }
        dialogBinding.optOrdersColor.setOnClickListener {
            dialog.dismiss()
            showColorPickerDialog { color ->
                OrderButtonPrefs.setColor(requireContext(), color)
                binding.cardOrders.setCardBackgroundColor(color)
            }
        }
        dialog.show()
    }

    private fun showThemePickerDialog() {
        val dialogBinding = DialogThemePickerBinding.inflate(layoutInflater)
        val dialog = AlertDialog.Builder(requireContext())
            .setTitle("Couleur de l'application")
            .setView(dialogBinding.root)
            .setNegativeButton("Fermer", null)
            .create()

        val swatches = listOf(
            dialogBinding.swatchBlue to ThemePrefs.AppTheme.BLUE,
            dialogBinding.swatchGreen to ThemePrefs.AppTheme.GREEN,
            dialogBinding.swatchOrange to ThemePrefs.AppTheme.ORANGE,
            dialogBinding.swatchPurple to ThemePrefs.AppTheme.PURPLE,
            dialogBinding.swatchRed to ThemePrefs.AppTheme.RED,
            dialogBinding.swatchTeal to ThemePrefs.AppTheme.TEAL
        )
        swatches.forEach { (view, theme) ->
            view.setOnClickListener {
                ThemePrefs.setSelectedTheme(requireContext(), theme)
                dialog.dismiss()
                requireActivity().recreate()
            }
        }
        dialog.show()
    }

    private fun showColorPickerDialog(onColorChosen: (Int) -> Unit) {
        val dialogBinding = DialogColorPickerBinding.inflate(layoutInflater)
        val dialog = AlertDialog.Builder(requireContext())
            .setTitle("Choisir une couleur")
            .setView(dialogBinding.root)
            .setNegativeButton("Fermer", null)
            .create()

        val swatches = listOf(
            dialogBinding.swatchBlack to Color.parseColor("#000000"),
            dialogBinding.swatchGray to Color.parseColor("#666666"),
            dialogBinding.swatchBlue2 to Color.parseColor("#1565C0"),
            dialogBinding.swatchGreen2 to Color.parseColor("#2E7D32"),
            dialogBinding.swatchOrange2 to Color.parseColor("#EF6C00"),
            dialogBinding.swatchPurple2 to Color.parseColor("#6A1B9A"),
            dialogBinding.swatchRed2 to Color.parseColor("#C62828"),
            dialogBinding.swatchTeal2 to Color.parseColor("#00838F")
        )
        swatches.forEach { (view, color) ->
            view.setOnClickListener {
                onColorChosen(color)
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    override fun onResume() {
        super.onResume()
        OnlineOrderService.appVisible = true
    }

    override fun onPause() {
        super.onPause()
        OnlineOrderService.appVisible = false
    }

    override fun onDestroyView() {
        super.onDestroyView()
        productsListener?.remove()
        salesListener?.remove()
        ordersListener?.remove()
        onlineListener?.remove()
        onlineListener = null
        clientsListener?.remove()
        clientsListener = null
        configListener?.remove()
        configListener = null
        ordersDialogAdapter = null
        _binding = null
    }
}

/** Adresse de la page de commande (GitHub Pages du dépôt monstock-app, dossier docs). */
private const val ONLINE_ORDER_BASE_URL = "https://ameby199-jpg.github.io/monstock-app/"
