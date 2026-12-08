package com.monstock.app.model

data class Sale(
    var id: String = "",
    var productId: String = "",
    var productName: String = "",
    var quantity: Long = 0,
    var unitPrice: Double = 0.0,
    var costPrice: Double = 0.0,
    var total: Double = 0.0,
    var timestamp: Long = 0,
    // Pour une vente issue d'une commande : heure à laquelle la commande a été passée
    // (timestamp = heure à laquelle elle a été prise / vendue).
    var orderTimestamp: Long = 0,
    var paymentMethod: String = "Espèces",
    var fromOrder: Boolean = false,
    var employeeName: String = "",
    // Profil du client choisi au moment de la vente/commande (emoji : 👨 👩 👦 👧), affiché dans Ventes.
    var customerProfile: String = "",
    // Pour une vente issue d'une commande en ligne : nom et téléphone du client.
    var customerName: String = "",
    var customerPhone: String = "",
    var note: String = "",
    // Options choisies par le client en ligne (piment, mayo...).
    var options: String = "",
    var paid: Boolean = false,
    // Commande en ligne : identifiant côté client (pour lui envoyer « prise en charge » / « prête ») et état prêt.
    var onlineId: String = "",
    var ready: Boolean = false,
    var ownerId: String = "",
    // Pour l'affichage dans Ventes : les ventes prises ensemble (même commande / même panier) sont
    // regroupées dans une seule carte ; ce champ contient alors toutes leurs lignes.
    var members: List<Sale> = emptyList()
)
