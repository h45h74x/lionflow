package no.lionflow.app.api

import no.lionflow.app.bluetooth.CeaLog
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import android.content.Context
import android.util.Base64
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import no.lionflow.app.bluetooth.BtVehicles
import no.lionflow.app.bluetooth.CarSources
import no.lionflow.app.data.SecureStore
import no.lionflow.app.data.SettingsStore
import no.lionflow.app.model.Trip
import no.lionflow.app.model.VehicleStatus
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.Locale

data class BrandConfig(
    val oauthUrl: String,
    val realm: String,
    val scheme: String,
    val locale: String,
    val clientId: String,
    val clientSecret: String,
    val culture: String,
) {
    val basicToken: String
        get() = Base64.encodeToString("$clientId:$clientSecret".toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
    val redirectUri: String get() = "$scheme://oauth2redirect/$culture"
}

object StellantisConfig {
    private var cache: JSONObject? = null

    private fun root(ctx: Context): JSONObject {
        cache?.let { return it }
        val text = ctx.assets.open("stellantis_configs.json").bufferedReader().use { it.readText() }
        return JSONObject(text).also { cache = it }
    }

    fun countries(ctx: Context, brand: no.lionflow.app.model.Brand): List<String> {
        val cfgs = root(ctx).getJSONObject(brand.jsonKey).getJSONObject("configs")
        return cfgs.keys().asSequence().toList().sorted()
    }

    fun load(ctx: Context, brand: no.lionflow.app.model.Brand, country: String): BrandConfig {
        val app = root(ctx).getJSONObject(brand.jsonKey)
        val cfgs = app.getJSONObject("configs")
        // Not every brand is available in every country: fall back to Norway, then to the first one listed.
        val cc = listOf(country, "NO", "GB").firstOrNull { cfgs.has(it) } ?: cfgs.keys().next()
        val c = cfgs.getJSONObject(cc)
        return BrandConfig(
            oauthUrl = app.getString("oauth_url"),
            realm = app.getString("realm"),
            scheme = app.getString("scheme"),
            locale = c.getString("locale"),
            clientId = c.getString("client_id"),
            clientSecret = c.getString("client_secret"),
            culture = cc.lowercase(),
        )
    }
}

internal enum class MildHybridDetection(val detected: Boolean = false) {
    VehicleMetadata(true), ModelName(true), OtherPowertrain, InsufficientMetadata,
}

data class Vehicle(
    val id: String,
    val vin: String,
    val motorization: String,
    val brand: String,
    val pictureUrl: String?,
    val maintenanceHref: String?,
    val modelLabel: String? = null,
    internal val legacyLabel: String? = null,
) {
    private val powertrain: String get() = motorization.filter(Char::isLetterOrDigit).lowercase(Locale.ROOT)
    private val labels: List<String> get() = listOfNotNull(modelLabel, legacyLabel).map {
        labelSeparator.replace(it.lowercase(Locale.ROOT), " ").trim()
    }
    private val reportsPlugInHybrid: Boolean get() = powertrain in plugInMotorizations ||
        (powertrain in ambiguousMotorizations && labels.any(plugInModel::containsMatchIn))

    internal val needsBranding: Boolean
        get() = (brand.isBlank() || brand.equals("Peugeot", ignoreCase = true)) &&
            mildHybridDetection == MildHybridDetection.InsufficientMetadata

    val reportsMildHybrid: Boolean
        get() = mildHybridDetection.detected

    internal fun isMildHybrid(manualOverride: Boolean?): Boolean = manualOverride ?: reportsMildHybrid

    internal fun kind(manualOverride: Boolean?): String = when {
        isMildHybrid(manualOverride) -> "48 V mild hybrid"
        reportsPlugInHybrid -> "Plug-in hybrid"
        powertrain in genericHybridMotorizations || reportsMildHybrid -> "Hybrid (type unknown)"
        powertrain in setOf("electric", "bev", "batteryelectricvehicle") -> "Electric"
        powertrain in setOf("thermal", "thermic", "fuel", "petrol", "gasoline", "diesel", "ice") -> "Petrol / diesel"
        else -> motorization.ifBlank { "Car" }
    }

    /** [plugInSeen]: this car has been seen plugged in or charging before, so it is a plug-in hybrid even when unplugged now. */
    internal fun parseStatus(status: JSONObject, maintenance: JSONObject?, manualOverride: Boolean?, plugInSeen: Boolean = false): VehicleStatus {
        // Off opts out of mild-hybrid handling and restores the standard status parser.
        val needsEvidence = manualOverride == null && !reportsPlugInHybrid && !plugInSeen && (powertrain in genericHybridMotorizations ||
            (powertrain in ambiguousMotorizations && status.optJSONArray("energies")?.objects()
                ?.any { it.optString("type") == "Fuel" } == true))
        return VehicleStatus.parse(status, maintenance, mildHybrid = isMildHybrid(manualOverride),
            requireChargingEvidence = needsEvidence)
    }

    internal val mildHybridDetection: MildHybridDetection
        get() {
            val powertrain = powertrain
            if (powertrain in mildHybridMotorizations) return MildHybridDetection.VehicleMetadata
            if (powertrain in otherMotorizations || powertrain in plugInMotorizations) return MildHybridDetection.OtherPowertrain
            val labels = labels
            if (labels.any(otherModel::containsMatchIn)) return MildHybridDetection.OtherPowertrain
            // The complete Peugeot model and transmission distinguish this version from a generic Hybrid.
            if (powertrain in ambiguousMotorizations && brand.equals("Peugeot", ignoreCase = true) &&
                labels.any(hybrid208::containsMatchIn)) return MildHybridDetection.ModelName
            return MildHybridDetection.InsufficientMetadata
        }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id); put("vin", vin); put("motorization", motorization); put("brand", brand)
        put("picture", pictureUrl ?: ""); put("maintenance", maintenanceHref ?: "")
        modelLabel?.let { put("modelLabel", it) }
        legacyLabel?.let { put("legacyLabel", it) }
    }

    internal fun withBrandingDetail(j: JSONObject?): Vehicle {
        if (j == null || j.metadataString("id")?.let { it != id } == true ||
            j.metadataString("vin")?.let { it != vin } == true) {
            return this
        }
        return withBranding(j)
    }

    private fun withBranding(j: JSONObject): Vehicle {
        val branding = j.obj("_embedded", "extension", "branding")
        val brandingLabel = branding?.metadataString("label")
        val label = j.metadataString("label")
        return copy(
            motorization = j.metadataString("motorization") ?: motorization,
            brand = branding?.metadataString("brand") ?: j.metadataString("brand") ?: brand,
            modelLabel = brandingLabel ?: label ?: modelLabel,
            legacyLabel = if (brandingLabel == null && label == null) legacyLabel
                else label?.takeIf { brandingLabel != null && it != brandingLabel },
        )
    }

    companion object {
        private val mildHybridMotorizations = setOf(
            "mhev", "mhev48v", "48vmhev", "mildhybrid", "mildhybridelectricvehicle", "48vmildhybrid", "mildhybrid48v",
            "48vhybrid", "hybrid48v",
        )
        private val plugInMotorizations = setOf("phev", "pluginhybrid", "pluginhybridelectricvehicle")
        private val otherMotorizations = setOf(
            "bev", "electric", "batteryelectricvehicle",
            "thermic", "thermal", "fuel", "petrol", "gasoline", "diesel", "ice", "hydrogen",
        )
        private val genericHybridMotorizations = setOf("hybrid", "hev", "hybridelectricvehicle", "fullhybrid")
        private val ambiguousMotorizations = genericHybridMotorizations + setOf("", "unknown")
        private val labelSeparator = Regex("""[^\p{L}\p{N}]+""")
        private val otherModel = Regex("""\b(?:phev|bev|plug ?in|electric|e ?208)\b""")
        private val plugInModel = Regex("""\b(?:phev|plug ?in hybrid|hybrid plug ?in)\b""")
        private val hybrid208 = Regex("""\b208(?: (?![0-9]{3,4}\b)[\p{L}\p{N}]+)*? hybrid 100 e ?dcs ?6\b""")

        private fun JSONObject.metadataString(key: String): String? =
            (opt(key) as? String)?.trim()?.takeIf { it.isNotEmpty() }

        fun fromJson(j: JSONObject) = Vehicle(
            id = j.getString("id"), vin = j.getString("vin"),
            motorization = j.metadataString("motorization").orEmpty(), brand = j.metadataString("brand").orEmpty(),
            pictureUrl = j.optString("picture").ifEmpty { null },
            maintenanceHref = j.optString("maintenance").ifEmpty { null },
            modelLabel = j.metadataString("modelLabel"),
            legacyLabel = j.metadataString("legacyLabel"),
        )

        internal fun fromApi(j: JSONObject, defaultBrand: String): Vehicle = Vehicle(
            id = j.getString("id"),
            vin = j.getString("vin"),
            motorization = "",
            brand = defaultBrand,
            pictureUrl = j.optJSONArray("pictures")?.optString(0)?.ifEmpty { null },
            maintenanceHref = j.obj("_links", "maintenance")?.str("href"),
        ).withBranding(j)
    }
}

