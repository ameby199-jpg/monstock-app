package com.monstock.app.model

/** Fiche client enregistrée (note, blocage). Les statistiques viennent des ventes. */
data class Client(
    var id: String = "",
    var name: String = "",
    var phone: String = "",
    var note: String = "",
    var blocked: Boolean = false
)

/** Clé d'un client : les 9 derniers chiffres de son numéro (même client avec ou sans indicatif pays). */
fun clientKey(phone: String): String = phone.filter { it.isDigit() }.takeLast(9)

/** Boutique ouverte ou fermée aux commandes en ligne, avec le message d'excuse affiché aux clients. */
data class ShopConfig(val open: Boolean = true, val message: String = "")
