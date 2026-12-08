package com.monstock.app.util

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Messages WhatsApp envoyés au client d'une commande en ligne. */
object ClientMessages {
    data class Line(val quantity: Long, val name: String, val options: String, val total: Double)

    fun orderNumber(onlineId: String, fallback: String = ""): String =
        onlineId.ifBlank { fallback }.takeLast(5).uppercase()

    /** Quand on touche « Prendre » : la commande est prise en charge. */
    fun taken(customer: String, number: String, lines: List<Line>, total: Double): String {
        val sb = StringBuilder()
        if (customer.isNotBlank()) sb.append("Bonjour $customer 👋\n\n")
        sb.append("✅ *${Brand.NAME}* — votre commande N° $number est *prise en charge*.\n")
        lines.forEach { l ->
            sb.append("• ${l.quantity} × ${l.name}\n")
            if (l.options.isNotBlank()) sb.append("   ↳ ${l.options}\n")
        }
        sb.append("\n💰 Total : ${CurrencyFormatter.format(total)}\n")
        sb.append("Nous préparons votre commande et nous vous prévenons dès qu'elle est prête. Merci !")
        return sb.toString()
    }

    /** Quand on touche « Prêt » : le reçu. */
    fun ready(
        customer: String, number: String, timestamp: Long, lines: List<Line>, total: Double,
        payment: String, paid: Boolean, note: String
    ): String {
        val dateFmt = SimpleDateFormat("dd/MM/yyyy 'à' HH:mm", Locale.FRENCH)
        val sb = StringBuilder()
        if (customer.isNotBlank()) sb.append("Bonjour $customer 👋\n\n")
        sb.append("🧾 *${Brand.NAME}* — Reçu\n")
        sb.append("N° $number • ${dateFmt.format(Date(timestamp))}\n")
        sb.append("━━━━━━━━━━━━\n")
        lines.forEach { l ->
            sb.append("${l.quantity} × ${l.name} — ${CurrencyFormatter.format(l.total)}\n")
            if (l.options.isNotBlank()) sb.append("   ↳ ${l.options}\n")
        }
        sb.append("━━━━━━━━━━━━\n")
        sb.append(
            if (paid) "✅ *PAYÉ : ${CurrencyFormatter.format(total)}*\n"
            else "💰 *Total à payer : ${CurrencyFormatter.format(total)}*\n"
        )
        if (payment.isNotBlank()) sb.append("Paiement : $payment\n")
        if (note.isNotBlank()) sb.append("📝 $note\n")
        sb.append("\n✅ Votre commande est prête. Merci de votre confiance !")
        return sb.toString()
    }
}
