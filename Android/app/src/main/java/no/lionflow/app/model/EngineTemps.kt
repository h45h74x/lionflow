package no.lionflow.app.model

import no.lionflow.app.api.num
import no.lionflow.app.api.obj
import no.lionflow.app.api.objects
import org.json.JSONObject

/**
 * The temperatures of a petrol or diesel engine (°C), for the cars that send them (seen on a Peugeot Traveller):
 * engines › type "Thermic" › extension › thermic › coolant / oil › temp. As old as the car's last report.
 */
object EngineTemps {
    fun coolant(raw: JSONObject): Double? = temp(raw, "coolant")
    fun oil(raw: JSONObject): Double? = temp(raw, "oil")

    private fun temp(raw: JSONObject, part: String): Double? =
        raw.optJSONArray("engines")?.objects().orEmpty()
            .firstNotNullOfOrNull { it.obj("extension", "thermic", part)?.num("temp") }
            // Far outside what an engine can have: a "no reading" code, not a temperature.
            ?.takeIf { it > -40.0 && it < 200.0 }
}
