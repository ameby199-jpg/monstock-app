package com.monstock.app.ui

import android.net.Uri
import android.os.Bundle
import android.provider.MediaStore
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.firebase.firestore.ListenerRegistration
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import com.monstock.app.MainActivity
import com.monstock.app.databinding.DialogEmployeesBinding
import com.monstock.app.databinding.FragmentReportsBinding
import com.monstock.app.databinding.ItemSaleBinding
import com.monstock.app.model.Employee
import com.monstock.app.model.Client
import com.monstock.app.model.IngredientHistoryEntry
import com.monstock.app.model.clientKey
import com.monstock.app.model.Product
import com.monstock.app.model.Sale
import com.monstock.app.util.BackgroundPrefs
import com.monstock.app.util.BiometricPrefs
import com.monstock.app.util.CurrencyFormatter
import com.monstock.app.util.DayPrefs
import com.monstock.app.util.EmployeeSession
import com.monstock.app.util.FirebaseRepo
import com.monstock.app.util.ShopPrefs
import java.util.Calendar

/** Une période (jour, semaine lundi→dimanche ou mois) regroupant des journées enregistrées via ⛓️ (💾). */
private data class PeriodStats(
    val label: String,
    val startMillis: Long,
    val entries: List<IngredientHistoryEntry>
) {
    val profit: Double get() = entries.sumOf { it.totalChiffres }
    val expenses: Double get() = entries.sumOf { it.totalExpenses }
    val net: Double get() = profit - expenses
}

/** Statistiques d'un client, calculées sur les ventes (commandes en ligne : nom + téléphone). */
private class ClientStat(val key: String, var name: String, var phone: String) {
    val orderIds = HashSet<Long>()
    var total = 0.0
    var last = 0L
    val products = HashMap<String, Long>()
    var note = ""
    var blocked = false
}

class ReportsFragment : Fragment() {

    private var _binding: FragmentReportsBinding? = null
    private val binding get() = _binding!!
    private var listener: ListenerRegistration? = null
    private var ingredientsListener: ListenerRegistration? = null
    private var productsListener: ListenerRegistration? = null
    private var clientsListener: ListenerRegistration? = null
    private var latestClients: List<Client> = emptyList()
    private var clientsRender: (() -> Unit)? = null
    private var latestProducts: List<Product> = emptyList()
    // Bénéfice "Aujourd'hui" = total BNF live de l'Inventaire (avant même de cliquer ⛓️), sur demande explicite.
    private var liveIngredientsChiffres: Double = 0.0
    private var latestSalesToday: List<Sale> = emptyList()
    private var latestSalesWeek: List<Sale> = emptyList()
    private var latestSalesMonth: List<Sale> = emptyList()
    private var allSales: List<Sale> = emptyList()

    // Bénéfice Semaine/Mois basé sur le BNF de l'Inventaire (⛓️), pas sur les ventes — sur demande explicite.
    // "Aujourd'hui" reste basé sur les ventes, lui.
    private var ingredientHistoryEntries: List<IngredientHistoryEntry> = emptyList()
    private var startOfWeekMillis = 0L
    private var startOfMonthMillis = 0L

    // Bénéfices masqués par défaut ; il faut le code pour les révéler, à chaque ouverture de l'écran.
    private var profitVisible = false
    private val profitPasscode = "1234"

