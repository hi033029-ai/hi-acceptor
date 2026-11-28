package com.hiacceptor

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.location.Geocoder
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class HiAcceptorAccessibilityService : AccessibilityService() {
  companion object {
    const val PREFS = "hiaccept.local"
    internal const val JEENY = "me.com.easytaxista"
    private const val BOLT = "ee.mtakso.driver"

    internal fun driverPackage(json: String?): String? = runCatching {
      JSONObject(json ?: "{}").optString("targetPackage", JEENY).takeIf { it == JEENY || it == BOLT }
    }.getOrNull()
    @Volatile var instance: HiAcceptorAccessibilityService? = null
    @Volatile var serviceConnected = false
  }

  private data class Parsed(val fare: Double, val currency: String, val pickupMinutes: Double, val destination: String)
  private data class Circle(val id: String, val label: String, val latitude: Double, val longitude: Double, val radiusMeters: Double, val names: List<String>)
  private val confirmedTripLabels = setOf(
    "arrived at pickup", "pickup passenger", "start trip", "end trip", "complete trip",
    "وصل إلى موقع الاستلام", "وصل لموقع الاستلام", "استلام الراكب", "بدء الرحلة", "إنهاء الرحلة", "إكمال الرحلة"
  )
  private enum class DriverScreen { OFFER, ACTIVE_TRIP, OFFLINE_HOME, ONLINE_HOME, UNKNOWN }

  private data class Offer(val windowId: Int, val driverPackage: String, val text: String, val settingsJson: String?, val operationSession: String?)
  private data class PendingAcceptance(val offer: Offer, val expiresAt: Long, val preferredArea: String?)

  private var activeOffer: Offer? = null
  private var handledOffer: Offer? = null
  private var pendingLookup: Offer? = null
  private var pendingAcceptance: PendingAcceptance? = null
  private var lastOnlineAttemptAt = 0L
  private var lastGeocodeAt = 0L
  private var lastToastAt = 0L
  private var lastSeenWriteAt = 0L
  private var lastActiveTripAt = 0L
  private var eventCount = 0
  private val moneyRegex = Regex(
    "(?:(?:﷼|SAR|SR|ر\\.?\\s?س|ريال)\\s*\\d+(?:[.,]\\d{1,2})?|\\d+(?:[.,]\\d{1,2})?\\s*(?:﷼|SAR|SR|ر\\.?\\s?س|ريال))",
    RegexOption.IGNORE_CASE
  )
  private val moneyCaptureRegex = Regex(
    "(?:(﷼|SAR|SR|ر\\.?\\s?س|ريال)\\s*(\\d+(?:[.,]\\d{1,2})?)|(\\d+(?:[.,]\\d{1,2})?)\\s*(﷼|SAR|SR|ر\\.?\\s?س|ريال))",
    RegexOption.IGNORE_CASE
  )
  private val etaRegex = Regex(
    "\\d+(?:[.,]\\d{1,2})?\\s*(?:min|mins|minute|minutes|دقيقة|دقائق|د)(?![\\p{L}])",
    RegexOption.IGNORE_CASE
  )
  private var settings = JSONObject()
  private val geocoderExecutor = Executors.newSingleThreadExecutor()
  private val mainHandler = Handler(Looper.getMainLooper())

  override fun onServiceConnected() {
    super.onServiceConnected()
    instance = this
    serviceConnected = true
    serviceInfo = (serviceInfo ?: AccessibilityServiceInfo()).apply {
      eventTypes = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
        AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED or AccessibilityEvent.TYPE_WINDOWS_CHANGED or
        AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED
      feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
      flags = flags or AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
      notificationTimeout = 0
      // Window changes may be reported by Android instead of Jeeny.
      packageNames = null
    }
    showStatusToast("HI Acceptor connected")
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val manager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
      manager.createNotificationChannel(NotificationChannel("hi_acceptor_matches", "Accepted ride requests", NotificationManager.IMPORTANCE_DEFAULT))
    }
  }

  private fun readSettings(json: String?): JSONObject =
    runCatching { JSONObject(json ?: "{}") }.getOrDefault(JSONObject())

  fun scheduleOnlineTap() {
    mainHandler.postDelayed({
      if (serviceConnected && getSharedPreferences(PREFS, MODE_PRIVATE).getBoolean("operationEnabled", false)) {
        rootInActiveWindow?.let { ensureOnline(it) }
      }
    }, 1500)
  }

  override fun onAccessibilityEvent(event: AccessibilityEvent?) {
    if (event == null) return
    val windowChanged = event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED
    val sender = event.packageName?.toString()
    if (!windowChanged && sender != JEENY && sender != BOLT) return
    val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
    if (!prefs.getBoolean("operationEnabled", false)) {
      activeOffer = null
      pendingAcceptance = null
      return
    }
    val settingsJson = prefs.getString("settings", null)
    val target = driverPackage(settingsJson) ?: return
    if (!windowChanged && sender != target) return
    val foreground = rootInActiveWindow
    if (windowChanged) {
      val previous = activeOffer
      if (previous != null && visibleDriverRoot(previous.windowId, target, foreground) == null) activeOffer = null
    }
    val primaryRoot = visibleDriverRoot(event.windowId, target, foreground) ?: return
    val isForeground = foreground?.windowId == primaryRoot.windowId
    eventCount++

    val allText = collectText(primaryRoot).joinToString(" | ").take(5000)
    val screen = classifyScreen(allText, listOf(primaryRoot))
    if (screen != DriverScreen.OFFER && activeOffer?.windowId == primaryRoot.windowId) activeOffer = null
    if (pendingAcceptance?.offer?.let { it.windowId == primaryRoot.windowId && it.driverPackage == target } == true) confirmAcceptance(prefs, primaryRoot, screen)
    if (screen == DriverScreen.ACTIVE_TRIP) {
      lastActiveTripAt = SystemClock.elapsedRealtime()
      recordSeen(prefs, "[state=ACTIVE_TRIP] Ignored active trip")
      return
    }
    if (screen == DriverScreen.OFFLINE_HOME) {
      if (target == JEENY && isForeground && ensureOnline(primaryRoot)) return
      recordSeen(prefs, "[state=OFFLINE_HOME] No offer")
      return
    }
    if (screen != DriverScreen.OFFER) {
      recordSeen(prefs, "[state=${screen.name}] Ignored non-offer screen")
      return
    }
    val snapshot = Offer(primaryRoot.windowId, target, allText, settingsJson, prefs.getString("operationSession", null))
    val offer = activeOffer?.takeIf { it == snapshot } ?: snapshot.also { activeOffer = it }
    if (offer === handledOffer || offer === pendingLookup) return
    settings = readSettings(offer.settingsJson)
    val candidate = parseDetails(allText, target)
    if (target == BOLT && candidate == null) {
      prefs.edit().putString("lastEvent", "Skipped: Bolt fare or pickup time was unclear").apply()
      return
    }
    val parsed = candidate?.takeIf(::matchesRules)
    val excluded = readCircles("excludedAreas")
    val preferred = readCircle(settings.optJSONObject("preferredArea"))
    val destinationQuery = parsed?.destination ?: extractDestination(allText, target)
    if (candidate != null && parsed == null) {
      declineOffer(offer, "Ride does not meet your saved fare, pickup-time, currency, or destination rules")
      return
    }
    if (parsed == null && excluded.isEmpty()) {
      val reason = evaluateReason(allText)
      if (reason.isNotBlank()) prefs.edit().putString("lastEvent", "Skipped: $reason").apply()
      return
    }
    val now = SystemClock.elapsedRealtime()

    if (excluded.isEmpty() && preferred == null) {
      completeDecision(offer, emptyList())
      return
    }

    if (!Geocoder.isPresent()) {
      if (excluded.isNotEmpty()) prefs.edit().putString("lastEvent", "Skipped: Android location lookup is unavailable; excluded-area check could not be verified").apply()
      else completeDecision(offer, emptyList())
      return
    }
    if (destinationQuery.isNullOrBlank()) {
      prefs.edit().putString("lastEvent", "Skipped: destination name could not be identified for area matching").apply()
      return
    }
    if (pendingLookup != null || now - lastGeocodeAt < 1000) return
    lastGeocodeAt = now
    pendingLookup = offer
    geocoderExecutor.execute {
      val locations = runCatching {
        @Suppress("DEPRECATION")
        Geocoder(this, Locale.getDefault()).getFromLocationName(destinationQuery, 5).orEmpty().map { it.latitude to it.longitude }
      }.getOrDefault(emptyList()).distinct()
      mainHandler.post {
        if (pendingLookup !== offer) return@post
        pendingLookup = null
        if (locations.isEmpty() || (offer.driverPackage == BOLT && locations.size != 1)) {
          if (excluded.isNotEmpty()) {
            if (currentOfferRoot(offer, prefs) == null) return@post
            handledOffer = offer
            prefs.edit().putString("lastEvent", "Skipped: destination location was not uniquely resolved; excluded-area check could not be verified").apply()
          }
          else completeDecision(offer, emptyList())
          return@post
        }
        completeDecision(offer, locations)
      }
    }
  }

  private fun visibleDriverRoot(windowId: Int, target: String, foreground: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
    if (foreground != null && foreground.windowId == windowId) {
      return foreground.takeIf { it.packageName?.toString() == target }
    }
    val visibleWindows = windows.orEmpty()
    val foregroundLayer = visibleWindows.firstOrNull { it.id == foreground?.windowId }?.layer ?: return null
    val overlay = visibleWindows.firstOrNull { it.id == windowId && it.layer > foregroundLayer } ?: return null
    return overlay.root?.takeIf { it.windowId == windowId && it.packageName?.toString() == target }
  }

  private fun currentOfferRoot(offer: Offer, prefs: SharedPreferences): AccessibilityNodeInfo? {
    if (!serviceConnected || !prefs.getBoolean("operationEnabled", false) ||
        activeOffer !== offer || handledOffer === offer ||
        prefs.getString("settings", null) != offer.settingsJson ||
        prefs.getString("operationSession", null) != offer.operationSession ||
        SystemClock.elapsedRealtime() - lastActiveTripAt < 5000L) return null
    val root = visibleDriverRoot(offer.windowId, offer.driverPackage, rootInActiveWindow) ?: return null
    val text = collectText(root).joinToString(" | ").take(5000)
    return root.takeIf { text == offer.text && classifyScreen(text, listOf(root)) == DriverScreen.OFFER }
  }

  private fun declineOffer(offer: Offer, reason: String) {
    val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
    val root = currentOfferRoot(offer, prefs) ?: return
    handledOffer = offer
    if (performNodeClick(findRejectNode(root), root.windowId, offer.driverPackage)) {
      prefs.edit().putString("lastEvent", "Decline requested (unconfirmed): $reason").apply()
      if (offer.driverPackage == JEENY && rootInActiveWindow?.windowId == offer.windowId) scheduleMapRecenter(offer.operationSession)
    } else {
      prefs.edit().putString("lastEvent", "Skipped: $reason; decline control unavailable").apply()
    }
  }

  private fun ensureOnline(root: AccessibilityNodeInfo): Boolean {
    val now = SystemClock.elapsedRealtime()
    if (now - lastOnlineAttemptAt < 5000) return false
    if (driverPackage(getSharedPreferences(PREFS, MODE_PRIVATE).getString("settings", null)) != JEENY ||
        root.packageName?.toString() != JEENY ||
        classifyScreen(collectText(root).joinToString(" | "), listOf(root)) != DriverScreen.OFFLINE_HOME) return false
    val clicked = performNodeClick(findGoOnlineNode(root), root.windowId)
    if (clicked) {
      lastOnlineAttemptAt = now
      getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("lastEvent", "Jeeny online mode started").apply()
      return true
    }
    return false
  }

  private fun completeDecision(offer: Offer, points: List<Pair<Double, Double>>) {
    val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
    settings = readSettings(offer.settingsJson)
    val currentText = offer.text
    val excluded = readCircles("excludedAreas")
    val preferred = readCircle(settings.optJSONObject("preferredArea"))
    val destinationText = extractDestination(currentText, offer.driverPackage).orEmpty()
    val keywordPoints = if (offer.driverPackage == JEENY) smartDestinationPoints(destinationText, excluded) else emptyList()
    val excludedMatch = excluded.firstOrNull { area ->
      points.any { insideCircle(it.first, it.second, area) } || keywordPoints.any { insideCircle(it.first, it.second, area) }
    }
    if (excludedMatch != null) {
      declineOffer(offer, "Offer matched excluded area '${excludedMatch.label}'")
      return
    }
    val root = currentOfferRoot(offer, prefs) ?: return
    if (excluded.isNotEmpty() && points.isEmpty()) {
      prefs.edit().putString("lastEvent", "Skipped: excluded-area location was not verified").apply()
      return
    }

    if (parseDetails(currentText, offer.driverPackage)?.let(::matchesRules) == null) {
      prefs.edit().putString("lastEvent", "Skipped: request does not meet your fare, currency, or pickup rules").apply()
      return
    }

    val point = points.firstOrNull()
    val isPreferred = point != null && preferred != null && insideCircle(point.first, point.second, preferred)
    handledOffer = offer
    if (performNodeClick(findAcceptNode(root), root.windowId, offer.driverPackage)) {
      pendingAcceptance = PendingAcceptance(offer, SystemClock.elapsedRealtime() + 5000L, preferred?.label?.takeIf { isPreferred })
      prefs.edit().putString("lastEvent", "Accept requested (unconfirmed)").apply()
    } else {
      prefs.edit().putString("lastEvent", "Skipped: accept control unavailable").apply()
    }
  }

  private fun confirmAcceptance(prefs: SharedPreferences, root: AccessibilityNodeInfo, screen: DriverScreen) {
    val pending = pendingAcceptance ?: return
    val offer = pending.offer
    if (root.windowId != offer.windowId ||
        prefs.getString("operationSession", null) != offer.operationSession ||
        SystemClock.elapsedRealtime() > pending.expiresAt ||
        (screen == DriverScreen.OFFER && collectText(root).joinToString(" | ").take(5000) != offer.text)) {
      pendingAcceptance = null
      return
    }
    if (screen != DriverScreen.ACTIVE_TRIP) return
    if (!collectText(root).any { text -> confirmedTripLabels.any { it.equals(text.trim(), ignoreCase = true) } }) return
    pendingAcceptance = null
    val message = pending.preferredArea?.let { "Accepted a matching request inside preferred area '$it'" }
      ?: "Accepted a request matching all configured rules"
    prefs.edit().putString("lastEvent", message).apply()
    recordOutcome(prefs, accepted = true)
    showStatusToast("Accepted matching ride")
    notifyAccepted()
  }

  private fun scheduleMapRecenter(operationSession: String?) {
    val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
    var recentered = false
    listOf(350L, 900L, 1800L).forEach { delay -> mainHandler.postDelayed({
      if (recentered || !serviceConnected ||
          !prefs.getBoolean("operationEnabled", false) ||
          prefs.getString("operationSession", null) != operationSession ||
          driverPackage(prefs.getString("settings", null)) != JEENY) return@postDelayed
      if (SystemClock.elapsedRealtime() - lastActiveTripAt < 5000L) return@postDelayed
      val root = rootInActiveWindow?.takeIf { it.packageName?.toString() == JEENY } ?: return@postDelayed
      val text = collectText(root).joinToString(" | ").take(5000)
      val state = classifyScreen(text, listOf(root))
      if (state != DriverScreen.ONLINE_HOME) return@postDelayed
      if (performNodeClick(findMapRecenterNode(root), root.windowId)) recentered = true
    }, delay) }
  }

  private fun findMapRecenterNode(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
    val description = sequenceOf(node.contentDescription?.toString(), node.text?.toString()).filterNotNull().joinToString(" ").lowercase(Locale.ROOT)
    val resourceId = node.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
    val recenterLabel = listOf("my location", "current location", "your location", "recenter", "re-center", "locate", "center", "relocate", "موقعي", "موقعك", "الموقع الحالي", "إعادة التمركز", "تحديد الموقع").any(description::contains)
    val recenterResource = listOf("my_location", "current_location", "recenter", "location_button", "user_location").any(resourceId::contains)
    if ((recenterLabel || recenterResource) && node.isEnabled && node.isClickable) return node
    for (index in 0 until node.childCount) {
      val child = node.getChild(index) ?: continue
      findMapRecenterNode(child)?.let { return it }
    }
    return null
  }

  private fun performNodeClick(node: AccessibilityNodeInfo?, windowId: Int, target: String = JEENY): Boolean {
    var current = node
    while (current != null) {
      if (current.packageName?.toString() != target || current.windowId != windowId) return false
      if (current.isClickable) {
        return current.isVisibleToUser && current.isEnabled && current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
      }
      current = current.parent
    }
    return false
  }

  private fun parseDetails(text: String, target: String): Parsed? {
    if (target == BOLT) return parseBoltOffer(text)
    val fareRegex = Regex("(?:fare|price|earnings|you['’]?ll\\s+earn|السعر|قيمة الرحلة)[^0-9﷼]{0,36}(?:﷼|SAR|SR|ر\\.س)?\\s*(\\d+(?:[.,]\\d{1,2})?)\\s*(﷼|SAR|SR|ر\\.س)?", RegexOption.IGNORE_CASE)
    val pickupRegex = Regex("(?:(?:pickup|pick-up|arrival|arrive|to pickup|وقت الوصول|وقت الاستلام)\\D{0,20}(\\d+(?:[.,]\\d{1,2})?)\\s*(?:min|mins|minute|minutes|دقيقة|دقائق)|(?:^|[|])\\s*(\\d+(?:[.,]\\d{1,2})?)\\s*(?:min|mins|minute|minutes)\\s*(?:away)?)", RegexOption.IGNORE_CASE)
    var amountText: String? = null
    var currencyToken = ""
    val keyed = fareRegex.find(text)
    if (keyed != null) {
      amountText = keyed.groupValues[1]
      currencyToken = when {
        keyed.groupValues[2].isNotBlank() -> keyed.groupValues[2]
        keyed.value.contains("﷼") || keyed.value.contains("SAR", true) || keyed.value.contains("SR", true) || keyed.value.contains("ر.س") || keyed.value.contains("you'll", true) || keyed.value.contains("you’ll", true) -> "SAR"
        else -> ""
      }
    }
    if (amountText == null || currencyToken.isBlank()) {
      val money = moneyCaptureRegex.find(text) ?: return null
      amountText = money.groupValues[2].ifBlank { money.groupValues[3] }
      currencyToken = money.groupValues[1].ifBlank { money.groupValues[4] }
    }
    if (currencyToken.isBlank()) return null
    val amount = (amountText ?: return null).replace(',', '.').toDoubleOrNull() ?: return null
    val pickup = pickupRegex.find(text)
    val etaText = pickup?.groupValues?.drop(1)?.firstOrNull(String::isNotBlank)
      ?: Regex("(\\d+(?:[.,]\\d{1,2})?)\\s*(?:min|mins|minute|minutes|دقيقة|دقائق)", RegexOption.IGNORE_CASE).find(text)?.groupValues?.get(1)
      ?: return null
    val eta = etaText.replace(',', '.').toDoubleOrNull() ?: return null
    val destination = extractDestination(text, target).orEmpty()
    return Parsed(amount, normalizeCurrency(currencyToken), eta, destination)
  }

  private fun parseBoltOffer(text: String): Parsed? {
    val amounts = moneyCaptureRegex.findAll(text).mapNotNull { match ->
      match.groupValues[2].ifBlank { match.groupValues[3] }.replace(',', '.').toDoubleOrNull()
    }.distinct().toList()
    val fare = amounts.singleOrNull() ?: return null
    val pickupLabel = """(?:pick[- ]?up(?: time)?|وقت الاستلام|وقت الوصول)"""
    val duration = """(\d+(?:[.,]\d{1,2})?)\s*(?:minutes?|mins?|دقيقة|دقائق)"""
    val pickupBefore = Regex("""(?:^|\|)\s*$pickupLabel\s*[:：]?\s*$duration\s*(?=\||$)""", RegexOption.IGNORE_CASE)
    val pickupAfter = Regex("""(?:^|\|)\s*$duration\s+to\s+pick[- ]?up\s*(?=\||$)""", RegexOption.IGNORE_CASE)
    val pickup = (pickupBefore.findAll(text) + pickupAfter.findAll(text))
      .mapNotNull { it.groupValues[1].replace(',', '.').toDoubleOrNull() }
      .distinct().singleOrNull() ?: return null
    return Parsed(fare, "SAR", pickup, extractDestination(text, BOLT).orEmpty())
  }

  private fun classifyScreen(allText: String, roots: List<AccessibilityNodeInfo>): DriverScreen {
    val normalized = allText.lowercase(Locale.ROOT)
    val activeMarkers = listOf(
      "arrived at pickup", "pickup passenger", "picking", "start trip", "end trip", "complete trip", "navigate",
      "وصل إلى موقع الاستلام", "وصل لموقع الاستلام", "استلام الراكب", "جاري الاستلام", "بدء الرحلة", "إنهاء الرحلة", "إكمال الرحلة", "ملاحة"
    )
    if (activeMarkers.any(normalized::contains)) return DriverScreen.ACTIVE_TRIP

    val offlineLabel = normalized.contains("you're offline") || normalized.contains("you’re offline") || normalized.contains("غير متصل")
    val onlineAction = normalized.contains("go online") || normalized.contains("تشغيل")
    val offline = offlineLabel && onlineAction
    if (offline) return DriverScreen.OFFLINE_HOME

    val hasMoney = moneyRegex.containsMatchIn(allText)
    val hasMinutes = etaRegex.containsMatchIn(allText)
    val hasAccept = roots.any { findAcceptNode(it) != null }
    if (hasMoney && hasMinutes && hasAccept) return DriverScreen.OFFER

    val looksOnline = listOf("online", "ready", "start accepting", "متصل", "جاهز").any(normalized::contains)
    return if (looksOnline) DriverScreen.ONLINE_HOME else DriverScreen.UNKNOWN
  }

  private fun matchesRules(parsed: Parsed): Boolean {
    val currency = parsed.currency
    val expectedCurrency = settings.optString("currency", "SAR").uppercase(Locale.ROOT)
    if (currency != expectedCurrency) return false
    val min = settings.optDouble("minFare", Double.NaN)
    val max = settings.optDouble("maxFare", Double.NaN)
    val maxPickup = settings.optDouble("maxPickupMinutes", 5.0)
    return min.isFinite() && max.isFinite() && max > min && parsed.fare >= min && parsed.fare <= max && parsed.pickupMinutes <= maxPickup
  }

  private fun evaluateReason(text: String): String {
    if (settings.optDouble("maxFare", 0.0) <= settings.optDouble("minFare", 0.0)) return "minimum and maximum fare must be set"
    if (!Regex("(?:fare|price|earnings|you['’]?ll\\s+earn|السعر|قيمة الرحلة)", RegexOption.IGNORE_CASE).containsMatchIn(text)) return "fare not clearly identified"
    if (!Regex("(?:pickup|pick-up|arrival|arrive|to pickup|وقت الوصول|وقت الاستلام)", RegexOption.IGNORE_CASE).containsMatchIn(text)) return "pickup time not clearly identified"
    return "request details are unclear or do not meet your fare, currency, or pickup rules"
  }

  private fun extractDestination(text: String, target: String): String? {
    if (target == BOLT) {
      val label = Regex("""(?:^|\|)\s*(?:destination|drop[- ]?off|الوجهة|موقع النزول)\b\s*[:：]?\s*([^|]{2,80})""", RegexOption.IGNORE_CASE)
      return label.find(text)?.groupValues?.get(1)?.trim()?.takeIf(String::isNotBlank)
    }
    val destinationRegex = Regex("(?:destination|drop-?off|to|الوجهة|الى|إلى)\\s*[:：]?\\s*([^,;|]{2,80})", RegexOption.IGNORE_CASE)
    return destinationRegex.find(text)?.groupValues?.get(1)?.trim()?.takeIf(String::isNotBlank)
  }

  /**
   * Maps common Arabic/English spellings to the center of a saved exclusion
   * circle. The circle center is the user's selected coordinate, so no
   * unverified third-party neighborhood coordinate is hard-coded here.
   */
  private fun smartDestinationPoints(destination: String, areas: List<Circle>): List<Pair<Double, Double>> {
    val normalized = normalizeDestination(destination)
    if (normalized.isBlank()) return emptyList()
    val aliases = mapOf(
      "الحجون" to "hujun", "al hujun" to "hujun", "al-hujun" to "hujun",
      "الحجون مكة" to "hujun", "hujun" to "hujun",
      "الخالدية" to "khalidiyah", "al khalidiyah" to "khalidiyah", "al-khalidiyah" to "khalidiyah",
      "الخالديه" to "khalidiyah", "khalidiyah" to "khalidiyah"
    )
    val keys = aliases.filter { (alias, _) -> normalized.contains(normalizeDestination(alias)) }.values.toSet()
    return areas.filter { area ->
      val names = listOf(area.label) + area.names
      names.any { name ->
        val label = normalizeDestination(name)
        label.length >= 3 && (normalized.contains(label) || keys.any { key -> label.contains(key) || key.contains(label) })
      }
    }.map { it.latitude to it.longitude }
  }

  private fun normalizeDestination(value: String): String = value.lowercase(Locale.ROOT)
    .replace('أ', 'ا').replace('إ', 'ا').replace('آ', 'ا')
    .replace('ة', 'ه').replace('ى', 'ي')
    .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
    .trim()

  private fun notifyAccepted() {
    if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
    val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) Notification.Builder(this, "hi_acceptor_matches") else Notification.Builder(this)
    val notification = builder.setSmallIcon(android.R.drawable.ic_dialog_info)
      .setContentTitle("HI Acceptor matched a ride")
      .setContentText("A request in your selected driver app matched all your rules.")
      .setAutoCancel(true)
      .build()
    (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(2401, notification)
  }

  private fun readCircles(key: String): List<Circle> {
    val array = settings.optJSONArray(key) ?: return emptyList()
    return (0 until minOf(array.length(), 5)).mapNotNull { readCircle(array.optJSONObject(it)) }
  }

  private fun readCircle(value: JSONObject?): Circle? {
    if (value == null) return null
    val lat = value.optDouble("latitude", Double.NaN)
    val lng = value.optDouble("longitude", Double.NaN)
    val radius = value.optDouble("radiusMeters", Double.NaN)
    if (!lat.isFinite() || lat !in -90.0..90.0 || !lng.isFinite() || lng !in -180.0..180.0 || !radius.isFinite() || radius !in 250.0..10000.0) return null
    val names = value.optJSONArray("names")?.let { array -> (0 until minOf(array.length(), 40)).mapNotNull { array.optString(it).takeIf(String::isNotBlank) } } ?: emptyList()
    return Circle(value.optString("id"), value.optString("label", "Area"), lat, lng, radius, names)
  }

  private fun insideCircle(latitude: Double, longitude: Double, circle: Circle): Boolean = distanceMeters(latitude, longitude, circle.latitude, circle.longitude) <= circle.radiusMeters

  private fun distanceMeters(aLat: Double, aLng: Double, bLat: Double, bLng: Double): Double {
    val toRadians = Math.PI / 180.0
    val dLat = (bLat - aLat) * toRadians
    val dLng = (bLng - aLng) * toRadians
    val h = sin(dLat / 2) * sin(dLat / 2) + cos(aLat * toRadians) * cos(bLat * toRadians) * sin(dLng / 2) * sin(dLng / 2)
    return 6371000.0 * 2 * atan2(sqrt(h), sqrt(1 - h))
  }

  private fun normalizeCurrency(value: String): String {
    val v = value.uppercase(Locale.ROOT).replace(" ", "").replace(".", "")
    return when (v) {
      "SR", "رس", "﷼", "ريال", "SAR" -> "SAR"
      else -> v
    }
  }

  private fun collectText(node: AccessibilityNodeInfo): List<String> {
    val own = sequenceOf(node.text?.toString(), node.contentDescription?.toString()).filterNotNull().filter(String::isNotBlank).toList()
    val children = (0 until node.childCount).flatMap { index -> node.getChild(index)?.let(::collectText) ?: emptyList() }
    return own + children
  }

  private fun findGoOnlineNode(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
    val label = sequenceOf(node.text?.toString(), node.contentDescription?.toString()).filterNotNull().joinToString(" ").lowercase(Locale.ROOT)
    val goOnline = listOf("go online", "start accepting", "start accepting rides", "start work", "بدء العمل", "بدء استقبال الرحلات", "تشغيل").any(label::contains)
    if (goOnline && node.isEnabled && (node.isClickable || node.childCount == 0)) return node
    for (index in 0 until node.childCount) {
      val child = node.getChild(index) ?: continue
      findGoOnlineNode(child)?.let { return it }
    }
    return null
  }

  private fun findAcceptNode(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
    val labels = listOfNotNull(node.text, node.contentDescription).map { it.toString().trim().lowercase(Locale.ROOT) }
    val explicitAccept = listOf("accept", "accept ride", "accept now", "take ride", "قبول", "قبول الطلب", "اقبل").any { it in labels }
    if (explicitAccept && node.isVisibleToUser && node.isEnabled && (node.isClickable || node.childCount == 0)) return node
    for (index in 0 until node.childCount) {
      val child = node.getChild(index) ?: continue
      findAcceptNode(child)?.let { return it }
    }
    return null
  }

  private fun findRejectNode(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
    val labels = listOfNotNull(node.text, node.contentDescription).map { it.toString().trim().lowercase(Locale.ROOT) }
    val resourceId = node.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
    val explicitDecline = listOf("decline", "decline ride", "reject", "reject ride", "skip", "skip ride", "ignore", "not interested", "dismiss", "cancel request", "no thanks", "رفض", "رفض الطلب", "تخطي", "تخطي الرحلة", "تجاهل").any { it in labels }
    val declineResource = listOf("decline_ride", "reject_ride", "skip_ride", "cancel_request", "dismiss_offer").any { resourceId.substringAfterLast('/') == it }
    if ((explicitDecline || declineResource) && node.isVisibleToUser && node.isEnabled &&
        (node.isClickable || node.childCount == 0)) return node
    for (index in 0 until node.childCount) {
      val child = node.getChild(index) ?: continue
      findRejectNode(child)?.let { return it }
    }
    return null
  }

  private fun showStatusToast(message: String, cooldownMs: Long = 2500L) {
    val now = SystemClock.elapsedRealtime()
    if (now - lastToastAt < cooldownMs) return
    lastToastAt = now
    mainHandler.post { Toast.makeText(applicationContext, message, Toast.LENGTH_SHORT).show() }
  }

  private fun recordSeen(prefs: SharedPreferences, note: String) {
    val now = SystemClock.elapsedRealtime()
    if (now - lastSeenWriteAt < 1000) return
    lastSeenWriteAt = now
    prefs.edit().putString("lastSeen", "$note [events: $eventCount]").apply()
  }

  private fun recordOutcome(prefs: SharedPreferences, accepted: Boolean) {
    val today = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
    val stats = runCatching { JSONObject(prefs.getString("outcomeStats", "{}") ?: "{}") }.getOrDefault(JSONObject())
    val lifetime = stats.optJSONObject("lifetime") ?: JSONObject().also { stats.put("lifetime", it) }
    val lifetimeKey = if (accepted) "accepted" else "declined"
    lifetime.put(lifetimeKey, lifetime.optInt(lifetimeKey, 0) + 1)
    val days = stats.optJSONObject("days") ?: JSONObject().also { stats.put("days", it) }
    val day = days.optJSONObject(today) ?: JSONObject().also { days.put(today, it) }
    day.put(lifetimeKey, day.optInt(lifetimeKey, 0) + 1)
    val cutoff = java.util.Calendar.getInstance().apply { add(java.util.Calendar.DAY_OF_YEAR, -6) }
    val cutoffText = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cutoff.time)
    days.keys().asSequence().filter { it < cutoffText }.toList().forEach { days.remove(it) }
    prefs.edit().putString("outcomeStats", stats.toString()).apply()
  }

  override fun onInterrupt() {
    serviceConnected = false
  }

  override fun onDestroy() {
    serviceConnected = false
    instance = null
    mainHandler.removeCallbacksAndMessages(null)
    geocoderExecutor.shutdownNow()
    super.onDestroy()
  }
}