/** Peugeot no longer accepts the sign-in. [detail] says why (HTTP code and Peugeot's answer), for the command log. */
class AuthExpiredException(val detail: String = "no sign-in stored") : Exception("Signed out — please sign in again")

/**
 * The Stellantis (ex-PSA) connected-car API, used the same way the MyPeugeot app uses it.
 * Endpoints and flow follow the MIT-licensed homeassistant-stellantis-vehicles project.
 */
class StellantisApi(private val ctx: Context, private val secure: SecureStore, private val settings: SettingsStore) {

    private val tokenLock = Mutex()
    val cfg: BrandConfig get() = StellantisConfig.load(ctx, no.lionflow.app.model.Brand.of(settings.value.brand), settings.value.country)

    val isSignedIn: Boolean get() = secure.get(K_REFRESH) != null
    /** A sign-in is on the phone, whether or not the key store can read it just now. */
    val hasStoredSignIn: Boolean get() = secure.stored(K_REFRESH) != null
    val customerId: String? get() = secure.get(K_CUSTOMER)

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    private fun clientQuery() = "client_id=${cfg.clientId}&locale=${locale()}"

    // Some countries' listed locale is refused by the server ("Invalid parameter: locale", e.g. en-IS for Iceland).
    // Then the next one is tried and remembered: the country's own language, then British English.
    private fun localeKey() = "locale_${settings.value.brand}_${settings.value.country}"
    private fun locale(): String = secure.get(localeKey()) ?: cfg.locale
    private fun nextLocale(): Boolean {
        val cc = settings.value.country.uppercase()
        val own = mapOf("IS" to "is", "NO" to "nb", "DK" to "da", "SE" to "sv", "FI" to "fi", "EE" to "et", "LV" to "lv", "LT" to "lt")[cc]
        val tries = listOfNotNull(cfg.locale, own?.let { "$it-$cc" }, "en-GB", "fr-FR").distinct()
        val next = tries.getOrNull(tries.indexOf(locale()) + 1) ?: return false
        secure.put(localeKey(), next)
        return true
    }
    private fun isLocaleError(e: ApiException) = e.code == 400 && e.message.orEmpty().contains("locale", ignoreCase = true)

