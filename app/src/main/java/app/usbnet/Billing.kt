package app.usbnet

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import ir.cafebazaar.poolakey.Payment
import ir.cafebazaar.poolakey.config.PaymentConfiguration
import ir.cafebazaar.poolakey.config.SecurityCheck
import ir.cafebazaar.poolakey.request.PurchaseRequest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

object BillingConfig {
    /** Used when no SKU variable is set at build time: the id of the product created in the Cafe Bazaar panel. */
    const val DEFAULT_SKU = "pro_yearly"

    /** Raw values from the build (blank = not set). */
    private val RAW_MONTHLY: String = BuildConfig.SKU_MONTHLY.trim()
    private val RAW_YEARLY: String = BuildConfig.SKU_YEARLY.trim()

    val SKU_MONTHLY: String = RAW_MONTHLY.ifEmpty { "pro_monthly" }
    val SKU_YEARLY: String = RAW_YEARLY.ifEmpty { "pro_yearly" }

    /**
     * The product opened by the "Buy subscription" button: the id the owner really set (SKU_MONTHLY first, then
     * SKU_YEARLY). It used to be SKU_MONTHLY with a default of `pro_monthly`, so an owner who created only
     * `pro_yearly` in Cafe Bazaar still opened the non-existing `pro_monthly` ("product not recognised").
     */
    val SKU_MAIN: String get() = RAW_MONTHLY.ifEmpty { RAW_YEARLY.ifEmpty { DEFAULT_SKU } }

    /** The other configured id, tried once if Bazaar rejects the first one. */
    val SKU_FALLBACK: String? get() = listOf(SKU_MONTHLY, SKU_YEARLY).firstOrNull { it != SKU_MAIN }
    val RSA_KEY: String = BuildConfig.BAZAAR_RSA_KEY
}

enum class BillingError { None, BazaarMissing, ConnectionFailed, QueryFailed }
enum class PurchaseResult { Success, Cancelled, BazaarMissing, NotFound, Failed }

/** The plan exactly as defined in the Cafe Bazaar panel (title, description, price) plus its length in days. */
data class PlanInfo(
    val sku: String,
    val title: String,
    val description: String,
    val priceText: String,
    val days: Int,          // 0 = could not be read from the title/description
)

sealed class PlanLoad {
    data class Found(val info: PlanInfo) : PlanLoad()
    /** Bazaar answered, but none of the configured product ids exists for this package. */
    data class NotFound(val sku: String) : PlanLoad()
    object Error : PlanLoad()
}

data class Entitlement(
    val pro: Boolean = false,
    val plan: String = "",          // "monthly" | "yearly" | "pro"
    val verifiedAtMs: Long = 0L,    // last time Cafe Bazaar confirmed the subscription
    val live: Boolean = false,      // confirmed in this process (not only from the signed cache)
    val checking: Boolean = false,
    val error: BillingError = BillingError.None,
    val everChecked: Boolean = false,
)

data class BillingEvent(val timeMs: Long, val type: String, val plan: String)

/**
 * Subscription state, always owned by Cafe Bazaar:
 *  - checked on every app start, every resume (if stale), after every connect and every 10 minutes while connected;
 *  - an answer from Bazaar ("no active subscription") revokes Pro immediately;
 *  - if Bazaar cannot be reached, a device-signed cache is trusted for 3 days at most.
 * Because the check is tied to the Bazaar account, reinstalling the app restores Pro automatically.
 */
object Billing {
    private const val PREFS = "billing"
    private const val GRACE_MS = 3L * 24L * 3600L * 1000L
    private const val TIMEOUT_MS = 12_000L

    private val main = Handler(Looper.getMainLooper())
    private var appCtx: Context? = null
    private val _state = MutableStateFlow(Entitlement())
    val state: StateFlow<Entitlement> = _state
    val isPro: Boolean get() = _state.value.pro

