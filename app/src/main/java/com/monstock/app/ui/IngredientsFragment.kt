package com.monstock.app.ui

import android.graphics.Color
import android.os.Bundle
import android.text.InputType
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.Fragment
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.firebase.firestore.ListenerRegistration
import com.monstock.app.R
import com.monstock.app.adapter.IngredientAdapter
import com.monstock.app.databinding.DialogAddIngredientBinding
import com.monstock.app.databinding.DialogEditQuantityBinding
import com.monstock.app.databinding.DialogIngredientHistoryBinding
import com.monstock.app.databinding.DialogIngredientHistoryDetailBinding
import com.monstock.app.databinding.FragmentIngredientsBinding
import com.monstock.app.model.ExpenseNote
import com.monstock.app.model.Ingredient
import com.monstock.app.model.IngredientHistoryEntry
import com.monstock.app.util.CurrencyFormatter
import com.monstock.app.util.DeleteGuard
import com.monstock.app.util.FirebaseRepo
import com.monstock.app.util.ShopPrefs
import com.monstock.app.util.TableZoom
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

class IngredientsFragment : Fragment() {

    private var _binding: FragmentIngredientsBinding? = null
    private val binding get() = _binding!!
    private lateinit var repo: FirebaseRepo
    private lateinit var adapter: IngredientAdapter
    private var listener: ListenerRegistration? = null

    // Liste la plus récente reçue du listener, utilisée par le bouton ⛓️ pour reporter les stocks.
    private var currentIngredients: List<Ingredient> = emptyList()

    // Zoom de l'affichage et historique (⛓️) servant au calcul « TTC d'hier ».
    private var zoom = 1f
    private var historyEntries: List<IngredientHistoryEntry> = emptyList()
    private var lastHistoryLoad = 0L

    private val dateFormat = SimpleDateFormat("dd/MM/yyyy 'à' HH:mm", Locale.FRANCE)

    override fun onCreateView(
        inflater: LayoutInflater, container: ViewGroup?, savedInstanceState: Bundle?
    ): View {
        _binding = FragmentIngredientsBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val shopCode = ShopPrefs.getShopCode(requireContext()) ?: return
        repo = FirebaseRepo(shopCode)

        binding.btnValidateStock.setOnClickListener { confirmValidateAllStocks() }
        binding.btnHistory.setOnClickListener { showHistoryDialog() }

        adapter = IngredientAdapter(
            items = emptyList(),
            onEdit = { showEditDialog(it) },
            onDelete = { ingredient ->
                DeleteGuard.confirmDelete(requireContext(), ingredient.name) {
                    repo.deleteIngredient(ingredient.id) { msg ->
                        android.widget.Toast.makeText(requireContext(), msg, android.widget.Toast.LENGTH_LONG).show()
                    }
                }
            },
            onEditStockActuel = { ingredient ->
                showQuickEditDialog(
                    title = "Stock actuel : ${ingredient.name}",
                    currentValue = ingredient.stockActuel,
                    stockActuelRef = ingredient.stockActuel
                ) { value -> repo.updateStockActuel(ingredient.id, value) { msg -> toastError(msg) } }
            },
            onEditAchat = { ingredient ->
                showQuickEditDialog(
                    title = "Achat du jour : ${ingredient.name}",
                    currentValue = ingredient.achatDuJour,
                    stockActuelRef = ingredient.stockActuel
                ) { value -> repo.updateAchatDuJour(ingredient.id, value) { msg -> toastError(msg) } }
            },
            onRename = { showRenameDialog(it) },
            onEditNouveauStock = { ingredient ->
                showQuickEditDialog(
                    title = "Nouveau stock : ${ingredient.name}",
                    currentValue = ingredient.nouveauStock,
                    stockActuelRef = ingredient.stockActuel
                ) { value -> repo.updateNouveauStock(ingredient.id, value) { msg -> toastError(msg) } }
            }
        )
        binding.recyclerView.layoutManager = LinearLayoutManager(requireContext())
        binding.recyclerView.adapter = adapter
        // Fluidité : pas d'animations sur chaque mise à jour, lignes gardées en réserve, taille connue d'avance.
        binding.recyclerView.itemAnimator = null
        binding.recyclerView.setHasFixedSize(true)
        binding.recyclerView.setItemViewCacheSize(20)

        // Zoom : 🔍− pour tout voir d'un coup, 🔍+ pour agrandir. Le réglage est mémorisé.
        val prefs = requireContext().getSharedPreferences("inventory_prefs", android.content.Context.MODE_PRIVATE)
        zoom = prefs.getFloat("zoom", 1f)
        val changeZoom = { dir: Int ->
            val steps = TableZoom.STEPS
            val idx = steps.indexOfFirst { it >= zoom - 0.001f }.let { if (it < 0) steps.size - 1 else it }
            zoom = steps[(idx + dir).coerceIn(0, steps.size - 1)]
            prefs.edit().putFloat("zoom", zoom).apply()
            applyZoom()
        }
        binding.btnZoomOut.setOnClickListener { changeZoom(-1) }
        binding.btnZoomIn.setOnClickListener { changeZoom(1) }
        applyZoom()
        loadHistory()

        binding.fabAdd.setOnClickListener { showAddDialog() }
        // Détail des marchandises dépensées, produit par produit, jour par jour.
        binding.btnGoodsDetail.setOnClickListener { openGoodsDetails() }
        binding.tvGoods.setOnClickListener { openGoodsDetails() }

        listener = repo.listenIngredients { ingredients ->
            currentIngredients = ingredients
            adapter.updateData(ingredients)
            // Après un ⛓️ (ou toutes les 20 secondes au plus), on relit l'historique pour « TTC d'hier ».
            if (System.currentTimeMillis() - lastHistoryLoad > 20_000) loadHistory()
            binding.tvEmpty.visibility = if (ingredients.isEmpty()) View.VISIBLE else View.GONE
            updateTotals(ingredients)
        }
    }

