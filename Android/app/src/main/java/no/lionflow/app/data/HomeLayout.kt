package no.lionflow.app.data

/**
 * What the home screens show, and in which order: the phone's cards, the watch's rows, and Android Auto's tiles and
 * status lines. Kept as plain lists of ids in the settings, so a part added later simply shows up at the end.
 */
object HomeLayout {
    /** [needs]: "battery" for parts only cars with a traction battery have, "fuel" for cars with a tank, "climate" for cars LionFlow can pre-heat or cool, "garage" once a garage door is set up, "" for all. */
    data class Item(val id: String, val title: String, val note: String = "", val needs: String = "")

    val PHONE = listOf(
        Item("warnings", "Warnings from the car", "Only there when the car reports one"),
        Item("battery", "Battery or fuel level"),
        Item("lock", "Locked or unlocked"),
        Item("actions", "Lock, lights, horn and Find car"),
        Item("parked", "Where the car is parked", "Address, which way it faces, walking directions"),
        Item("trips", "Trips"),
        Item("climate", "Climate", needs = "climate"),
        Item("service", "Next service"),
        Item("fuel", "Fuel this month", "Distance, litres and cost", needs = "fuel"),
        Item("charging", "Charging", "State, speed and limit", needs = "battery"),
        Item("monthCost", "Charging this month", "Energy and cost, home and away", needs = "battery"),
        Item("cardata", "Car data", "Odometer, outside temperature, 12 V battery and all the rest"),
        Item("garage", "Garage door", "Open or close it from Home", needs = "garage"),
    )
    const val PHONE_HIDDEN = "charging,monthCost,garage"

    val WATCH = listOf(
        Item("distance", "Distance today and yesterday"),
        Item("lock", "Lock and unlock"),
        Item("flash", "Flash the lights"),
        Item("preheat", "Pre-heating", needs = "battery"),
        Item("place", "Where the car is"),
        Item("doors", "Doors and windows"),
        Item("odometer", "Odometer"),
        Item("outside", "Outside temperature"),
        Item("service", "Next service"),
        Item("garage", "Garage door", "Open or close it from the watch", needs = "garage"),
    )
    const val WATCH_HIDDEN = "doors,odometer,outside,service"

    val CAR = listOf(
        Item("plan", "Plan a trip", needs = "battery"),
        Item("live", "Live map", "Without a destination"),
        Item("chargers", "Chargers and fuel stations"),
        Item("saved", "Saved routes"),
        Item("trips", "Previous trips"),
        Item("info", "Car Info"),
        Item("speed", "Speed", "A dial as big as the battery, on the right"),
        Item("photo", "Car photo", "Your photo from the phone app, on the right"),
        Item("doors", "Doors and lock", "A line next to the battery"),
        Item("charging", "Charging state", "A line next to the battery", needs = "battery"),
        Item("outside", "Outside temperature", "A line next to the battery"),
        Item("odometer", "Odometer", "A line next to the battery"),
        Item("service", "Next service", "A line next to the battery"),
        Item("clock", "Clock", "The time, above the speed"),
    )
    const val CAR_HIDDEN = "odometer,service"

    /**
     * The buttons at the top right of LionFlow's start screen in the car. [needs] "norway": NRK TV is only offered
     * in Norway; "routes": the record button only while route recording is on (Settings → Route tracking). Android Auto has room for [CAR_BUTTONS_MAX]: the first ones that are on are shown.
     */
    val CAR_BUTTONS = listOf(
        Item("theme", "Light or dark look", "The sun or the moon"),
        Item("refresh", "Refresh", "The screen also updates itself every 10 seconds"),
        Item("garage", "Garage door", "Asks before anything moves", needs = "garage"),
        Item("youtube", "YouTube", "While parked"),
        Item("nrk", "NRK TV", "In Norway, while parked", needs = "norway"),
        Item("plan", "Plan a trip", needs = "battery"),
        Item("chargers", "Chargers and fuel stations"),
        Item("trips", "Previous trips"),
        Item("info", "Car Info"),
        Item("record", "Record route", "Starts or stops recording this drive's route; red while it records", needs = "routes"),
    )
    const val CAR_BUTTONS_HIDDEN = "plan,chargers,trips,info"
    const val CAR_BUTTONS_MAX = 4