    private val pickBackground = registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
        if (uri != null) {
            try {
                val bitmap = MediaStore.Images.Media.getBitmap(requireContext().contentResolver, uri)
                BackgroundPrefs.saveCustomBackground(requireContext(), "reports", bitmap)
                binding.ivBackground.setImageBitmap(bitmap)
            } catch (e: Exception) {
                // Ignoré : l'utilisateur peut réessayer
            }
        }
    }

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = FragmentReportsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val shopCode = ShopPrefs.getShopCode(requireContext()) ?: return
        val repo = FirebaseRepo(shopCode)

        BackgroundPrefs.applyBackground(requireContext(), "reports", binding.ivBackground)
        binding.btnChangeBackground.setOnClickListener { pickBackground.launch("image/*") }

        binding.recyclerViewTop.layoutManager = LinearLayoutManager(requireContext())

        binding.btnResetReports.setOnClickListener {
            com.monstock.app.util.DeleteGuard.confirmDelete(requireContext(), "tout l'historique des ventes") {
                repo.resetSales(
                    onError = { msg ->
                        android.widget.Toast.makeText(requireContext(), msg, android.widget.Toast.LENGTH_LONG).show()
                    },
                    onSuccess = {
                        android.widget.Toast.makeText(requireContext(), "✅ Rapports réinitialisés", android.widget.Toast.LENGTH_LONG).show()
                    }
                )
            }
        }

        binding.btnEndDay.setOnClickListener { showEndDayConfirmation() }

        binding.btnLogout.setOnClickListener { logout() }
        binding.btnAdmin.setOnClickListener { requireAdminAccess { showAdminMenu(repo) } }

        val profitClick = View.OnClickListener { toggleProfitVisibility() }
        binding.tvTodayProfit.setOnClickListener(profitClick)
        binding.tvWeekProfit.setOnClickListener(profitClick)
        binding.tvMonthProfit.setOnClickListener(profitClick)

        binding.cardWeek.setOnClickListener {
            requireSecureAccess { renderPeriodBreakdown("Détail de la semaine", latestSalesWeek) }
        }
        binding.cardMonth.setOnClickListener {
            requireSecureAccess { renderPeriodBreakdown("Détail du mois", latestSalesMonth) }
        }

        listener = repo.listenSales { sales -> allSales = sales; updateStats(sales) }
        productsListener = repo.listenProducts { products -> latestProducts = products }
        clientsListener = repo.listenClients { list -> latestClients = list; clientsRender?.invoke() }

        repo.getIngredientHistory(
            onResult = { entries -> ingredientHistoryEntries = entries; renderProfits() },
            onError = { }
        )

        ingredientsListener = repo.listenIngredients { ingredients ->
            liveIngredientsChiffres = ingredients.sumOf { it.chiffreValue }
            renderProfits()
        }
    }

    /** Somme des BNF (Inventaire, bouton ⛓️) enregistrés depuis [sinceMillis]. */
    private fun inventoryProfit(sinceMillis: Long): Double =
        ingredientHistoryEntries.filter { it.timestamp >= sinceMillis }.sumOf { it.totalChiffres }

    /**
     * Porte d'accès pour les écrans sensibles (analyse clients) : code, ou empreinte digitale
     * si un employé l'a activée sur cet appareil (voir 🫆 dans Employés).
     */
    private fun requireSecureAccess(onGranted: () -> Unit) {
        val biometricEmployee = BiometricPrefs.getBiometricEmployee(requireContext())
        val canBiometric = biometricEmployee != null &&
            BiometricManager.from(requireContext()).canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS

        val input = android.widget.EditText(requireContext())
        input.inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
        val padding = (16 * resources.displayMetrics.density).toInt()
        input.setPadding(padding, padding, padding, padding)

        val builder = AlertDialog.Builder(requireContext())
            .setTitle("Accès protégé")
            .setMessage(if (canBiometric) "Entre le code, ou utilise l'empreinte digitale." else "Entre le code pour continuer.")
            .setView(input)
            .setPositiveButton("Valider") { _, _ ->
                if (input.text.toString() == profitPasscode) onGranted()
                else android.widget.Toast.makeText(requireContext(), "Code incorrect", android.widget.Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Annuler", null)
        if (canBiometric) {
            builder.setNeutralButton("🫆 Empreinte") { _, _ -> showBiometricThenGrant(onGranted) }
        }
        builder.show()
    }

    private fun showBiometricThenGrant(onGranted: () -> Unit) {
        val executor = ContextCompat.getMainExecutor(requireContext())
        val prompt = BiometricPrompt(
            this, executor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    onGranted()
                }
            }
        )
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("Accès protégé")
            .setSubtitle("Confirme ton empreinte")
            .setNegativeButtonText("Annuler")
            .build()
        prompt.authenticate(info)
    }

    /**
     * Étude des profils clients (👨🏿 👩🏿 👦🏿 👧🏿) : qui achète le plus, et leurs produits préférés,
     * sur la base de toutes les ventes enregistrées avec un profil.
     */
    private fun renderClientAnalysis() {
        val profiles = listOf("👨🏿" to "Hommes", "👩🏿" to "Femmes", "👦🏿" to "Garçons", "👧🏿" to "Filles")
        val byProfile = allSales.groupBy { it.customerProfile }

        val rows = profiles.mapNotNull { (emoji, label) ->
            val list = byProfile[emoji] ?: emptyList()
            if (list.isEmpty()) null else Triple(emoji to label, list.sumOf { it.total }, list)
        }.sortedByDescending { it.second }

        val sb = StringBuilder()
        if (rows.isEmpty()) {
            sb.append("Pas encore assez de ventes avec un profil client renseigné.")
        } else {
            val leader = rows.first()
            sb.append("🏆 Achète le plus : ${leader.first.first} ${leader.first.second} — ${CurrencyFormatter.format(leader.second)}\n\n")
            rows.forEach { (info, total, list) ->
                val (emoji, label) = info
                val qty = list.sumOf { it.quantity }
                val topProducts = list.groupBy { it.productName }
                    .map { (name, l) -> name to l.sumOf { it.quantity } }
                    .sortedByDescending { it.second }
                    .take(3)
                    .joinToString(", ") { "${it.first} (${it.second})" }
                sb.append("$emoji $label — ${CurrencyFormatter.format(total)}  •  $qty article(s)\n")
                sb.append("   Préférences : $topProducts\n\n")
            }
        }
        val unspecified = allSales.count { it.customerProfile.isBlank() }
        if (unspecified > 0) {
            sb.append("($unspecified vente(s) sans profil renseigné, non comptées ci-dessus)")
        }

        AlertDialog.Builder(requireContext())
            .setTitle("📊 Analyse clients")
            .setMessage(sb.toString())
            .setPositiveButton("Fermer", null)
            .show()
    }

    // ---------- Menu Admin (protégé par l'empreinte digitale, ou le code) ----------

    /** Empreinte directe si elle est activée sur cet appareil ; sinon (ou via « Utiliser le code ») le code. */
    private fun requireAdminAccess(onGranted: () -> Unit) {
        val ctx = requireContext()
        val canBiometric = BiometricPrefs.getBiometricEmployee(ctx) != null &&
            BiometricManager.from(ctx).canAuthenticate(BiometricManager.Authenticators.BIOMETRIC_STRONG) == BiometricManager.BIOMETRIC_SUCCESS
        if (!canBiometric) {
            requireSecureAccess(onGranted)
            return
        }
        val prompt = BiometricPrompt(
            this, ContextCompat.getMainExecutor(ctx),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    onGranted()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    if (errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON) requireSecureAccess(onGranted)
                }
            }
        )
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle("🪪 Admin")
            .setSubtitle("Confirme ton empreinte digitale")
            .setNegativeButtonText("Utiliser le code")
            .build()
        prompt.authenticate(info)
    }

    private fun showAdminMenu(repo: FirebaseRepo) {
        val responsable = EmployeeSession.isResponsable(requireContext())
        val entries = mutableListOf<Pair<String, () -> Unit>>()
        if (responsable) {
            entries.add("📊 Analyse clients" to { renderClientAnalysis() })
            entries.add("👤 Gérer les clients" to { showClientsDialog(repo) })
            entries.add("👥 Employés" to { showEmployeesDialog(repo) })
            entries.add("📈 Rapport historique (bénéfices, dépenses)" to { showHistoryReportMenu() })
            entries.add("💰 Bénéfice estimé (ventes & stock)" to { showEstimatedProfitDialog() })
        }
        entries.add("🗑 Réinitialiser les rapports" to { resetReports(repo) })
        AlertDialog.Builder(requireContext())
            .setTitle("🪪 Admin")
            .setItems(entries.map { it.first }.toTypedArray()) { _, i -> entries[i].second() }
            .setNegativeButton("Fermer", null)
            .show()
    }

    private fun resetReports(repo: FirebaseRepo) {
        com.monstock.app.util.DeleteGuard.confirmDelete(requireContext(), "tout l'historique des ventes") {
            repo.resetSales(
                onError = { msg ->
                    android.widget.Toast.makeText(requireContext(), msg, android.widget.Toast.LENGTH_LONG).show()
                },
                onSuccess = {
                    android.widget.Toast.makeText(requireContext(), "✅ Rapports réinitialisés", android.widget.Toast.LENGTH_LONG).show()
                }
            )
        }
    }

    // ---------- Gérer les clients ----------

    private fun showClientsDialog(repo: FirebaseRepo) {
        val ctx = requireContext()
        val density = resources.displayMetrics.density
        val dateFmt = SimpleDateFormat("dd/MM/yyyy", Locale.FRENCH)
        val green = "#2E7D32"

        val search = android.widget.EditText(ctx).apply {
            hint = "🔎 Chercher un client"
            setSingleLine()
        }
        val list = android.widget.LinearLayout(ctx).apply { orientation = android.widget.LinearLayout.VERTICAL }
        val root = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            val p = (16 * density).toInt()
            setPadding(p, p, p, 0)
            addView(search)
            addView(list)
        }

        fun buildStats(): List<ClientStat> {
            val stats = LinkedHashMap<String, ClientStat>()
            allSales.filter { it.customerPhone.isNotBlank() || it.customerName.isNotBlank() }.forEach { s ->
                val key = clientKey(s.customerPhone).ifBlank { "nom_" + s.customerName.lowercase().replace("/", "_") }
                val st = stats.getOrPut(key) { ClientStat(key, s.customerName, s.customerPhone) }
                if (s.customerName.isNotBlank()) st.name = s.customerName
                if (s.customerPhone.isNotBlank()) st.phone = s.customerPhone
                st.orderIds.add(if (s.orderTimestamp > 0) s.orderTimestamp else s.timestamp)
                st.total += s.total
                if (s.timestamp > st.last) st.last = s.timestamp
                st.products[s.productName] = (st.products[s.productName] ?: 0L) + s.quantity
            }
            latestClients.forEach { c ->
                val st = stats.getOrPut(c.id) { ClientStat(c.id, c.name, c.phone) }
                if (c.name.isNotBlank()) st.name = c.name
                if (c.phone.isNotBlank()) st.phone = c.phone
                st.note = c.note
                st.blocked = c.blocked
            }
            return stats.values.sortedByDescending { it.total }
        }

        fun saveFrom(st: ClientStat, note: String = st.note, blocked: Boolean = st.blocked) {
            repo.saveClient(Client(id = st.key, name = st.name, phone = st.phone, note = note, blocked = blocked)) { msg ->
                android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_LONG).show()
            }
        }

        fun showActions(st: ClientStat) {
            val digits = st.phone.filter { it.isDigit() }
            val labels = mutableListOf("📲 Écrire sur WhatsApp", "📞 Appeler", "📝 Note")
            labels.add(if (st.blocked) "✅ Débloquer" else "🚫 Bloquer (ses commandes seront refusées)")
            labels.add("🗑 Retirer la note et le blocage")
            AlertDialog.Builder(ctx)
                .setTitle(st.name.ifBlank { st.phone.ifBlank { "Client" } })
                .setItems(labels.toTypedArray()) { _, i ->
                    when (i) {
                        0 -> if (digits.length >= 8) {
                            try {
                                startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, Uri.parse("https://wa.me/$digits")))
                            } catch (e: Exception) { /* WhatsApp introuvable */ }
                        } else android.widget.Toast.makeText(ctx, "Pas de numéro pour ce client", android.widget.Toast.LENGTH_SHORT).show()
                        1 -> if (digits.length >= 8) {
                            try {
                                startActivity(android.content.Intent(android.content.Intent.ACTION_DIAL, Uri.parse("tel:+$digits")))
                            } catch (e: Exception) { /* pas d'application d'appel */ }
                        } else android.widget.Toast.makeText(ctx, "Pas de numéro pour ce client", android.widget.Toast.LENGTH_SHORT).show()
                        2 -> {
                            val input = android.widget.EditText(ctx).apply { setText(st.note); minLines = 2 }
                            val box = android.widget.FrameLayout(ctx).apply {
                                setPadding((20 * density).toInt(), (8 * density).toInt(), (20 * density).toInt(), 0)
                                addView(input)
                            }
                            AlertDialog.Builder(ctx)
                                .setTitle("📝 Note sur ${st.name.ifBlank { "ce client" }}")
                                .setView(box)
                                .setPositiveButton("Enregistrer") { _, _ -> saveFrom(st, note = input.text.toString().trim()) }
                                .setNegativeButton("Annuler", null)
                                .show()
                        }
                        3 -> saveFrom(st, blocked = !st.blocked)
                        4 -> repo.deleteClient(st.key)
                    }
                }
                .setNegativeButton("Fermer", null)
                .show()
        }

        fun render() {
            list.removeAllViews()
            val q = search.text.toString().trim().lowercase()
            val all = buildStats()
            val shown = all.filter { q.isBlank() || it.name.lowercase().contains(q) || it.phone.contains(q) }
            if (shown.isEmpty()) {
                list.addView(android.widget.TextView(ctx).apply {
                    text = if (all.isEmpty()) "Pas encore de clients : ils apparaissent ici dès qu'une commande en ligne est prise." else "Aucun résultat."
                    setTextColor(android.graphics.Color.parseColor("#666666"))
                    setPadding(0, (12 * density).toInt(), 0, (12 * density).toInt())
                })
                return
            }
            list.addView(android.widget.TextView(ctx).apply {
                text = "${shown.size} client(s)"
                textSize = 12f
                setTextColor(android.graphics.Color.parseColor("#666666"))
                setPadding(0, (8 * density).toInt(), 0, (4 * density).toInt())
            })
            shown.forEach { st ->
                val card = android.widget.LinearLayout(ctx).apply {
                    orientation = android.widget.LinearLayout.VERTICAL
                    layoutParams = android.widget.LinearLayout.LayoutParams(
                        android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                        android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { bottomMargin = (6 * density).toInt() }
                    setPadding((12 * density).toInt(), (10 * density).toInt(), (12 * density).toInt(), (10 * density).toInt())
                    setBackgroundColor(android.graphics.Color.parseColor(if (st.blocked) "#FFEBEE" else "#F2F2F2"))
                    setOnClickListener { showActions(st) }
                }
                fun line(value: String, size: Float, color: String, bold: Boolean = false) {
                    card.addView(android.widget.TextView(ctx).apply {
                        text = value
                        textSize = size
                        setTextColor(android.graphics.Color.parseColor(color))
                        if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
                    })
                }
                line((if (st.blocked) "🚫 " else "👤 ") + st.name.ifBlank { "(sans nom)" }, 15f, "#222222", true)
                if (st.phone.isNotBlank()) line("📞 ${st.phone}", 13f, "#444444")
                if (st.orderIds.isNotEmpty()) {
                    line(
                        "🧾 ${st.orderIds.size} commande(s)  •  💰 ${CurrencyFormatter.format(st.total)}  •  dernière : ${dateFmt.format(Date(st.last))}",
                        13f, green, true
                    )
                    val fav = st.products.entries.sortedByDescending { it.value }.take(2).joinToString(", ") { "${it.key} (${it.value})" }
                    if (fav.isNotBlank()) line("Préférés : $fav", 12f, "#666666")
                }
                if (st.note.isNotBlank()) line("📝 ${st.note}", 12f, "#EF6C00")
                if (st.blocked) line("Bloqué : ses commandes en ligne sont refusées.", 12f, "#C62828")
                list.addView(card)
            }
        }

        search.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) { render() }
            override fun afterTextChanged(s: android.text.Editable?) {}
        })
        clientsRender = { render() }
        render()
        val scroll = android.widget.ScrollView(ctx).apply { addView(root) }
        AlertDialog.Builder(ctx)
            .setTitle("👤 Gérer les clients")
            .setView(scroll)
            .setPositiveButton("Fermer", null)
            .setOnDismissListener { clientsRender = null }
            .show()
    }

    // ---------- Bénéfice estimé : ventes + prix d'achat du Stock (indépendant de l'Inventaire) ----------

    private fun showEstimatedProfitDialog() {
        val ctx = requireContext()
        val density = resources.displayMetrics.density
        val green = "#2E7D32"
        val red = "#C62828"
        val periods = listOf(
            "Aujourd'hui" to latestSalesToday,
            "Semaine" to latestSalesWeek,
            "Mois" to latestSalesMonth,
            "Tout" to allSales
        )
        var selected = 0
        var render: () -> Unit = {}

        fun card(): android.widget.LinearLayout = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (6 * density).toInt() }
            setPadding((12 * density).toInt(), (10 * density).toInt(), (12 * density).toInt(), (10 * density).toInt())
            setBackgroundColor(android.graphics.Color.parseColor("#F2F2F2"))
        }
        fun text(value: String, size: Float, color: String, bold: Boolean = false) =
            android.widget.TextView(ctx).apply {
                this.text = value
                textSize = size
                setTextColor(android.graphics.Color.parseColor(color))
                if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
            }

        val root = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            val p = (16 * density).toInt()
            setPadding(p, p, p, 0)
        }
        val tabsRow = android.widget.LinearLayout(ctx).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (10 * density).toInt() }
        }
        val body = android.widget.LinearLayout(ctx).apply { orientation = android.widget.LinearLayout.VERTICAL }

        val tabViews = periods.mapIndexed { i, (label, _) ->
            android.widget.TextView(ctx).apply {
                this.text = label
                textSize = 13f
                gravity = android.view.Gravity.CENTER
                setPadding(0, (8 * density).toInt(), 0, (8 * density).toInt())
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                ).apply { marginEnd = (4 * density).toInt() }
                setOnClickListener { selected = i; render() }
            }
        }
        tabViews.forEach { tabsRow.addView(it) }

        render = {
            tabViews.forEachIndexed { i, tv ->
                val on = i == selected
                tv.setBackgroundColor(android.graphics.Color.parseColor(if (on) "#37474F" else "#E0E0E0"))
                tv.setTextColor(android.graphics.Color.parseColor(if (on) "#FFFFFF" else "#222222"))
            }
            body.removeAllViews()
            val sales = periods[selected].second

            // Résumé : chiffre d'affaires, coût d'achat des produits vendus, bénéfice estimé
            val revenue = sales.sumOf { it.total }
            val cost = sales.sumOf { it.costPrice * it.quantity }
            val gain = profit(sales)
            val summary = card()
            if (sales.isEmpty()) {
                summary.addView(text("Aucune vente sur cette période.", 14f, "#666666"))
            } else {
                summary.addView(text("Chiffre d'affaires : ${CurrencyFormatter.format(revenue)}", 14f, "#222222"))
                summary.addView(text("Coût d'achat des produits vendus : ${CurrencyFormatter.format(cost)}", 14f, "#444444"))
                summary.addView(text("💰 Bénéfice estimé : ${CurrencyFormatter.format(gain)}", 16f, if (gain >= 0) green else red, true))
                val margin = if (revenue > 0) " • marge ${(gain / revenue * 100).toInt()} %" else ""
                summary.addView(text("${sales.sumOf { it.quantity }} article(s) vendus$margin", 13f, "#666666"))
            }
            body.addView(summary)

            // Détail : nombre vendu de chaque produit
            if (sales.isNotEmpty()) {
                val rows = sales.groupBy { it.productName.ifBlank { "(sans nom)" } }
                    .map { (name, list) -> Triple(name, list.sumOf { it.quantity }, list) }
                    .sortedByDescending { it.second }
                body.addView(text("🧾 Détail par produit (${rows.size})", 14f, "#222222", true).apply {
                    setPadding(0, (6 * density).toInt(), 0, (6 * density).toInt())
                })
                rows.forEach { (name, qty, list) ->
                    val itemGain = profit(list)
                    val c = card()
                    c.addView(text(name, 14f, "#222222", true))
                    c.addView(text("🔢 Vendus : $qty  •  CA : ${CurrencyFormatter.format(list.sumOf { it.total })}", 13f, "#444444"))
                    c.addView(text("Bénéfice estimé : ${CurrencyFormatter.format(itemGain)}", 13f, if (itemGain >= 0) green else red, true))
                    if (list.any { it.costPrice <= 0 }) {
                        c.addView(text("⚠️ Prix d'achat manquant dans Stock : bénéfice trop élevé", 12f, "#EF6C00"))
                    }
                    body.addView(c)
                }
            }

            // Stock restant : valeur actuelle
            val inStock = latestProducts.filter { it.quantity > 0 }
            if (inStock.isNotEmpty()) {
                val stockCost = inStock.sumOf { it.costPrice * it.quantity }
                val stockSale = inStock.sumOf { it.price * it.quantity }
                val c = card()
                c.addView(text("📦 Stock restant (valeur actuelle)", 14f, "#222222", true))
                c.addView(text("Coût d'achat : ${CurrencyFormatter.format(stockCost)}", 13f, "#444444"))
                c.addView(text("Valeur de vente : ${CurrencyFormatter.format(stockSale)}", 13f, "#444444"))
                c.addView(text("Bénéfice potentiel : ${CurrencyFormatter.format(stockSale - stockCost)}", 13f, green, true))
                val missing = inStock.count { it.costPrice <= 0 }
                if (missing > 0) {
                    c.addView(text("⚠️ $missing produit(s) sans prix d'achat dans Stock", 12f, "#EF6C00"))
                }
                body.addView(c)
            }

            body.addView(text(
                "Calcul : (prix de vente − prix d'achat renseigné dans Stock) × quantités vendues. Ne dépend pas de l'Inventaire.",
                12f, "#888888"
            ).apply { setPadding(0, (4 * density).toInt(), 0, (12 * density).toInt()) })
        }

        root.addView(tabsRow)
        root.addView(body)
        render()
        val scroll = android.widget.ScrollView(ctx).apply { addView(root) }
        AlertDialog.Builder(ctx)
            .setTitle("💰 Bénéfice estimé")
            .setView(scroll)
            .setPositiveButton("Fermer", null)
            .show()
    }

    // ---------- Rapport historique : bénéfices et dépenses enregistrés dans 💾 (via ⛓️) ----------

    private fun dayStartOf(ts: Long): Long {
        val cal = Calendar.getInstance()
        cal.timeInMillis = ts
        cal.set(Calendar.HOUR_OF_DAY, 0); cal.set(Calendar.MINUTE, 0)
        cal.set(Calendar.SECOND, 0); cal.set(Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    /** Premier jour du mois (le 1er) à minuit. */
    private fun monthStartOf(ts: Long): Long {
        val cal = Calendar.getInstance()
        cal.timeInMillis = dayStartOf(ts)
        cal.set(Calendar.DAY_OF_MONTH, 1)
        return cal.timeInMillis
    }

    /** Lundi de la semaine (lundi → dimanche) à minuit. */
    private fun weekStartOf(ts: Long): Long {
        val cal = Calendar.getInstance()
        cal.timeInMillis = dayStartOf(ts)
        val dow = cal.get(Calendar.DAY_OF_WEEK) // dimanche = 1 ... samedi = 7
        val daysSinceMonday = if (dow == Calendar.SUNDAY) 6 else dow - Calendar.MONDAY
        cal.add(Calendar.DAY_OF_MONTH, -daysSinceMonday)
        return cal.timeInMillis
    }

    private fun signedProfit(v: Double): String =
        if (v >= 0) CurrencyFormatter.format(v) else "− ${CurrencyFormatter.format(kotlin.math.abs(v))}"

    private fun signedPlain(v: Double): String =
        if (v >= 0) CurrencyFormatter.format(v) else "− ${CurrencyFormatter.format(kotlin.math.abs(v))}"

    private fun buildPeriods(kind: String): List<PeriodStats> {
        val monthFmt = SimpleDateFormat("MMMM yyyy", Locale.FRENCH)
        val dayMonthFmt = SimpleDateFormat("dd/MM", Locale.FRENCH)
        val grouped = ingredientHistoryEntries.groupBy {
            if (kind == "month") monthStartOf(it.timestamp) else weekStartOf(it.timestamp)
        }
        return grouped.map { (start, entries) ->
            val label = if (kind == "month") {
                monthFmt.format(Date(start)).replaceFirstChar { it.uppercase() }
            } else {
                val cal = Calendar.getInstance()
                cal.timeInMillis = start
                cal.add(Calendar.DAY_OF_MONTH, 6)
                "Semaine du ${dayMonthFmt.format(Date(start))} au ${dayMonthFmt.format(cal.time)}"
            }
            PeriodStats(label, start, entries)
        }.sortedByDescending { it.startMillis }
    }

    private fun buildDays(): List<PeriodStats> {
        val dayFmt = SimpleDateFormat("EEEE dd/MM/yyyy", Locale.FRENCH)
        return ingredientHistoryEntries.groupBy { dayStartOf(it.timestamp) }.map { (start, entries) ->
            PeriodStats(dayFmt.format(Date(start)).replaceFirstChar { it.uppercase() }, start, entries)
        }.sortedByDescending { it.startMillis }
    }

    private fun showHistoryReportMenu() {
        if (ingredientHistoryEntries.isEmpty()) {
            android.widget.Toast.makeText(requireContext(), "Aucune journée enregistrée dans 💾 pour l'instant.", android.widget.Toast.LENGTH_LONG).show()
            return
        }
        val options = arrayOf(
            "📅 Par mois (du 1er à la fin du mois)",
            "🗓 Par semaine (lundi → dimanche)",
            "🏆 Meilleurs mois",
            "🏆 Meilleures semaines",
            "🏆 Meilleurs jours"
        )
        AlertDialog.Builder(requireContext())
            .setTitle("📈 Rapport historique")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> showPeriodList("Rapport par mois", buildPeriods("month"))
                    1 -> showPeriodList("Rapport par semaine", buildPeriods("week"))
                    2 -> showPeriodList("🏆 Meilleurs mois", buildPeriods("month").sortedByDescending { it.net }.take(12))
                    3 -> showPeriodList("🏆 Meilleures semaines", buildPeriods("week").sortedByDescending { it.net }.take(12))
                    else -> showPeriodList("🏆 Meilleurs jours", buildDays().sortedByDescending { it.net }.take(15))
                }
            }
            .setNegativeButton("Fermer", null)
            .show()
    }

    /** Liste de périodes (cartes cliquables) : bénéfice, dépenses et net ; 🏆 sur la plus rentable. */
    private fun showPeriodList(title: String, periods: List<PeriodStats>) {
        val density = resources.displayMetrics.density
        val bestNet = periods.maxOfOrNull { it.net }
        val container = android.widget.LinearLayout(requireContext()).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            val p = (16 * density).toInt()
            setPadding(p, p, p, 0)
        }
        periods.forEach { period ->
            val card = android.widget.LinearLayout(requireContext()).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = (6 * density).toInt() }
                setPadding((12 * density).toInt(), (10 * density).toInt(), (12 * density).toInt(), (10 * density).toInt())
                setBackgroundColor(android.graphics.Color.parseColor("#F2F2F2"))
                isClickable = true
                isFocusable = true
                setOnClickListener { showPeriodDetail(period) }
            }
            val crown = if (periods.size > 1 && period.net == bestNet) "🏆 " else ""
            val titleView = android.widget.TextView(requireContext()).apply {
                text = crown + period.label
                textSize = 15f
                setTextColor(android.graphics.Color.parseColor("#222222"))
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            }
            val unit = when {
                title.contains("mois", true) -> "du mois"
                title.contains("semaine", true) -> "de la semaine"
                else -> "du jour"
            }
            val green = "#2E7D32"
            val red = "#C62828"
            fun statLine(label: String, value: String, color: String, bold: Boolean = false) =
                android.widget.TextView(requireContext()).apply {
                    text = "$label : $value"
                    textSize = 13.5f
                    setTextColor(android.graphics.Color.parseColor(color))
                    if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
                }
            val statsView = android.widget.LinearLayout(requireContext()).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                addView(statLine("📈 Bénéfice $unit", signedProfit(period.profit), if (period.profit >= 0) green else red))
                addView(statLine("💰 Dépenses", CurrencyFormatter.format(period.expenses), red))
                addView(statLine("✅ Restant TTC", signedPlain(period.net), if (period.net >= 0) green else red, true))
            }
            card.addView(titleView)
            card.addView(statsView)
            container.addView(card)
        }
        val scroll = android.widget.ScrollView(requireContext()).apply { addView(container) }
        AlertDialog.Builder(requireContext())
            .setTitle(title)
            .setView(scroll)
            .setPositiveButton("Fermer", null)
            .show()
    }

    /** Détail d'une période : résumé, meilleur jour, puis chaque journée avec ses dépenses et leurs notes. */
    private fun showPeriodDetail(period: PeriodStats) {
        val density = resources.displayMetrics.density
        val dayFmt = SimpleDateFormat("EEEE dd/MM", Locale.FRENCH)
        val byDay = period.entries.groupBy { dayStartOf(it.timestamp) }.toSortedMap(compareByDescending { it })

        fun card(): android.widget.LinearLayout = android.widget.LinearLayout(requireContext()).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (6 * density).toInt() }
            setPadding((12 * density).toInt(), (10 * density).toInt(), (12 * density).toInt(), (10 * density).toInt())
            setBackgroundColor(android.graphics.Color.parseColor("#F2F2F2"))
        }
        fun text(value: String, size: Float, color: String, bold: Boolean = false) =
            android.widget.TextView(requireContext()).apply {
                this.text = value
                textSize = size
                setTextColor(android.graphics.Color.parseColor(color))
                if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
            }

        val container = android.widget.LinearLayout(requireContext()).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            val p = (16 * density).toInt()
            setPadding(p, p, p, 0)
        }

        // Résumé de la période
        val summary = card()
        summary.addView(text("📈 Bénéfice : ${signedProfit(period.profit)}", 15f, if (period.profit >= 0) "#2E7D32" else "#C62828", true))
        summary.addView(text("💰 Dépenses : ${CurrencyFormatter.format(period.expenses)}", 14f, "#C62828"))
        summary.addView(text(
            "✅ Restant TTC (bénéfice − dépenses) : ${signedPlain(period.net)}", 14f,
            if (period.net >= 0) "#2E7D32" else "#C62828", true
        ))
        summary.addView(text("Journées enregistrées : ${byDay.size}", 13f, "#666666"))
        val bestDay = byDay.maxByOrNull { (_, es) -> es.sumOf { it.totalChiffres - it.totalExpenses } }
        if (bestDay != null && byDay.size > 1) {
            val bestNet = bestDay.value.sumOf { it.totalChiffres - it.totalExpenses }
            val bestLabel = dayFmt.format(Date(bestDay.key)).replaceFirstChar { it.uppercase() }
            summary.addView(text("🏆 Meilleur jour : $bestLabel (${signedPlain(bestNet)})", 13f, "#222222", true))
        }
        container.addView(summary)

        // Chaque journée, avec ses dépenses et la note de chacune
        byDay.forEach { (dayMillis, es) ->
            val profit = es.sumOf { it.totalChiffres }
            val expenses = es.sumOf { it.totalExpenses }
            val dayCard = card()
            dayCard.addView(text("📅 " + dayFmt.format(Date(dayMillis)).replaceFirstChar { it.uppercase() }, 14f, "#222222", true))
            dayCard.addView(text("📈 Bénéfice : ${signedProfit(profit)}", 13f, if (profit >= 0) "#2E7D32" else "#C62828"))
            dayCard.addView(text("💰 Dépenses : ${CurrencyFormatter.format(expenses)}", 13f, "#C62828"))
            dayCard.addView(text(
                "✅ Restant TTC : ${signedPlain(profit - expenses)}", 13f,
                if (profit - expenses >= 0) "#2E7D32" else "#C62828", true
            ))
            es.flatMap { it.expenses }.forEach { expense ->
                dayCard.addView(text("   • ${expense.note} — ${CurrencyFormatter.format(expense.amount)}", 12f, "#666666"))
            }
            container.addView(dayCard)
        }

        val scroll = android.widget.ScrollView(requireContext()).apply { addView(container) }
        AlertDialog.Builder(requireContext())
            .setTitle(period.label)
            .setView(scroll)
            .setPositiveButton("Fermer", null)
            .show()
    }

    /** Détail jour par jour (CA + bénéfice) d'une période (semaine ou mois), protégé comme les bénéfices. */
    private fun renderPeriodBreakdown(title: String, sales: List<Sale>) {
        if (sales.isEmpty()) {
            AlertDialog.Builder(requireContext())
                .setTitle(title)
                .setMessage("Aucune vente sur cette période.")
                .setPositiveButton("Fermer", null)
                .show()
            return
        }

        val cal = Calendar.getInstance()
        fun dayKey(ts: Long): Long {
            cal.timeInMillis = ts
            cal.set(Calendar.HOUR_OF_DAY, 0); cal.set(Calendar.MINUTE, 0)
            cal.set(Calendar.SECOND, 0); cal.set(Calendar.MILLISECOND, 0)
            return cal.timeInMillis
        }
        val dayFmt = SimpleDateFormat("EEEE dd/MM", Locale.FRENCH)
        val byDay = sales.groupBy { dayKey(it.timestamp) }.toSortedMap(compareByDescending { it })
        // Bénéfice par jour basé sur le BNF Inventaire (⛓️), comme pour les totaux Semaine/Mois.
        val historyByDay = ingredientHistoryEntries.groupBy { dayKey(it.timestamp) }

        val sb = StringBuilder()
        byDay.forEach { (dayMillis, daySales) ->
            val label = dayFmt.format(Date(dayMillis)).replaceFirstChar { it.uppercase() }
            val revenue = daySales.sumOf { it.total }
            val dayProfit = historyByDay[dayMillis]?.sumOf { it.totalChiffres } ?: 0.0
            sb.append("📅 $label\n")
            sb.append("   CA : ${CurrencyFormatter.format(revenue)}  •  Bénéfice : ${CurrencyFormatter.format(dayProfit)}  •  ${daySales.size} vente(s)\n\n")
        }

        AlertDialog.Builder(requireContext())
            .setTitle(title)
            .setMessage(sb.toString().trim())
            .setPositiveButton("Fermer", null)
            .show()
    }

    /** Bénéfices masqués par "🔒 Appuyer pour afficher" ; un appui demande le code pour les révéler. */
    private fun toggleProfitVisibility() {
        if (profitVisible) {
            profitVisible = false
            renderProfits()
            return
        }
        val input = android.widget.EditText(requireContext())
        input.inputType = android.text.InputType.TYPE_CLASS_NUMBER or android.text.InputType.TYPE_NUMBER_VARIATION_PASSWORD
        val padding = (16 * resources.displayMetrics.density).toInt()
        input.setPadding(padding, padding, padding, padding)
        AlertDialog.Builder(requireContext())
            .setTitle("Code requis")
            .setMessage("Entrer le code pour afficher les bénéfices.")
            .setView(input)
            .setPositiveButton("Valider") { _, _ ->
                if (input.text.toString() == profitPasscode) {
                    profitVisible = true
                    renderProfits()
                } else {
                    android.widget.Toast.makeText(requireContext(), "Code incorrect", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun renderProfits() {
        if (profitVisible) {
            binding.tvTodayProfit.text = CurrencyFormatter.format(liveIngredientsChiffres)
            binding.tvWeekProfit.text = CurrencyFormatter.format(inventoryProfit(startOfWeekMillis))
            binding.tvMonthProfit.text = CurrencyFormatter.format(inventoryProfit(startOfMonthMillis))
        } else {
            val hidden = "🔒 Appuyer pour afficher"
            binding.tvTodayProfit.text = hidden
            binding.tvWeekProfit.text = hidden
            binding.tvMonthProfit.text = hidden
        }
    }

    /**
     * Affiche un résumé de la journée en cours (CA + bénéfice), sans rien supprimer.
     * En validant, la journée suivante repart de maintenant plutôt que de minuit — utile
     * pour qui termine tard sans que ses ventes se retrouvent coupées entre deux jours.
     */
    private fun showEndDayConfirmation() {
        val revenue = latestSalesToday.sumOf { it.total }
        val profit = profit(latestSalesToday)
        val count = latestSalesToday.size

        AlertDialog.Builder(requireContext())
            .setTitle("Terminer la journée ?")
            .setMessage(
                "Résumé du jour :\n\n" +
                    "Ventes : $count\n" +
                    "Chiffre d'affaires : ${CurrencyFormatter.format(revenue)}\n" +
                    "Bénéfice : ${CurrencyFormatter.format(profit)}\n\n" +
                    "Rien ne sera supprimé. La prochaine journée commencera à partir de maintenant."
            )
            .setPositiveButton("Terminer") { _, _ ->
                DayPrefs.startNewDay(requireContext())
                android.widget.Toast.makeText(
                    requireContext(),
                    "✅ Journée terminée — la nouvelle journée commence maintenant",
                    android.widget.Toast.LENGTH_LONG
                ).show()
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    /** Redemande le code à la prochaine ouverture, pour qu'un autre employé puisse se connecter. */
    private fun logout() {
        EmployeeSession.logout(requireContext())
        val intent = android.content.Intent(requireActivity(), MainActivity::class.java)
        intent.flags = android.content.Intent.FLAG_ACTIVITY_CLEAR_TOP or android.content.Intent.FLAG_ACTIVITY_NEW_TASK
        startActivity(intent)
        requireActivity().finish()
    }

    /** Réservé au responsable : liste des employés, avec ajout/modification/suppression de leur code. */
    private fun showEmployeesDialog(repo: FirebaseRepo) {
        repo.getEmployeesOnce(
            onResult = { employees -> renderEmployeesDialog(repo, employees) },
            onError = { msg -> android.widget.Toast.makeText(requireContext(), msg, android.widget.Toast.LENGTH_LONG).show() }
        )
    }

    private fun renderEmployeesDialog(repo: FirebaseRepo, employees: List<Employee>) {
        val dialogBinding = DialogEmployeesBinding.inflate(layoutInflater)
        dialogBinding.llEmployeesList.removeAllViews()
        lateinit var dialog: AlertDialog

        employees.forEach { employee ->
            val row = android.widget.LinearLayout(requireContext()).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                )
                gravity = android.view.Gravity.CENTER_VERTICAL
                val margin = (6 * resources.displayMetrics.density).toInt()
                setPadding(margin, margin, margin, margin)
            }
            val info = android.widget.TextView(requireContext()).apply {
                text = "${employee.name}${if (employee.isResponsable) "  👑" else ""}"
                textSize = 15f
                layoutParams = android.widget.LinearLayout.LayoutParams(0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val editBtn = android.widget.TextView(requireContext()).apply {
                text = "✏️"
                textSize = 18f
                setPadding(24, 0, 24, 0)
                setOnClickListener { showAddEditEmployeeDialog(repo, employee) }
            }
            val isBiometricUser = BiometricPrefs.getBiometricEmployeeId(requireContext()) == employee.id
            val biometricBtn = android.widget.TextView(requireContext()).apply {
                text = "🫆"
                textSize = 18f
                alpha = if (isBiometricUser) 1f else 0.35f
                setPadding(0, 0, 24, 0)
                setOnClickListener {
                    if (isBiometricUser) {
                        BiometricPrefs.clearBiometricEmployee(requireContext())
                        android.widget.Toast.makeText(requireContext(), "🫆 Empreinte désactivée pour ${employee.name}", android.widget.Toast.LENGTH_SHORT).show()
                    } else {
                        BiometricPrefs.setBiometricEmployee(requireContext(), employee)
                        android.widget.Toast.makeText(requireContext(), "🫆 Empreinte activée pour ${employee.name} sur cet appareil", android.widget.Toast.LENGTH_SHORT).show()
                    }
                    dialog.dismiss()
                    renderEmployeesDialog(repo, employees)
                }
            }
            val deleteBtn = android.widget.TextView(requireContext()).apply {
                text = "🗑"
                textSize = 18f
                setOnClickListener {
                    com.monstock.app.util.DeleteGuard.confirmDelete(requireContext(), employee.name) {
                        repo.deleteEmployee(employee.id) { msg ->
                            android.widget.Toast.makeText(requireContext(), msg, android.widget.Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
            row.addView(info)
            row.addView(editBtn)
            row.addView(biometricBtn)
            row.addView(deleteBtn)
            dialogBinding.llEmployeesList.addView(row)
        }

        dialog = AlertDialog.Builder(requireContext())
            .setTitle("Employés")
            .setView(dialogBinding.root)
            .setNegativeButton("Fermer", null)
            .create()

        dialogBinding.btnAddEmployeeRow.setOnClickListener {
            dialog.dismiss()
            showAddEditEmployeeDialog(repo, null)
        }
        dialog.show()
    }

    /** [employee] null = ajout ; sinon modification de son nom / code / rôle. */
    private fun showAddEditEmployeeDialog(repo: FirebaseRepo, employee: Employee?) {
        val container = android.widget.LinearLayout(requireContext()).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            val padding = (16 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
        }
        val nameInput = android.widget.EditText(requireContext()).apply {
            hint = "Nom"
            setText(employee?.name ?: "")
        }
        val codeInput = android.widget.EditText(requireContext()).apply {
            hint = "Code"
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText(employee?.code ?: "")
        }
        val responsableCheck = android.widget.CheckBox(requireContext()).apply {
            text = "Responsable (peut gérer les employés)"
            isChecked = employee?.isResponsable ?: false
        }
        container.addView(nameInput)
        container.addView(codeInput)
        container.addView(responsableCheck)

        AlertDialog.Builder(requireContext())
            .setTitle(if (employee == null) "Ajouter un employé" else "Modifier : ${employee.name}")
            .setView(container)
            .setPositiveButton("Enregistrer") { _, _ ->
                val name = nameInput.text.toString().trim()
                val code = codeInput.text.toString().trim()
                val role = if (responsableCheck.isChecked) "responsable" else "employe"
                if (name.isEmpty() || code.isEmpty()) return@setPositiveButton
                val onError: (String) -> Unit = { msg ->
                    android.widget.Toast.makeText(requireContext(), msg, android.widget.Toast.LENGTH_LONG).show()
                }
                if (employee == null) {
                    repo.addEmployee(name, code, role, onError)
                } else {
                    repo.updateEmployee(employee.id, name, code, role, onError)
                }
            }
            .setNegativeButton("Annuler", null)
            .show()
    }

    private fun updateStats(sales: List<Sale>) {
        val now = Calendar.getInstance()

        // "Aujourd'hui" part de la dernière fois où l'utilisateur a terminé sa journée,
        // pas forcément de minuit — voir DayPrefs.
        val startOfDay = DayPrefs.getDayStart(requireContext())

        val startOfWeek = Calendar.getInstance().apply {
            timeInMillis = now.timeInMillis
            set(Calendar.DAY_OF_WEEK, firstDayOfWeek)
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0)
        }.timeInMillis

        val startOfMonth = Calendar.getInstance().apply {
            timeInMillis = now.timeInMillis
            set(Calendar.DAY_OF_MONTH, 1)
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0)
        }.timeInMillis

        val salesToday = sales.filter { it.timestamp >= startOfDay }
        val salesWeek = sales.filter { it.timestamp >= startOfWeek }
        val salesMonth = sales.filter { it.timestamp >= startOfMonth }
        latestSalesToday = salesToday
        latestSalesWeek = salesWeek
        latestSalesMonth = salesMonth
        startOfWeekMillis = startOfWeek
        startOfMonthMillis = startOfMonth

        binding.tvToday.text = CurrencyFormatter.format(salesToday.sumOf { it.total })
        binding.tvWeek.text = CurrencyFormatter.format(salesWeek.sumOf { it.total })
        binding.tvMonth.text = CurrencyFormatter.format(salesMonth.sumOf { it.total })

        binding.tvTodayBreakdown.text = paymentBreakdown(salesToday)
        binding.tvWeekBreakdown.text = paymentBreakdown(salesWeek)
        binding.tvMonthBreakdown.text = paymentBreakdown(salesMonth)

        binding.tvTodayOrdersSplit.text = ordersSplit(salesToday)
        binding.tvWeekOrdersSplit.text = ordersSplit(salesWeek)
        binding.tvMonthOrdersSplit.text = ordersSplit(salesMonth)

        renderProfits()

        // Tous les produits vendus AUJOURD'HUI (et non l'historique complet), du plus vendu au moins vendu.
        val topByProduct = salesToday.groupBy { it.productName }
            .map { (name, list) -> Triple(name, list.sumOf { it.quantity }, list.sumOf { it.total }) }
            .sortedByDescending { it.third }

        binding.recyclerViewTop.adapter = TopProductAdapter(topByProduct)
    }

    /** Bénéfice = (prix de vente - prix d'achat) x quantité, pour une liste de ventes. */
    private fun profit(sales: List<Sale>): Double =
        sales.sumOf { (it.unitPrice - it.costPrice) * it.quantity }

    /** Répartition ventes directes / issues d'une commande ⏰, pour une liste de ventes. */
    private fun ordersSplit(sales: List<Sale>): String {
        if (sales.isEmpty()) return ""
        val direct = sales.filter { !it.fromOrder }.sumOf { it.total }
        val fromOrders = sales.filter { it.fromOrder }.sumOf { it.total }
        return "🛒 Ventes directes : ${CurrencyFormatter.format(direct)}  •  🕑 Via commande : ${CurrencyFormatter.format(fromOrders)}"
    }

    private fun paymentBreakdown(sales: List<Sale>): String {
        if (sales.isEmpty()) return "Aucune vente"
        val byMethod = sales.groupBy { it.paymentMethod }
        return listOf("Espèces", "Orange Money", "Wave").mapNotNull { method ->
            val total = byMethod[method]?.sumOf { it.total } ?: return@mapNotNull null
            "$method : ${CurrencyFormatter.format(total)}"
        }.joinToString("  •  ")
    }

    override fun onDestroyView() {
        super.onDestroyView()
        listener?.remove()
        ingredientsListener?.remove()
        productsListener?.remove()
        clientsListener?.remove()
        clientsRender = null
        _binding = null
    }
}

private class TopProductAdapter(
    private val items: List<Triple<String, Long, Double>>
) : RecyclerView.Adapter<TopProductAdapter.VH>() {

    inner class VH(val binding: ItemSaleBinding) : RecyclerView.ViewHolder(binding.root)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemSaleBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val (name, qty, total) = items[position]
        holder.binding.tvSaleName.text = name
        holder.binding.tvSaleDetails.text = "Vendu: $qty  •  ${CurrencyFormatter.format(total)}"
        holder.binding.tvSalePayment.text = ""
        holder.binding.viewPaymentDot.visibility = android.view.View.GONE
    }

    override fun getItemCount() = items.size
}