    fun authorizeUrl(): String =
        "${cfg.oauthUrl}/am/oauth2/authorize?client_id=${cfg.clientId}&response_type=code" +
            "&redirect_uri=${cfg.redirectUri}&scope=openid%20profile%20email&locale=${locale()}"

    // ---------------- OAuth ----------------

    suspend fun exchangeCode(code: String) {
        val url = "${cfg.oauthUrl}/am/oauth2/access_token?redirect_uri=${cfg.redirectUri}" +
            "&grant_type=authorization_code&code=${enc(code)}"
        tokenRequest(url, signIn = true)
        customerAnswered -= secure.profile
        secure.put(K_NOCARS, null) // a new sign-in may have cars: ask for the list again
    }

    /**
     * Staying signed in. The carmaker's server hands out a NEW refresh token at every renewal and the old one stops
     * working at once, so an app that loses the new one is signed out (a common complaint about the official apps).
     * Three rules keep that from happening here: only one renewal runs at a time ([tokenLock]), the new refresh
     * token is written to disk before anything else is done with the answer, and it goes to the account the renewal
     * was started for, even if another car or account was picked while the request was out.
     */
    private suspend fun refreshOauth(prof: String = secure.profile, cfg: BrandConfig = this.cfg) {
        // Taken before the token is read: whatever changes the sign-in from here on makes the answer stale.
        val before = secure.stored(K_REFRESH, prof)
        // Stored but not readable just now (the phone's key store can fail for a moment, e.g. right after an update or
        // under memory pressure) throws an error to try again later: never a reason to sign out.
        val token = secure.getOrThrow(K_REFRESH, prof)
        // Signed in again while the token was read: the answer would be thrown away, so nothing is sent.
        fun unchanged(since: String?) { if (secure.stored(K_REFRESH, prof) != since) throw IOException("The sign-in changed meanwhile") }
        unchanged(before)
        val refresh = token ?: throw AuthExpiredException("no refresh token stored")
        val url = "${cfg.oauthUrl}/am/oauth2/access_token?grant_type=refresh_token&refresh_token=${enc(refresh)}"
        try {
            tokenRequest(url, prof, oneShot = true, cfg = cfg, before = before)
        } catch (e: ApiException) {
            if (tokenIsDead(e)) {
                // A newer refresh token may have been saved while this one was out: try that one before giving up.
                val newer = secure.stored(K_REFRESH, prof)
                val now = secure.getOrThrow(K_REFRESH, prof)
                unchanged(newer)
                if (now != null && now != refresh) {
                    tokenRequest("${cfg.oauthUrl}/am/oauth2/access_token?grant_type=refresh_token&refresh_token=${enc(now)}", prof, oneShot = true, cfg = cfg, before = newer)
                    return
                }
                throw AuthExpiredException("renewing the sign-in → ${e.code} · ${e.message.orEmpty().take(300)}")
            }
            throw e
        }
    }

    /**
     * Only Peugeot saying the token itself is no good ("invalid_grant", or a 401 that isn't about the app's own
     * client id) signs you out. Any other answer (a bad request, "invalid_client", an error page from a busy server)
     * is kept as an error: the next try may well work.
     */
    private fun tokenIsDead(e: ApiException): Boolean {
        val m = e.message.orEmpty().lowercase()
        if (m.contains("invalid_grant")) return true
        return e.code == 401 && !m.contains("invalid_client")
    }