    private val _plan = MutableStateFlow<PlanInfo?>(null)
    /** Last plan read from Bazaar (cached on the device so it shows instantly next time). */
    val plan: StateFlow<PlanInfo?> = _plan
    private var planLoading = false

    private var refreshing = false
    private val waiters = ArrayList<() -> Unit>()
    private var lastAttemptMs = 0L
    private var purchaseGraceUntil = 0L

    fun init(ctx: Context) {
        if (appCtx != null) return
        appCtx = ctx.applicationContext
        val cached = readCache(ctx.applicationContext)
        if (cached != null) _state.value = cached
        _plan.value = readPlanCache(ctx.applicationContext)
    }

    /** For background work (no UI, no Bazaar connection). */
    fun cachedPro(ctx: Context): Boolean = readCache(ctx.applicationContext) != null

    fun isBazaarInstalled(ctx: Context): Boolean = try {
        ctx.packageManager.getPackageInfo(Brand.BAZAAR_PACKAGE, 0)
        true
    } catch (e: Exception) {
        false
    }

    fun refresh(onDone: (() -> Unit)? = null) {
        if (Looper.myLooper() == Looper.getMainLooper()) start(onDone) else main.post { start(onDone) }
    }

    fun refreshIfStale(maxAgeMs: Long) {
        if (System.currentTimeMillis() - lastAttemptMs >= maxAgeMs) refresh()
    }

    fun history(ctx: Context): List<BillingEvent> {
        val raw = prefs(ctx).getString("history", "") ?: ""
        val out = ArrayList<BillingEvent>()
        for (line in raw.split("\n")) {
            val p = line.split("|")
            if (p.size == 3) {
                val t = p[0].toLongOrNull() ?: continue
                out.add(BillingEvent(t, p[1], p[2]))
            }
        }
        out.reverse()
        return out
    }

    fun everSubscribed(ctx: Context): Boolean = prefs(ctx).getBoolean("ever", false)

    // ---------------------------------------------------------------- refresh

    private fun start(onDone: (() -> Unit)?) {
        val ctx = appCtx ?: return
        if (onDone != null) waiters.add(onDone)
        if (refreshing) return
        refreshing = true
        lastAttemptMs = System.currentTimeMillis()
        _state.value = _state.value.copy(checking = true, error = BillingError.None)

        if (!isBazaarInstalled(ctx)) {
            complete(null, BillingError.BazaarMissing)
            return
        }

        val done = AtomicBoolean(false)
        val cleanup = ArrayList<() -> Unit>()
        val timeout = Runnable {
            if (done.compareAndSet(false, true)) {
                runCleanup(cleanup)
                complete(null, BillingError.ConnectionFailed)
            }
        }
        main.postDelayed(timeout, TIMEOUT_MS)

        fun finish(active: List<String>?, err: BillingError) {
            if (!done.compareAndSet(false, true)) return
            main.removeCallbacks(timeout)
            runCleanup(cleanup)
            complete(active, err)
        }

        try {
            val payment = newPayment(ctx)
            val connection = connectTo(payment, {
                payment.getSubscribedProducts {
                    querySucceed { list ->
                        val active = ArrayList<String>()
                        for (p in list) {
                            if (!p.purchaseState.toString().equals("REFUNDED", ignoreCase = true)) {
                                active.add(p.productId)
                            }
                        }
                        finish(active, BillingError.None)
                    }
                    queryFailed {
                        finish(null, BillingError.QueryFailed)
                    }
                }
            }, {
                finish(null, BillingError.ConnectionFailed)
            })
            cleanup.add {
                try {
                    connection.disconnect()
                } catch (e: Exception) {
                }
            }
            if (done.get()) runCleanup(cleanup)
        } catch (e: Exception) {
            finish(null, BillingError.ConnectionFailed)
        }
    }

