package dev.catchdev.example

/** A café near you. CafeFinder has no server of its own: these are made up. */
class Cafe(val id: String, val name: String, val area: String, val menu: List<String>)

val CAFES = listOf(
    Cafe("1", "Kiln Coffee", "Old Town", listOf("Flat white", "Cardamom bun")),
    Cafe("2", "Daily Grind", "Harbour", listOf("Espresso", "Cheese toastie")),
    Cafe("3", "The Roastery", "Station Road", listOf("Filter coffee", "Banana bread")),
    Cafe("4", "Moss & Bean", "Riverside", listOf("Oat latte", "Carrot cake")),
)

/** The cafés a member keeps. */
val FAVOURITES = listOf(CAFES[0], CAFES[3])