    /**
     * Bouton ⛓️ : reporte "Nouveau stock" dans "Stock actuel" pour tous les produits,
     * puis remet "Nouveau stock" et "Achat du jour" à zéro. L'état du jour est d'abord
     * sauvegardé dans l'historique (bouton 💾). Action groupée et irréversible,
     * donc confirmation obligatoire avant de l'appliquer.
     */
    // Dépenses notées pour la journée en cours, ajoutées via le bouton 💰 avant de valider ⛓️.
    private val pendingExpenses = mutableListOf<ExpenseNote>()

    private fun confirmValidateAllStocks() {
        if (currentIngredients.isEmpty()) return
        val density = resources.displayMetrics.density
        val padding = (20 * density).toInt()

        val container = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, (8 * density).toInt(), padding, 0)
        }
        val messageView = TextView(requireContext()).apply {
            text = "Cette journée sera d'abord enregistrée dans l'historique (💾).\n\n" +
                "Ensuite, pour chaque produit : le \"Nouveau stock\" remplacera le \"Stock actuel\", " +
                "puis \"Nouveau stock\" et \"Achat du jour\" repasseront à 0.\n\nCette action ne peut pas être annulée."
            textSize = 15f
        }
        val expensesBtn = TextView(requireContext()).apply {
            textSize = 15f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(android.graphics.Color.parseColor("#2196F3"))
            setPadding(0, (16 * density).toInt(), 0, (8 * density).toInt())
        }
        fun refreshExpensesLabel() {
            expensesBtn.text = if (pendingExpenses.isEmpty()) {
                "💰 Dépenses — appuyer pour noter"
            } else {
                "💰 Dépenses (${pendingExpenses.size}) : ${CurrencyFormatter.format(pendingExpenses.sumOf { it.amount })}"
            }
        }
        refreshExpensesLabel()
        expensesBtn.setOnClickListener { showExpensesDialog { refreshExpensesLabel() } }

        container.addView(messageView)
        container.addView(expensesBtn)

        AlertDialog.Builder(requireContext())
            .setTitle("Reporter le nouveau stock ?")
            .setView(container)
            .setPositiveButton("Valider") { _, _ ->
                repo.validateAllStocks(currentIngredients, pendingExpenses.toList()) { msg -> toastError(msg) }
                pendingExpenses.clear()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Petit menu pour noter les dépenses de la journée : liste + ajout d'une note (texte + montant). */
    private fun showExpensesDialog(onChanged: () -> Unit) {
        val density = resources.displayMetrics.density
        val container = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            setPadding((16 * density).toInt(), (16 * density).toInt(), (16 * density).toInt(), 0)
        }
        val listContainer = LinearLayout(requireContext()).apply { orientation = LinearLayout.VERTICAL }
        val addRow = TextView(requireContext()).apply {
            text = "➕ Ajouter une dépense"
            textSize = 15f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setTextColor(android.graphics.Color.parseColor("#2196F3"))
            setPadding(0, (12 * density).toInt(), 0, (12 * density).toInt())
        }

        lateinit var dialog: AlertDialog

        fun renderList() {
            listContainer.removeAllViews()
            if (pendingExpenses.isEmpty()) {
                listContainer.addView(TextView(requireContext()).apply {
                    text = "Aucune dépense notée pour l'instant."
                    setTextColor(android.graphics.Color.parseColor("#888888"))
                    textSize = 13f
                })
            }
            pendingExpenses.forEachIndexed { index, expense ->
                val row = LinearLayout(requireContext()).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = android.view.Gravity.CENTER_VERTICAL
                    setPadding(0, (6 * density).toInt(), 0, (6 * density).toInt())
                }
                val textView = TextView(requireContext()).apply {
                    text = "${expense.note} — ${CurrencyFormatter.format(expense.amount)}"
                    textSize = 14f
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val deleteView = TextView(requireContext()).apply {
                    text = "🗑"
                    textSize = 16f
                    setOnClickListener {
                        pendingExpenses.removeAt(index)
                        renderList()
                        onChanged()
                    }
                }
                row.addView(textView)
                row.addView(deleteView)
                listContainer.addView(row)
            }
        }
        renderList()

        addRow.setOnClickListener {
            val noteInput = EditText(requireContext()).apply { hint = "Ex: transport, réparation..." }
            val amountInput = EditText(requireContext()).apply {
                hint = "Montant"
                inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            }
            val inputContainer = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.VERTICAL
                val p = (16 * density).toInt()
                setPadding(p, p, p, 0)
                addView(noteInput)
                addView(amountInput)
            }
            AlertDialog.Builder(requireContext())
                .setTitle("Nouvelle dépense")
                .setView(inputContainer)
                .setPositiveButton(R.string.save) { _, _ ->
                    val note = noteInput.text.toString().trim()
                    val amount = amountInput.text.toString().toDoubleOrNull() ?: 0.0
                    if (note.isNotEmpty()) {
                        pendingExpenses.add(ExpenseNote(note, amount))
                        renderList()
                        onChanged()
                    }
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }

        container.addView(listContainer)
        container.addView(addRow)

        dialog = AlertDialog.Builder(requireContext())
            .setTitle("Dépenses de la journée")
            .setView(container)
            .setPositiveButton("Fermer", null)
            .create()
        dialog.show()
    }

    /** Bouton 💾 : liste des journées enregistrées, la plus récente en premier. */
    private fun showHistoryDialog() {
        repo.getIngredientHistory(
            onResult = { entries -> renderHistoryDialog(entries) },
            onError = { msg -> toastError(msg) }
        )
    }

    private fun renderHistoryDialog(entries: List<IngredientHistoryEntry>) {
        val dialogBinding = DialogIngredientHistoryBinding.inflate(layoutInflater)
        dialogBinding.llHistoryEntries.removeAllViews()

        if (entries.isEmpty()) {
            dialogBinding.tvHistoryEmpty.visibility = View.VISIBLE
        } else {
            dialogBinding.tvHistoryEmpty.visibility = View.GONE
            entries.forEach { entry -> dialogBinding.llHistoryEntries.addView(buildHistoryRow(entry)) }
        }

        AlertDialog.Builder(requireContext())
            .setTitle("Historique des journées")
            .setView(dialogBinding.root)
            .setPositiveButton(R.string.cancel, null)
            .show()
    }

    private fun buildHistoryRow(entry: IngredientHistoryEntry): LinearLayout {
        val density = resources.displayMetrics.density
        val row = LinearLayout(requireContext()).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
            setPadding((12 * density).toInt(), (10 * density).toInt(), (12 * density).toInt(), (10 * density).toInt())
            setBackgroundColor(Color.parseColor("#F2F2F2"))
            val margin = (6 * density).toInt()
            (layoutParams as LinearLayout.LayoutParams).setMargins(0, 0, 0, margin)
            isClickable = true
            isFocusable = true
        }
        val dateView = TextView(requireContext()).apply {
            text = dateFormat.format(Date(entry.timestamp))
            textSize = 15f
            setTextColor(Color.parseColor("#222222"))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        val summaryView = TextView(requireContext()).apply {
            val chiffres = entry.totalChiffres
            val expensesSuffix = if (entry.expenses.isEmpty()) "" else " • 💰 ${CurrencyFormatter.format(entry.totalExpenses)}"
            text = if (chiffres >= 0) {
                "Achat : ${CurrencyFormatter.format(entry.totalAchat)} • Nouveau stock : ${CurrencyFormatter.format(entry.totalNouveau)} • BNF ${CurrencyFormatter.format(chiffres)}$expensesSuffix"
            } else {
                "Achat : ${CurrencyFormatter.format(entry.totalAchat)} • Nouveau stock : ${CurrencyFormatter.format(entry.totalNouveau)} • − ${CurrencyFormatter.format(abs(chiffres))}$expensesSuffix"
            }
            textSize = 13f
            setTextColor(if (chiffres >= 0) Color.parseColor("#2E7D32") else Color.parseColor("#C62828"))
        }
        row.addView(dateView)
        row.addView(summaryView)
        row.setOnClickListener { showHistoryDetailDialog(entry) }
        return row
    }

    /** Détail produit par produit d'une journée enregistrée dans l'historique. */
    private fun showHistoryDetailDialog(entry: IngredientHistoryEntry) {
        val dialogBinding = DialogIngredientHistoryDetailBinding.inflate(layoutInflater)
        dialogBinding.llDetailItems.removeAllViews()

        entry.items.forEach { item ->
            val row = LinearLayout(requireContext()).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
                )
                val margin = (8 * resources.displayMetrics.density).toInt()
                (layoutParams as LinearLayout.LayoutParams).setMargins(0, 0, 0, margin)
            }
            val nameView = TextView(requireContext()).apply {
                text = item.name
                textSize = 15f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            }
            val detailView = TextView(requireContext()).apply {
                val diff = item.chiffreValue
                val chiffresText = if (diff >= 0) "BNF ${CurrencyFormatter.format(diff)}" else "− ${CurrencyFormatter.format(abs(diff))}"
                text = "Stock actuel : ${CurrencyFormatter.format(item.stockActuel)} • " +
                    "Achat : ${CurrencyFormatter.format(item.achatDuJour)} • " +
                    "Nouveau stock : ${CurrencyFormatter.format(item.nouveauStock)} • $chiffresText"
                textSize = 12f
                setTextColor(Color.parseColor("#666666"))
            }
            row.addView(nameView)
            row.addView(detailView)
            dialogBinding.llDetailItems.addView(row)
        }

        if (entry.expenses.isNotEmpty()) {
            val expensesTitle = TextView(requireContext()).apply {
                text = "💰 Dépenses de la journée"
                textSize = 15f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                val margin = (10 * resources.displayMetrics.density).toInt()
                setPadding(0, margin, 0, (4 * resources.displayMetrics.density).toInt())
            }
            dialogBinding.llDetailItems.addView(expensesTitle)
            entry.expenses.forEach { expense ->
                val expenseView = TextView(requireContext()).apply {
                    text = "• ${expense.note} — ${CurrencyFormatter.format(expense.amount)}"
                    textSize = 13f
                    setTextColor(Color.parseColor("#666666"))
                }
                dialogBinding.llDetailItems.addView(expenseView)
            }
            val expensesTotal = TextView(requireContext()).apply {
                text = "Total dépenses : ${CurrencyFormatter.format(entry.totalExpenses)}"
                textSize = 13f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setTextColor(Color.parseColor("#C62828"))
                setPadding(0, (4 * resources.displayMetrics.density).toInt(), 0, 0)
            }
            dialogBinding.llDetailItems.addView(expensesTotal)
        }

        val totalDiff = entry.totalChiffres
        dialogBinding.tvDetailTotal.text = if (totalDiff >= 0) {
            "Total : BNF ${CurrencyFormatter.format(totalDiff)}"
        } else {
            "Total : − ${CurrencyFormatter.format(abs(totalDiff))}"
        }
        dialogBinding.tvDetailTotal.setTextColor(
            if (totalDiff >= 0) Color.parseColor("#2E7D32") else Color.parseColor("#C62828")
        )

        AlertDialog.Builder(requireContext())
            .setTitle(dateFormat.format(Date(entry.timestamp)))
            .setView(dialogBinding.root)
            .setPositiveButton(R.string.cancel, null)
            .show()
    }

    private fun toastError(msg: String) {
        android.widget.Toast.makeText(requireContext(), msg, android.widget.Toast.LENGTH_LONG).show()
    }

    /** Totaux automatiques en bas du tableau, comme dans Excel. */
    private fun updateTotals(ingredients: List<Ingredient>) {
        val totalStockActuel = ingredients.sumOf { it.stockActuel }
        val totalAchat = ingredients.sumOf { it.achatDuJour }
        val totalNouveau = ingredients.sumOf { it.nouveauStock }
        val totalChiffres = ingredients.sumOf { it.chiffreValue }

        binding.tvTotalStock.text = "Stock actuel : ${CurrencyFormatter.format(totalStockActuel)}"
        binding.tvTotalAchat.text = "Achat du jour : ${CurrencyFormatter.format(totalAchat)}"
        binding.tvTotalNouveau.text = "Nouveau stock : ${CurrencyFormatter.format(totalNouveau)}"

        if (totalChiffres >= 0) {
            binding.tvTotalChiffres.text = "Chiffres : BNF ${CurrencyFormatter.format(totalChiffres)}"
            binding.tvTotalChiffres.setTextColor(android.graphics.Color.parseColor("#B9F6CA"))
        } else {
            binding.tvTotalChiffres.text = "Chiffres : − ${CurrencyFormatter.format(abs(totalChiffres))}"
            binding.tvTotalChiffres.setTextColor(android.graphics.Color.parseColor("#FFCDD2"))
        }
    
        renderGoods(ingredients)
    }

    private fun showAddDialog() {
        val dialogBinding = DialogAddIngredientBinding.inflate(layoutInflater)
        AlertDialog.Builder(requireContext())
            .setTitle(R.string.add_ingredient)
            .setView(dialogBinding.root)
            .setPositiveButton(R.string.save) { _, _ ->
                val name = dialogBinding.etName.text.toString().trim()
                val price = dialogBinding.etPrice.text.toString().toDoubleOrNull() ?: 0.0
                val stockActuel = dialogBinding.etStockActuel.text.toString().toDoubleOrNull() ?: 0.0
                if (name.isNotEmpty()) {
                    repo.addIngredient(name, price, stockActuel) { msg -> toastError(msg) }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showEditDialog(ingredient: Ingredient) {
        val ctx = requireContext()
        val density = resources.displayMetrics.density
        fun field(label: String, value: String, numeric: Boolean): Pair<LinearLayout, EditText> {
            val input = EditText(ctx).apply {
                setText(value)
                setSingleLine()
                if (numeric) inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
                setSelectAllOnFocus(true)
            }
            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, (6 * density).toInt(), 0, 0)
                addView(TextView(ctx).apply { text = label; textSize = 12f })
                addView(input)
            }
            return box to input
        }
        val (nameBox, nameInput) = field("Nom du produit", ingredient.name, false)
        val (priceBox, priceInput) = field("Prix unitaire", ingredient.price.toString(), true)
        val (stockBox, stockInput) = field("Stock actuel (FCFA)", ingredient.stockActuel.toString(), true)
        val (achatBox, achatInput) = field("Achat du jour (FCFA)", ingredient.achatDuJour.toString(), true)
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val p = (20 * density).toInt()
            setPadding(p, (8 * density).toInt(), p, 0)
            addView(nameBox); addView(priceBox); addView(stockBox); addView(achatBox)
        }
        AlertDialog.Builder(ctx)
            .setTitle("Modifier le produit")
            .setView(root)
            .setPositiveButton(R.string.save) { _, _ ->
                val newName = nameInput.text.toString().trim()
                if (newName.isNotEmpty() && newName != ingredient.name) {
                    repo.updateIngredientName(ingredient.id, newName) { msg -> toastError(msg) }
                }
                val price = priceInput.text.toString().toDoubleOrNull() ?: ingredient.price
                val stockActuel = stockInput.text.toString().toDoubleOrNull() ?: ingredient.stockActuel
                val achat = achatInput.text.toString().toDoubleOrNull() ?: 0.0
                repo.updateIngredient(ingredient.id, price, stockActuel, achat) { msg -> toastError(msg) }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** Renommer rapidement un produit en touchant son nom dans le tableau. */
    private fun showRenameDialog(ingredient: Ingredient) {
        val ctx = requireContext()
        val density = resources.displayMetrics.density
        val input = EditText(ctx).apply {
            setText(ingredient.name)
            setSingleLine()
            setSelectAllOnFocus(true)
        }
        val box = LinearLayout(ctx).apply {
            setPadding((20 * density).toInt(), (8 * density).toInt(), (20 * density).toInt(), 0)
            addView(input, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        AlertDialog.Builder(ctx)
            .setTitle("Renommer le produit")
            .setView(box)
            .setPositiveButton(R.string.save) { _, _ ->
                val newName = input.text.toString().trim()
                if (newName.isNotEmpty() && newName != ingredient.name) {
                    repo.updateIngredientName(ingredient.id, newName) { msg -> toastError(msg) }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun applyZoom() {
        val d = resources.displayMetrics.density
        TableZoom.apply(binding.headerRow.root, zoom, 12f, 8f, 0f)
        val pad = (10 * zoom * d).toInt()
        binding.headerRow.root.setPadding(0, pad, 0, pad)
        val lp = binding.recyclerView.layoutParams
        lp.width = (TableZoom.BASE_TOTAL_DP * zoom * d).toInt()
        binding.recyclerView.layoutParams = lp
        adapter.zoom = zoom
    }

    private fun loadHistory() {
        lastHistoryLoad = System.currentTimeMillis()
        repo.getIngredientHistory(
            onResult = { entries ->
                historyEntries = entries
                if (_binding != null) renderGoods(currentIngredients)
            },
            onError = { }
        )
    }

    // ---------- Marchandises (tout sauf l'argent) : TTC d'aujourd'hui et d'hier ----------

    /** Les lignes « argent » (argent, argent élec, argent orange mny...) ne sont pas des marchandises. */
    private fun isCash(name: String): Boolean {
        val n = java.text.Normalizer.normalize(name, java.text.Normalizer.Form.NFD)
            .replace(Regex("\\p{M}+"), "").trim().lowercase()
        return n.startsWith("argent")
    }

    // ---------- Détail des marchandises dépensées : produit par produit, jour par jour ----------

    private fun openGoodsDetails() {
        // On relit l'historique (⛓️) pour avoir toutes les journées validées.
        repo.getIngredientHistory(
            onResult = { entries ->
                historyEntries = entries
                if (_binding != null) showGoodsDetailDialog()
            },
            onError = { msg -> toastError(msg) }
        )
    }

    private fun showGoodsDetailDialog() {
        val ctx = requireContext()
        val density = resources.displayMetrics.density
        val dateFmt = SimpleDateFormat("EEEE dd/MM/yyyy", Locale.FRENCH)
        fun num(v: Double) = CurrencyFormatter.format(v).replace(Regex("\\s*FCFA"), "").trim()

        // Page 0 = aujourd'hui (en cours), puis chaque journée validée avec ⛓️, de la plus récente à la plus ancienne.
        val titles = mutableListOf("Aujourd'hui (en cours)")
        val pages = mutableListOf(
            currentIngredients.filterNot { isCash(it.name) }.map { GoodsRow(it.name, it.stockActuel, it.achatDuJour, it.nouveauStock) }
        )
        historyEntries.sortedByDescending { it.timestamp }.forEach { e ->
            titles.add(dateFmt.format(Date(e.timestamp)).replaceFirstChar { it.uppercase() })
            pages.add(e.items.filterNot { isCash(it.name) }.map { GoodsRow(it.name, it.stockActuel, it.achatDuJour, it.nouveauStock) })
        }

        var index = 0
        var render: () -> Unit = {}

        fun label(value: String, size: Float, color: String, bold: Boolean = false) = TextView(ctx).apply {
            text = value
            textSize = size
            setTextColor(android.graphics.Color.parseColor(color))
            if (bold) setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        fun card() = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (6 * density).toInt() }
            setPadding((12 * density).toInt(), (10 * density).toInt(), (12 * density).toInt(), (10 * density).toInt())
            setBackgroundColor(android.graphics.Color.parseColor("#F2F2F2"))
        }

        val older = label("◀", 24f, "#FFFFFF", true).apply {
            gravity = android.view.Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams((56 * density).toInt(), (48 * density).toInt())
        }
        val newer = label("▶", 24f, "#FFFFFF", true).apply {
            gravity = android.view.Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams((56 * density).toInt(), (48 * density).toInt())
        }
        val title = label("", 15f, "#FFFFFF", true).apply {
            gravity = android.view.Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val nav = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            addView(older); addView(title); addView(newer)
        }
        val counter = label("", 12f, "#BBBBBB").apply { gravity = android.view.Gravity.CENTER }
        val list = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            val p = (16 * density).toInt()
            setPadding(p, p / 2, p, 0)
            addView(nav); addView(counter)
            addView(list.apply { setPadding(0, (8 * density).toInt(), 0, (12 * density).toInt()) })
        }

        older.setOnClickListener { if (index < pages.size - 1) { index++; render() } }
        newer.setOnClickListener { if (index > 0) { index--; render() } }

        render = {
            title.text = titles[index]
            counter.text = "${index + 1} / ${pages.size}  •  ◀ jours précédents · jours suivants ▶"
            older.alpha = if (index < pages.size - 1) 1f else 0.25f
            newer.alpha = if (index > 0) 1f else 0.25f
            list.removeAllViews()

            val rows = pages[index].filter { it.stock != 0.0 || it.achat != 0.0 || it.nouveau != 0.0 }
                .sortedByDescending { it.depense }
            val ttc = rows.sumOf { it.stock + it.achat }
            val newStock = rows.sumOf { it.nouveau }
            val spent = rows.sumOf { it.depense }

            val summary = card()
            if (rows.isEmpty()) {
                summary.addView(label(
                    if (index == 0 && historyEntries.isEmpty()) "Rien à afficher. Appuie sur ⛓️ en fin de journée pour garder le détail de chaque jour."
                    else "Aucun produit ce jour-là.", 14f, "#666666"
                ))
            } else {
                summary.addView(label("Marchandises dépensées : ${CurrencyFormatter.format(spent)}", 16f, "#EF6C00", true))
                summary.addView(label("Stock actuel + achats : ${CurrencyFormatter.format(ttc)}", 13f, "#444444"))
                summary.addView(label("Nouveau stock : ${CurrencyFormatter.format(newStock)}", 13f, "#444444"))
                if (index == 0 && rows.any { it.nouveau == 0.0 && it.stock + it.achat > 0.0 }) {
                    summary.addView(label(
                        "⚠️ Journée en cours : les produits sans nouveau stock comptent comme entièrement dépensés. Remplis le nouveau stock pour des chiffres justes.",
                        12f, "#C62828"
                    ))
                }
            }
            list.addView(summary)

            rows.forEach { r ->
                val c = card()
                c.addView(label(r.name, 15f, "#222222", true))
                c.addView(label("Stock ${num(r.stock)} + Achat ${num(r.achat)} − Nouveau ${num(r.nouveau)}", 13f, "#555555"))
                val d = r.depense
                c.addView(
                    when {
                        d > 0.0 -> label("= ${CurrencyFormatter.format(d)} dépensé", 14f, "#EF6C00", true)
                        d < 0.0 -> label("Stock en hausse de ${CurrencyFormatter.format(-d)}", 14f, "#1565C0", true)
                        else -> label("Rien dépensé", 14f, "#777777", true)
                    }
                )
                list.addView(c)
            }
            list.addView(label("Dépensé = stock actuel + achat du jour − nouveau stock (argent exclu).", 12f, "#BBBBBB").apply {
                setPadding(0, (4 * density).toInt(), 0, 0)
            })
        }
        render()

        val scroll = android.widget.ScrollView(ctx).apply { addView(root) }
        AlertDialog.Builder(ctx)
            .setTitle("📦 Dépenses par produit")
            .setView(scroll)
            .setPositiveButton("Fermer", null)
            .show()
    }

    private fun renderGoods(ingredients: List<Ingredient>) {
        if (_binding == null) return
        val goods = ingredients.filterNot { isCash(it.name) }
        val stock = goods.sumOf { it.stockActuel }
        val achat = goods.sumOf { it.achatDuJour }
        val nouveau = goods.sumOf { it.nouveauStock }
        val fmt = { v: Double -> CurrencyFormatter.format(v) }

        val sb = StringBuilder()
        sb.append("<b>📦 MARCHANDISES</b><br><small>(sans l'argent • touche = détail)</small><br>")
        // Les achats du jour s'ajoutent automatiquement aux marchandises d'aujourd'hui.
        sb.append("<small>TTC aujourd'hui</small><br><b>${fmt(stock + achat)}</b><br><small>dont achats : ${fmt(achat)}</small><br>")

        val last = historyEntries.maxByOrNull { it.timestamp }
        if (last != null) {
            val lastGoods = last.items.filterNot { isCash(it.name) }
            val lStock = lastGoods.sumOf { it.stockActuel }
            val lAchat = lastGoods.sumOf { it.achatDuJour }
            val lNouveau = lastGoods.sumOf { it.nouveauStock }
            val cal = java.util.Calendar.getInstance()
            cal.add(java.util.Calendar.DAY_OF_YEAR, -1)
            val dayFmt = SimpleDateFormat("yyyyMMdd", Locale.FRANCE)
            val isYesterday = dayFmt.format(Date(last.timestamp)) == dayFmt.format(cal.time)
            val label = if (isYesterday) "TTC hier" else "TTC du ${SimpleDateFormat("dd/MM", Locale.FRANCE).format(Date(last.timestamp))}"
            sb.append("<small>$label</small><br><b>${fmt(lStock + lAchat)}</b><br><small>dont achats : ${fmt(lAchat)}</small><br><small>dépensé : ${fmt(lStock + lAchat - lNouveau)}</small><br>")
        } else {
            sb.append("<small>TTC hier</small><br><b>—</b><br>")
        }
        // Les produits ajoutés au « Nouveau stock » forment les nouvelles marchandises.
        sb.append("<small>Nouvelles marchandises</small><br><b>${fmt(nouveau)}</b>")
        val html = sb.toString()
        binding.tvGoods.text = if (android.os.Build.VERSION.SDK_INT >= 24) {
            android.text.Html.fromHtml(html, android.text.Html.FROM_HTML_MODE_LEGACY)
        } else {
            @Suppress("DEPRECATION")
            android.text.Html.fromHtml(html)
        }
    }

    /** Édition rapide en appuyant directement sur une colonne du tableau (Stock actuel, Achat du jour, Nouveau stock). */
    private fun showQuickEditDialog(title: String, currentValue: Double, stockActuelRef: Double, onSave: (Double) -> Unit) {
        val density = resources.displayMetrics.density
        val padding = (16 * density).toInt()

        val container = android.widget.LinearLayout(requireContext()).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(padding, padding, padding, 0)
        }
        // Rappel toujours visible, quelle que soit la case éditée, pour avoir le repère sous les yeux.
        val refView = android.widget.TextView(requireContext()).apply {
            text = "Stock actuel : ${CurrencyFormatter.format(stockActuelRef)}"
            textSize = 13f
            setTextColor(android.graphics.Color.parseColor("#888888"))
            setPadding(0, 0, 0, (8 * density).toInt())
        }
        val input = EditText(requireContext())
        input.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        // Pas de "0.0" pré-rempli : champ vide quand la valeur actuelle est 0, pour taper directement.
        input.setText(if (currentValue == 0.0) "" else currentValue.toString())

        container.addView(refView)
        container.addView(input)

        AlertDialog.Builder(requireContext())
            .setTitle(title)
            .setView(container)
            .setPositiveButton(R.string.save) { _, _ ->
                val value = input.text.toString().toDoubleOrNull() ?: currentValue
                onSave(value)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    override fun onDestroyView() {
        super.onDestroyView()
        listener?.remove()
        _binding = null
    }
}

/** Une ligne du détail des marchandises : dépensé = stock actuel + achat du jour − nouveau stock. */
private data class GoodsRow(val name: String, val stock: Double, val achat: Double, val nouveau: Double) {
    val depense: Double get() = stock + achat - nouveau
}