    /**
     * The car's top right buttons to show, in order: the ones that are on and [applies] to this car, at most [max].
     * Not arranged by hand and too many: refresh gives way first, as the screen updates itself.
     */
    fun carButtons(s: AppSettings, max: Int = CAR_BUTTONS_MAX, applies: (Item) -> Boolean): List<String> {
        val h = hidden(s.carButtonHidden)
        val list = ordered(CAR_BUTTONS, s.carButtonOrder).filter { it.id !in h && applies(it) }.map { it.id }.toMutableList()
        if (s.carButtonOrder.isEmpty() && list.size > max) list.remove("refresh")
        return list.take(max)
    }

    /**
     * Where `id` stands in [all] arranged by [order], as a number to sort by. Ids not in [all] (parts that can't be
     * chosen) go right after [anchor], or at the end.
     */
    fun rank(all: List<Item>, order: String, id: String, anchor: String? = null): Double {
        val list = ordered(all, order)
        val i = list.indexOfFirst { it.id == id }
        if (i >= 0) return i.toDouble()
        val a = anchor?.let { x -> list.indexOfFirst { it.id == x } } ?: -1
        return if (a >= 0) a + 0.5 else 1e6
    }

    /** Trips and Climate were one part until they could be shown and moved apart: an order or choice saved then means both. */
    const val TRIPS_CLIMATE = "tripsClimate"

    fun ids(csv: String): List<String> =
        csv.split(',').map { it.trim() }.filter { it.isNotEmpty() }.flatMap { if (it == TRIPS_CLIMATE) listOf("trips", "climate") else listOf(it) }
    fun hidden(csv: String): Set<String> = ids(csv).toSet()

    /** [all] in the user's [order]; parts the order doesn't mention keep their usual place at the end. */
    fun ordered(all: List<Item>, order: String): List<Item> {
        val o = ids(order)
        return all.sortedBy { item -> o.indexOf(item.id).let { if (it < 0) 1000 + all.indexOf(item) else it } }
    }

    /** The phone's cards to draw, top to bottom. */
    fun phoneCards(s: AppSettings): List<String> {
        val h = hidden(s.homeHidden)
        return ordered(PHONE, s.homeOrder).map { it.id }.filter { it !in h }
    }

    /**
     * The phone's [cards] as Home draws them: Trips and Climate right after each other share one row, each half the
     * width ("trips+climate", or "climate+trips"); apart, each is a card of its own.
     */
    fun rows(cards: List<String>): List<String> {
        val out = mutableListOf<String>()
        var i = 0
        while (i < cards.size) {
            val a = cards[i]
            val b = cards.getOrNull(i + 1)
            if ((a == "trips" && b == "climate") || (a == "climate" && b == "trips")) { out += "$a+$b"; i += 2 } else { out += a; i++ }
        }
        return out
    }

    /** Moves [id] one step up or down among the parts that apply to this car, and returns the new order. */
    fun move(all: List<Item>, order: String, id: String, up: Boolean, applies: (Item) -> Boolean): String {
        val list = ordered(all, order).toMutableList()
        val i = list.indexOfFirst { it.id == id }
        if (i < 0) return order
        var j = i + if (up) -1 else 1
        while (j in list.indices && !applies(list[j])) j += if (up) -1 else 1
        if (j !in list.indices) return order
        val item = list.removeAt(i)
        list.add(j, item)
        return list.joinToString(",") { it.id }
    }

    fun toggle(hiddenCsv: String, id: String, show: Boolean): String {
        val h = ids(hiddenCsv).toMutableList()
        if (show) h.remove(id) else if (id !in h) h.add(id)
        return h.joinToString(",")
    }
}