    private fun complete(active: List<String>?, err: BillingError) {
        refreshing = false
        val ctx = appCtx
        if (ctx != null) {
            val now = System.currentTimeMillis()
            if (active != null) {
                if (active.isNotEmpty()) {
                    applyActive(ctx, planOf(active[0]), "active")
                } else if (now < purchaseGraceUntil) {
                    _state.value = _state.value.copy(checking = false, everChecked = true)
                } else {
                    applyFree(ctx, BillingError.None)
                }
            } else {
                val cached = readCache(ctx)
                if (cached != null) {
                    _state.value = cached.copy(checking = false, error = err, everChecked = true)
                } else {
                    applyFree(ctx, err)
                }
            }
        }
        val w = ArrayList(waiters)
        waiters.clear()
        for (cb in w) cb()
    }

    // ---------------------------------------------------------------- plan (read from Bazaar)

    /**
     * Reads title / description / price of the subscription product from Cafe Bazaar, so the app shows what is
     * defined in the Bazaar panel and the product id can be renamed freely. The length (days) is taken from the
     * title/description in the panel (e.g. "365 days", "yearly", "سالانه", "۳۰ روزه").
     */
    fun loadPlan(onDone: (PlanLoad) -> Unit) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.post { loadPlan(onDone) }
            return
        }
        val ctx = appCtx ?: return onDone(PlanLoad.Error)
        if (!isBazaarInstalled(ctx)) return onDone(PlanLoad.Error)

        val ids = listOf(BillingConfig.SKU_MAIN)
        val done = AtomicBoolean(false)
        val cleanup = ArrayList<() -> Unit>()
        val timeout = Runnable {
            if (done.compareAndSet(false, true)) {
                runCleanup(cleanup)
                onDone(PlanLoad.Error)
            }
        }
        main.postDelayed(timeout, TIMEOUT_MS)
        fun finish(r: PlanLoad) {
            if (!done.compareAndSet(false, true)) return
            main.removeCallbacks(timeout)
            runCleanup(cleanup)
            if (r is PlanLoad.Found) {
                _plan.value = r.info
                writePlanCache(ctx, r.info)
            }
            onDone(r)
        }
        try {
            val payment = newPayment(ctx)
            val connection = connectTo(payment, {
                payment.getSubscriptionSkuDetails(ids) {
                    getSkuDetailsSucceed { list ->
                        val d = list.firstOrNull { it.sku == BillingConfig.SKU_MAIN }
                        if (d == null) {
                            finish(PlanLoad.NotFound(BillingConfig.SKU_MAIN))
                        } else {
                            finish(PlanLoad.Found(PlanInfo(
                                sku = d.sku,
                                title = d.title.trim(),
                                description = d.description.trim(),
                                priceText = d.price.trim(),
                                days = parseDays(d.title + " " + d.description) ?: 0,
                            )))
                        }
                    }
                    getSkuDetailsFailed { finish(PlanLoad.Error) }
                }
            }, {
                finish(PlanLoad.Error)
            })
            cleanup.add {
                try {
                    connection.disconnect()
                } catch (e: Exception) {
                }
            }
            if (done.get()) runCleanup(cleanup)
        } catch (e: Exception) {
            finish(PlanLoad.Error)
        }
    }

    private fun latinDigits(s: String): String {
        val sb = StringBuilder()
        for (ch in s) sb.append(when (ch) {
            in '\u06F0'..'\u06F9' -> '0' + (ch - '\u06F0')
            in '\u0660'..'\u0669' -> '0' + (ch - '\u0660')
            else -> ch
        })
        return sb.toString()
    }

    /** Length in days from the plan's title/description in the Bazaar panel; null if nothing recognisable. */
    private fun parseDays(text: String): Int? {
        val t = latinDigits(text).replace('\u200c', ' ').lowercase()
        Regex("(\\d+)\\s*(روز|day)").find(t)?.let { return it.groupValues[1].toInt() }
        Regex("(\\d+)\\s*(هفته|week)").find(t)?.let { return it.groupValues[1].toInt() * 7 }
        Regex("(\\d+)\\s*(ماه|month)").find(t)?.let {
            val n = it.groupValues[1].toInt()
            return if (n == 12) 365 else n * 30
        }
        Regex("(\\d+)\\s*(سال|year)").find(t)?.let { return it.groupValues[1].toInt() * 365 }
        val words = listOf(
            "سه ماه" to 90, "شش ماه" to 180, "یک ماه" to 30, "ماهانه" to 30, "ماهیانه" to 30, "monthly" to 30,
            "یک سال" to 365, "سالانه" to 365, "سالیانه" to 365, "yearly" to 365, "annual" to 365,
        )
        return words.firstOrNull { t.contains(it.first) }?.second
    }

    private fun writePlanCache(ctx: Context, p: PlanInfo) {
        val o = org.json.JSONObject()
            .put("sku", p.sku).put("title", p.title).put("desc", p.description)
            .put("price", p.priceText).put("days", p.days)
        prefs(ctx).edit().putString("plan_json", o.toString()).apply()
    }

    private fun readPlanCache(ctx: Context): PlanInfo? = try {
        val raw = prefs(ctx).getString("plan_json", null)
        if (raw == null) null else {
            val o = org.json.JSONObject(raw)
            PlanInfo(o.optString("sku"), o.optString("title"), o.optString("desc"), o.optString("price"), o.optInt("days", 0))
        }
    } catch (e: Exception) {
        null
    }

    // ---------------------------------------------------------------- purchase

    /**
     * Buy button. First asks Bazaar for the product (same call that fills the plan card): if Bazaar says the id
     * does not exist for this package we stop here with [PurchaseResult.NotFound] instead of opening a Bazaar
     * "product not found" dialog or silently switching to another id. If Bazaar cannot be queried (network),
     * the purchase is attempted directly.
     */
    fun purchase(
        activity: ComponentActivity,
        sku: String,
        tryFallback: Boolean = true,
        onResult: (PurchaseResult) -> Unit,   // last, so callers can use a trailing lambda
    ) {
        loadPlan { r ->
            when (r) {
                is PlanLoad.Found -> startPurchase(activity, r.info.sku, false, onResult)
                is PlanLoad.NotFound -> onResult(PurchaseResult.NotFound)
                PlanLoad.Error -> startPurchase(activity, sku, tryFallback, onResult)
            }
        }
    }

    private fun startPurchase(
        activity: ComponentActivity,
        sku: String,
        tryFallback: Boolean,
        onResult: (PurchaseResult) -> Unit,
    ) {
        val ctx = appCtx ?: activity.applicationContext
        if (!isBazaarInstalled(ctx)) {
            onResult(PurchaseResult.BazaarMissing)
            return
        }
        val done = AtomicBoolean(false)
        val cleanup = ArrayList<() -> Unit>()
        fun finish(r: PurchaseResult) {
            if (!done.compareAndSet(false, true)) return
            runCleanup(cleanup)
            onResult(r)
        }
        try {
            val payment = newPayment(ctx)
            val connection = connectTo(payment, {
                payment.subscribeProduct(
                    activity.activityResultRegistry,
                    PurchaseRequest(productId = sku, payload = UUID.randomUUID().toString())
                ) {
                    purchaseFlowBegan { }
                    failedToBeginFlow {
                        // Bazaar did not accept this product id: try the other configured id once.
                        val alt = BillingConfig.SKU_FALLBACK
                        if (tryFallback && alt != null && done.compareAndSet(false, true)) {
                            runCleanup(cleanup)
                            main.post { startPurchase(activity, alt, false, onResult) }
                        } else {
                            finish(PurchaseResult.Failed)
                        }
                    }
                    purchaseSucceed { p ->
                        purchaseGraceUntil = System.currentTimeMillis() + 2L * 60L * 1000L
                        applyActive(ctx, planOf(p.productId), "purchase")
                        finish(PurchaseResult.Success)
                        main.postDelayed({ refresh() }, 4000L)
                    }
                    purchaseCanceled { finish(PurchaseResult.Cancelled) }
                    purchaseFailed { finish(PurchaseResult.Failed) }
                }
            }, {
                finish(PurchaseResult.Failed)
            })
            cleanup.add {
                try {
                    connection.disconnect()
                } catch (e: Exception) {
                }
            }
            if (done.get()) runCleanup(cleanup)
        } catch (e: Exception) {
            finish(PurchaseResult.Failed)
        }
    }

    // ---------------------------------------------------------------- state changes

    private fun applyActive(ctx: Context, plan: String, source: String) {
        val now = System.currentTimeMillis()
        val sp = prefs(ctx)
        if (!sp.getBoolean("was_pro", false)) {
            logEvent(ctx, if (source == "purchase") "purchased" else "active", plan)
        }
        val mac = Integrity.mac(ctx, "pro|$plan|$now")
        sp.edit()
            .putBoolean("pro", true).putString("plan", plan).putLong("at", now).putString("mac", mac)
            .putBoolean("was_pro", true).putBoolean("ever", true)
            .apply()
        _state.value = Entitlement(
            pro = true, plan = plan, verifiedAtMs = now, live = true,
            checking = false, error = BillingError.None, everChecked = true
        )
    }

    private fun applyFree(ctx: Context, err: BillingError) {
        val sp = prefs(ctx)
        if (sp.getBoolean("was_pro", false)) logEvent(ctx, "ended", sp.getString("plan", "") ?: "")
        sp.edit().putBoolean("pro", false).putBoolean("was_pro", false).remove("mac").remove("at").apply()
        _state.value = Entitlement(pro = false, checking = false, error = err, everChecked = true)
    }

    private fun readCache(ctx: Context): Entitlement? {
        val sp = prefs(ctx)
        if (!sp.getBoolean("pro", false)) return null
        val plan = sp.getString("plan", "") ?: ""
        val at = sp.getLong("at", 0L)
        val mac = sp.getString("mac", "") ?: ""
        if (mac != Integrity.mac(ctx, "pro|$plan|$at")) return null
        val now = System.currentTimeMillis()
        if (at <= 0L || at > now + 5L * 60L * 1000L) return null   // clock rolled back
        if (now - at > GRACE_MS) return null                         // not verified for too long
        return Entitlement(pro = true, plan = plan, verifiedAtMs = at, live = false, checking = true)
    }

    private fun logEvent(ctx: Context, type: String, plan: String) {
        val sp = prefs(ctx)
        val old = sp.getString("history", "") ?: ""
        val list = old.split("\n").filter { it.isNotEmpty() }.toMutableList()
        list.add("${System.currentTimeMillis()}|$type|$plan")
        while (list.size > 40) list.removeAt(0)
        sp.edit().putString("history", list.joinToString("\n")).apply()
    }

    // ---------------------------------------------------------------- helpers

    /** The plan label comes from the length Bazaar reports for that product, so the id can be named anything. */
    private fun planOf(sku: String): String {
        val p = _plan.value
        val days = if (p != null && p.sku == sku) p.days else 0
        return when {
            days >= 300 -> "yearly"
            days in 20..45 -> "monthly"
            sku == BillingConfig.SKU_YEARLY -> "yearly"
            sku == BillingConfig.SKU_MONTHLY -> "monthly"
            else -> "pro"
        }
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun runCleanup(list: ArrayList<() -> Unit>) {
        val copy = ArrayList(list)
        list.clear()
        for (c in copy) c()
    }

    private fun newPayment(ctx: Context): Payment {
        val check = if (BillingConfig.RSA_KEY.isBlank()) {
            SecurityCheck.Disable
        } else {
            SecurityCheck.Enable(rsaPublicKey = BillingConfig.RSA_KEY)
        }
        return Payment(context = ctx, config = PaymentConfiguration(localSecurityCheck = check))
    }

    private fun connectTo(payment: Payment, onOk: () -> Unit, onFail: () -> Unit) = payment.connect {
        connectionSucceed { onOk() }
        connectionFailed { onFail() }
        disconnected { }
    }
}