    private suspend fun tokenRequest(
        url: String, prof: String = secure.profile, oneShot: Boolean = false, cfg: BrandConfig = this.cfg,
        /** A renewal: the stored refresh token it started from. */
        before: String? = null,
        signIn: Boolean = false,
    ) =
        // Once asked, the server has given up the old token: a caller that gives up must not stop the new one being saved.
        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable + kotlinx.coroutines.Dispatchers.IO) {
        val req = Request.Builder().url(url)
            .post(ByteArray(0).toRequestBody(null))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .header("Authorization", "Basic ${cfg.basicToken}")
            .build()
        // A renewal is sent once only: the network library would otherwise send it again by itself after a dropped
        // connection, with the refresh token the server may already have swapped for a new one, and that second
        // answer ("invalid_grant") signed people out every few hours (#68).
        val j = Http.json(req, if (oneShot) Http.noRetryClient else Http.client) as? JSONObject ?: throw ApiException(0, "Empty token response")
        val access = j.str("access_token") ?: throw ApiException(0, "No access token in response")
        val expiresIn = j.optLong("expires_in", 3600L)
        // Signed out while the request was out: nothing of the answer may come back.
        var saved = if (signIn) secure.stored(K_REFRESH, prof) else before
        val unchanged = { secure.stored(K_REFRESH, prof) == saved }
        fun gone(): Nothing = throw IOException("Signed out while the sign-in was being renewed")
        // The new refresh token first, and on disk before anything else: the old one is already dead on the server.
        j.str("refresh_token")?.let {
            if (!secure.put(K_REFRESH, it, prof, vital = true, signIn = signIn) { signIn || (before != null && unchanged()) }) gone()
            saved = secure.stored(K_REFRESH, prof)
        }
        // At a sign-in the refresh token is what counts: if one of these two can't be saved, it is removed and the next
        // request renews it. A renewal must fail instead, or the empty value would read as signed out.
        fun save(name: String, value: String) {
            val written = try {
                secure.put(name, value, prof, onlyIf = unchanged)
            } catch (e: Exception) {
                if (!signIn) throw e
                secure.put(name, null, prof, onlyIf = unchanged)
            }
            if (!written) gone()
        }
        save(K_ACCESS, access)
        save(K_EXPIRES, (System.currentTimeMillis() + expiresIn * 1000).toString())
    }

    /** A signed-in account of [customerId]: [preferred] if it still is one, else any other. */
    fun signedInProfile(customerId: String?, preferred: String): String? = if (customerId == null) null else
        (listOf(preferred, "") + settings.accounts().map { it.id }).firstOrNull { isSignedInTo(it) && customerIdOf(it) == customerId }

    /**
     * The access token of one account, renewed with that account's brand and country, whichever account is active
     * ([brand] and [country] are the fallback).
     * Renews when it runs out, or when it is still [stale] (by default always, to keep the refresh token alive).
     * A sign-in the server no longer accepts is forgotten. With "Remember me" off only the active account
     * is renewed, as the app itself does.
     */
    suspend fun renewProfile(prof: String, brand: String, country: String, stale: String? = secure.get(K_ACCESS, prof)): String =
        tokenLock.withLock {
            val access = secure.get(K_ACCESS, prof)
            val exp = secure.get(K_EXPIRES, prof)?.toLongOrNull() ?: 0L
            if (access == null || access == stale || System.currentTimeMillis() > exp - 5 * 60_000) {
                if (!settings.value.rememberMe && prof != settings.activeAccount) throw IOException("Remember me is off: the sign-in is not renewed")
                CeaLog.add("sign-in: renewing")
                val used = secure.stored(K_REFRESH, prof) ?: throw IOException("Signed out meanwhile")
                try {
                    refreshOauth(prof, config(prof, brand, country))
                    CeaLog.add("sign-in renewal: HTTP success")
                } catch (e: AuthExpiredException) {
                    CeaLog.add("sign-in renewal: refused by the server")
                    if (!forgetSignIn(prof, used)) throw IOException("The sign-in changed meanwhile")
                    throw e
                } catch (e: Exception) {
                    CeaLog.add("sign-in renewal failed: ${CeaLog.error(e)}")
                    throw e
                }
                // Signed out while the request was out: that isn't a dead sign-in to tell the user about.
                if (secure.stored(K_REFRESH, prof) == null) throw IOException("Signed out meanwhile")
            } else CeaLog.add("sign-in: stored access still valid")
            secure.getOrThrow(K_ACCESS, prof) ?: throw AuthExpiredException()
        }

    /**
     * The config of the account [prof]: another country can mean another client id, and renewing with the wrong one
     * looks like a dead sign-in. [brand] and [country] (the car's) only when the account isn't listed.
     */
    private fun config(prof: String, brand: String, country: String): BrandConfig {
        val own = if (prof == settings.activeAccount) settings.value.brand to settings.value.country
            else settings.accounts().firstOrNull { it.id == prof }?.let { it.brand to it.country } ?: (brand to country)
        return StellantisConfig.load(ctx, no.lionflow.app.model.Brand.of(own.first), own.second)
    }

    /** The permission token a Bluetooth car asks for, signed by the server for the car's [carData]. */
    suspend fun ceaToken(prof: String, brand: String, country: String, carData: String): JSONObject {
        val c = config(prof, brand, country)
        suspend fun post(access: String): JSONObject {
            val req = Request.Builder().url("$API/connectedcar/v4/virtualkey/infotainment/token?client_id=${c.clientId}")
                .post(JSONObject().put("vehicle", carData).put("version", 1).toString().toRequestBody("application/json".toMediaType()))
                .header("Authorization", "Bearer $access")
                .header("x-introspect-realm", c.realm)
                .header("client_secret", c.clientSecret)
                .build()
            CeaLog.add("token request: sending")
            val answer = try { Http.json(req) } catch (e: Exception) {
                CeaLog.add("token request failed: ${CeaLog.error(e)}")
                throw e
            }
            CeaLog.add("token request: HTTP success")
            return answer as? JSONObject ?: throw ApiException(0, "Empty token response")
        }
        val access = renewProfile(prof, brand, country, stale = null)
        return try {
            post(access)
        } catch (e: ApiException) {
            if (e.code != 401) throw e
            post(renewProfile(prof, brand, country, stale = access))
        }
    }

    private suspend fun accessToken(): String = tokenLock.withLock {
        val prof = secure.profile
        val exp = secure.get(K_EXPIRES, prof)?.toLongOrNull() ?: 0L
        if (secure.get(K_ACCESS, prof) == null || System.currentTimeMillis() > exp - 5 * 60_000) refreshOauth(prof)
        secure.getOrThrow(K_ACCESS, prof) ?: throw AuthExpiredException()
    }

    private suspend fun <T> authed(block: suspend (String) -> T): T {
        var n = 0
        while (true) {
            try { return authedOnce(block) } catch (e: ApiException) {
                if (isLocaleError(e) && n++ < 3 && nextLocale()) continue
                throw e
            }
        }
    }

    private suspend fun <T> authedOnce(block: suspend (String) -> T): T {
        val token = accessToken()
        return try {
            block(token)
        } catch (e: ApiException) {
            if (e.code == 401) {
                // Renew, unless another request already did while this one was out (never two renewals for one token).
                tokenLock.withLock { if (secure.get(K_ACCESS) == token) refreshOauth() }
                block(secure.getOrThrow(K_ACCESS) ?: throw AuthExpiredException())
            } else throw e
        }
    }

    private fun otpHeaders(b: Request.Builder, token: String): Request.Builder = b
        .header("Authorization", "Bearer $token")
        .header("User-Agent", "okhttp/4.8.0")
        .header("Accept", "application/hal+json")
        .header("x-introspect-realm", cfg.realm)

    private fun carHeaders(b: Request.Builder, token: String): Request.Builder = b
        .header("Authorization", "Bearer $token")
        .header("x-introspect-realm", cfg.realm)

    // ---------------- account & vehicles ----------------

    /** Returns the customer id and stores it. */
    suspend fun loadUserInfo(): String? {
        val prof = secure.profile
        return authed { token ->
            // Switched meanwhile, maybe there and back: the token or the config is another account's.
            if (secure.profile != prof || token != secure.get(K_ACCESS, prof)) throw IOException("The account changed meanwhile")
            val signIn = secure.stored(K_REFRESH, prof) // read after the renewal, if the request needed one
            val url = "$API/applications/cvs/v4/mauv/car-associations?${clientQuery()}"
            val req = otpHeaders(Request.Builder().url(url), token).header("x-transaction-id", "1234").get().build()
            val arr = Http.json(req) as? JSONArray ?: throw ApiException(0, "Unexpected customer answer")
            // Some cars (e.g. newer models) have no remote-services link here; status still works without it.
            val customer = arr.objects().map { it.optString("customer") }.firstOrNull { it.isNotEmpty() }
            // Signed out or in again while the request was out: neither stored nor counted as answered.
            val same = { secure.stored(K_REFRESH, prof) == signIn }
            if (if (customer == null) same() else secure.put(K_CUSTOMER, customer, prof, onlyIf = same)) customerAnswered += prof
            customer
        }
    }

    /** Accounts the server has answered about, with or without a customer id: not asked again while the app runs. */
    private val customerAnswered = java.util.Collections.synchronizedSet(HashSet<String>())
    val needsCustomerId: Boolean get() = isSignedIn && customerId == null && profile !in customerAnswered

    suspend fun vehicles(checkSelectedBranding: Boolean = false): List<Vehicle> {
        val requestProfile = profile
        val result = runCatching { vehiclesRequest(requestProfile, checkSelectedBranding) }
        // Remember "no car on this account" for the profile the request was made for (it may have changed meanwhile).
        when (NoCars.flagAfter(result.exceptionOrNull())) {
            true -> secure.put(K_NOCARS, "1", requestProfile)
            false -> secure.put(K_NOCARS, null, requestProfile)
            null -> {}
        }
        return result.getOrThrow()
    }

    private suspend fun vehiclesRequest(requestProfile: String, checkSelectedBranding: Boolean): List<Vehicle> {
        return authed { token ->
            if (profile != requestProfile) return@authed cachedVehiclesOf(requestProfile)
            val defaultBrand = no.lionflow.app.model.Brands.current.display
            val before = cachedVehiclesOf(requestProfile)
            val url = "$API/connectedcar/v4/user/vehicles?${clientQuery()}&extension=branding".toHttpUrl()
            val j = Http.json(carHeaders(Request.Builder().url(url), token).get().build()) as? JSONObject
                ?: throw ApiException(0, "Empty vehicle list")
            val list = j.obj("_embedded")?.optJSONArray("vehicles")?.objects().orEmpty()
                .map { Vehicle.fromApi(it, defaultBrand) }
                // The same car can come twice (for example when it is shared with another account): keep the one in use.
                .groupBy { it.vin }.values.map { same ->
                    same.firstOrNull { v -> before.any { it.id == v.id } } ?: same.first()
                }
            if (profile != requestProfile) return@authed list
            val selected = if (checkSelectedBranding) pick(list)?.takeIf {
                it.mildHybridDetection == MildHybridDetection.InsufficientMetadata
            } else null
            val updated = if (selected == null) list else {
                val detailUrl = url.newBuilder().addPathSegment(selected.id).build()
                val request = carHeaders(Request.Builder().url(detailUrl), token).get().build()
                val detailed = selected.withBrandingDetail(optionalBrandingDetail(request))
                list.map { if (it === selected) detailed else it }
            }
            if (profile == requestProfile) secure.put(K_VEHICLES, JSONArray(updated.map { it.toJson() }).toString())
            updated
        }
    }

    private suspend fun optionalBrandingDetail(request: Request): JSONObject? = try {
        Http.json(request) as? JSONObject
    } catch (_: ApiException) {
        null
    } catch (_: IOException) {
        null
    } catch (_: JSONException) {
        null
    }

    /**
     * Cars cached for another account (used by the car list in Settings).
     * [orThrow]: a list that is stored and can't be read is an error, not an empty list.
     */
    fun cachedVehiclesOf(profile: String, orThrow: Boolean = false): List<Vehicle> =
        (if (orThrow) secure.getOrThrow(K_VEHICLES, profile) else secure.get(K_VEHICLES, profile))?.let { s -> JSONArray(s).objects().map { Vehicle.fromJson(it) } }.orEmpty()
    fun selectedVinOf(profile: String): String? = secure.get(K_SELECTED, profile)?.ifEmpty { null }
    fun customerIdOf(profile: String): String? = secure.get(K_CUSTOMER, profile)
    fun isSignedInTo(profile: String): Boolean = secure.get(K_REFRESH, profile) != null
    fun switchProfile(profile: String) { secure.profile = profile }
    val profile: String get() = secure.profile

    fun cachedVehicles(): List<Vehicle> = cachedVehiclesOf(profile)

    /** The car chosen in the app (accounts can have several). */
    var selectedVin: String?
        get() = secure.get(K_SELECTED)?.ifEmpty { null }
        set(v) {
            // Set from screens with no error handling: losing the choice beats crashing when the key store fails.
            runCatching { secure.put(K_SELECTED, v ?: "") }
        }

    fun pick(list: List<Vehicle>): Vehicle? = BtVehicles.pick(list, selectedVin) { CarSources.forVin(it) != null } // HOOK: Bluetooth cars
    fun cachedVehicle(): Vehicle? = pick(cachedVehicles())
    val knownNoCars: Boolean get() = secure.get(K_NOCARS) != null // HOOK: the server said this account has no car
    suspend fun currentVehicle(): Vehicle? {
        if (CarSources.selected() != null) return null // HOOK: Bluetooth car, no server call
        return cachedVehicle()
            ?: NoCars.fetchUnlessEmpty(secure.get(K_NOCARS) != null) { pick(vehicles()) }
    }

    fun isMildHybrid(vehicle: Vehicle): Boolean =
        vehicle.isMildHybrid(settings.mildHybridOverride(vehicle.vin))

    fun parseStatus(vehicle: Vehicle, status: JSONObject, maintenance: JSONObject? = null): VehicleStatus {
        no.lionflow.app.model.Battery12.note(ctx, status)
        // A "Hybrid" that has been plugged in once is a plug-in hybrid: keep showing its battery when it is unplugged.
        if (!settings.plugInSeen(vehicle.vin) && VehicleStatus.showsExternalCharging(status)) settings.setPlugInSeen(vehicle.vin)
        return vehicle.parseStatus(status, maintenance, settings.mildHybridOverride(vehicle.vin), settings.plugInSeen(vehicle.vin))
    }

    suspend fun readStatus(vehicle: Vehicle): VehicleStatus = parseStatus(vehicle, status(vehicle))

    /**
     * A status with only the kind of energy filled in, for a car the server has no live status for: the app still
     * opens and shows trips and service info.
     */
    fun blankStatus(v: Vehicle): JSONObject = JSONObject().put("energies", JSONArray().apply {
        val m = v.motorization.lowercase()
        val thermal = m in setOf("thermal", "thermic", "petrol", "diesel", "fuel", "gasoline", "ice")
        if (!thermal && m != "") put(JSONObject().put("type", "Electric"))
        if (thermal || m == "hybrid") put(JSONObject().put("type", "Fuel"))
    })

    fun parseTrips(vehicle: Vehicle, trips: List<JSONObject>): List<Trip> {
        val mildHybrid = isMildHybrid(vehicle)
        return trips.map { Trip.parse(it, mildHybrid) }
    }

    suspend fun status(v: Vehicle): JSONObject {
        val j = authed { token ->
            val url = "$API/connectedcar/v4/user/vehicles/${v.id}/status?${clientQuery()}"
            Http.json(carHeaders(Request.Builder().url(url), token).get().build()) as? JSONObject
                ?: throw ApiException(0, "Empty status response")
        }
        // Some cars (seen on an Opel Mokka-e) leave the position out of the status: it has its own address.
        if (j.optJSONObject("lastPosition")?.optJSONObject("geometry") == null) try {
            lastPosition(v)?.let { j.put("lastPosition", it) }
        } catch (e: AuthExpiredException) { throw e } catch (_: Exception) { }
        // Still none (seen on Vauxhall/Opel): where the phone was when the last drive ended, if LionFlow saw one.
        if (j.optJSONObject("lastPosition")?.optJSONObject("geometry") == null)
            no.lionflow.app.route.PhonePark.asLastPosition(ctx)?.let { j.put("lastPosition", it) }
        // Some petrol cars send no energy data at all: at least say which kind of car it is, so it shows as one.
        if (!j.has("energies") && !j.has("energy")) blankStatus(v).optJSONArray("energies")?.let { j.put("energies", it) }
        return j
    }

    /** Only where the car is (and which way it points): small and quick, for following the car while it drives. */
    suspend fun lastPosition(v: Vehicle): JSONObject? {
        val pos = authed { token ->
            val url = "$API/connectedcar/v4/user/vehicles/${v.id}/lastPosition?${clientQuery()}"
            Http.json(carHeaders(Request.Builder().url(url), token).get().build()) as? JSONObject
        }
        return pos?.takeIf { it.optJSONObject("geometry")?.optJSONArray("coordinates") != null }
    }

    /** Warnings the car itself has reported. Empty when there are none, or when the car doesn't share them. */
    suspend fun alerts(v: Vehicle): List<JSONObject> = try {
        authed { token ->
            val url = "$API/connectedcar/v4/user/vehicles/${v.id}/alerts?${clientQuery()}"
            (Http.json(carHeaders(Request.Builder().url(url), token).get().build()) as? JSONObject)
                ?.obj("_embedded")?.optJSONArray("alerts")?.objects().orEmpty()
        }
    } catch (e: ApiException) {
        if (e.noData) emptyList() else throw e
    }

    suspend fun maintenance(v: Vehicle): JSONObject? {
        val urls = listOfNotNull(v.maintenanceHref, "$API/connectedcar/v4/user/vehicles/${v.id}/maintenance").distinct()
        for (href in urls) {
            try {
                val j = authed { token ->
                    val sep = if (href.contains("?")) "&" else "?"
                    Http.json(carHeaders(Request.Builder().url("$href$sep${clientQuery()}"), token).get().build()) as? JSONObject
                }
                if (j != null && (j.has("mileageBeforeMaintenance") || j.has("daysBeforeMaintenance"))) return j
            } catch (e: AuthExpiredException) {
                throw e
            } catch (_: Exception) {
                // try the next address; service data is optional
            }
        }
        return null
    }

    /** One page of trips since the given ISO timestamp (and until [untilIso]), or the page at [nextHref] (the server's own "next" link). */
    suspend fun trips(v: Vehicle, sinceIso: String?, untilIso: String? = null, nextHref: String? = null): JSONObject = authed { token ->
        var url = if (nextHref != null && nextHref.startsWith(API)) {
            if (nextHref.contains("client_id=")) nextHref else nextHref + (if (nextHref.contains('?')) "&" else "?") + clientQuery()
        } else {
            var u = "$API/connectedcar/v4/user/vehicles/${v.id}/trips?${clientQuery()}&distance=0.1-&pageSize=60"
            if (sinceIso != null) u += "&timestamps=$sinceIso/${untilIso.orEmpty()}"
            u
        }
        Http.json(carHeaders(Request.Builder().url(url), token).get().build()) as? JSONObject ?: JSONObject()
    }

    /** Trips are the server's answer: the trips (raw), and whether it said "no trips found" for the whole period. */
    class TripsResult(val trips: List<JSONObject>, val noneFound: Boolean, val report: List<String> = emptyList())

    /** What the server answered for one week: trips, pages, "no trip found", and whether the last page was full with no next link. */
    private class WeekAnswer(val from: Long, val trips: Int, val pages: Int, val noneFound: Boolean, val fullLastPage: Boolean, val total: Int?)

    /**
     * All trips from [fromMillis] until now. Asked for week by week, each week following the server's own "next" links:
     * asking for the whole period at once could stop after the first page and leave out the newest trips.
     */
    suspend fun allTrips(v: Vehicle, fromMillis: Long): TripsResult = kotlinx.coroutines.coroutineScope {
        val iso = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US).apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
        val now = System.currentTimeMillis()
        val week = 7 * 86_400_000L
        val windows = ArrayList<Pair<Long, Long?>>()
        var end: Long? = null
        var start = now - week
        while (true) {
            windows += maxOf(start, fromMillis) to end
            if (start <= fromMillis) break
            end = start; start -= week
        }
        val none = java.util.concurrent.atomic.AtomicInteger()
        val gate = kotlinx.coroutines.sync.Semaphore(4)
        val answers = java.util.concurrent.ConcurrentLinkedQueue<WeekAnswer>()
        val lists = windows.map { (from, to) -> async { gate.acquire(); try {
            val got = LinkedHashMap<String, JSONObject>()
            var next: String? = null
            var n = 0
            var said404 = false; var lastSize = 0; var total: Int? = null
            do {
                // "404 / 40400 No trip was found" just means no trips in this period (some cars say so on every call).
                val j = try { synchronized(iso) { Triple(iso.format(java.util.Date(from)), to?.let { iso.format(java.util.Date(it)) }, next) }.let { (a, b, c) -> trips(v, a, b, c) } }
                catch (e: ApiException) { if (e.noData) { if (n == 0) { none.incrementAndGet(); said404 = true }; break } else throw e }
                val arr = j.optJSONObject("_embedded")?.optJSONArray("trips")
                lastSize = arr?.length() ?: 0
                if (n == 0 && j.has("total")) total = j.optInt("total")
                var fresh = 0
                if (arr != null) for (i in 0 until arr.length()) { val t = arr.optJSONObject(i) ?: continue; if (got.put(t.optString("id"), t) == null) fresh++ }
                next = j.optJSONObject("_links")?.optJSONObject("next")?.optString("href")?.takeIf { it.isNotBlank() }
                n++
            } while (next != null && fresh > 0 && n < 20)
            answers += WeekAnswer(from, got.size, n, said404, lastSize >= 60 && next == null, total)
            got.values.toList()
        } finally { gate.release() } } }.awaitAll()
        TripsResult(lists.flatten().distinctBy { it.optString("id") }, none.get() == windows.size, weekReport(answers.sortedBy { it.from }))
    }

    /** A few log lines that show how far back the server's answers go, for checking missing history. */
    private fun weekReport(a: List<WeekAnswer>): List<String> {
        if (a.isEmpty()) return emptyList()
        val day = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
        val out = ArrayList<String>()
        out += "trips: asked ${a.size} weeks from ${day.format(java.util.Date(a.first().from))}: ${a.count { it.trips > 0 }} with trips, " +
            "${a.count { it.noneFound }} \"no trip found\", ${a.count { it.trips == 0 && !it.noneFound }} empty, ${a.count { it.pages > 1 }} with more pages"
        a.firstOrNull { it.trips > 0 }?.let { out += "trips: oldest week with trips from the server starts ${day.format(java.util.Date(it.from))}" }
        a.filter { it.fullLastPage }.takeIf { it.isNotEmpty() }?.let { f -> out += "trips: full last page and no next link (trips may be missing): " + f.joinToString { day.format(java.util.Date(it.from)) } }
        a.filter { it.total != null && it.total > it.trips }.takeIf { it.isNotEmpty() }?.let { f -> out += "trips: server total above what came back: " + f.joinToString { "${day.format(java.util.Date(it.from))} ${it.trips}/${it.total}" } }
        // Trips per week, oldest first, so a gap is easy to see.
        out += "trips per week: " + a.joinToString(" ") { if (it.noneFound) "-" else "${it.trips}" }
        return out
    }

    // ---------------- remote control setup ----------------

    suspend fun requestSmsCode() = authed { token ->
        val url = "$API/applications/cvs/v4/mobile/smsCode?${clientQuery()}"
        Http.text(otpHeaders(Request.Builder().url(url), token).post(ByteArray(0).toRequestBody(null)).build())
        Unit
    }

    /** POSTs to the virtual-key token endpoint (password grant with an OTP, or refresh grant). */
    suspend fun mqttToken(body: JSONObject): JSONObject = authed { token ->
        val url = "$API/connectedcar/v4/virtualkey/remoteaccess/token?${clientQuery()}"
        val req = otpHeaders(Request.Builder().url(url), token)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        Http.json(req) as? JSONObject ?: JSONObject()
    }

    /** First access token of the session — used as OTP device id like the reference implementation. */
    fun currentAccessToken(): String? = secure.get(K_ACCESS)

    fun signOut() {
        val prof = secure.profile
        val customer = customerIdOf(prof)
        secure.clear()
        // HOOK: the car tokens and the car link live outside this store
        CarSources.store().forgetTokens(prof, customer)
        no.lionflow.app.bluetooth.CeaService.stopFor(ctx) { signedInProfile(it.customerId, it.profileId) == null }
    }

    /** Peugeot ended the sign-in: forget only the sign-in itself. Remote control (SMS setup, security code) stays. */
    fun forgetSignIn(prof: String = secure.profile, used: String? = secure.stored(K_REFRESH, prof)): Boolean {
        // Checked and removed in one step: a sign-in that arrived meanwhile stays.
        if (!secure.put(K_REFRESH, null, prof) { secure.stored(K_REFRESH, prof) == used }) return false
        listOf(K_ACCESS, K_EXPIRES).forEach { secure.put(it, null, prof) }
        return true
    }

    companion object {
        const val API = "https://api.groupe-psa.com"
        const val K_ACCESS = "oauth_access"
        const val K_REFRESH = "oauth_refresh"
        const val K_EXPIRES = "oauth_expires"
        const val K_CUSTOMER = "customer_id"
        const val K_VEHICLES = "vehicles"
        const val K_NOCARS = "no_cars"
        const val K_SELECTED = "selected_vin"
    }
}
