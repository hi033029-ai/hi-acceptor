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
import java.util.Currency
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
  private var onlineRequestedSession: String? = null
  private var onlineConfirmedSession: String? = null
  private var onlineClicksSent = 0
  private var lastOnlineActionAt = 0L
  private var recenterSession: String? = null
  private val periodicRecenter = object : Runnable {
    override fun run() {
      val session = recenterSession ?: return
      if (!isJeenySession(session)) return
      recenterJeenyMap(session)
      mainHandler.postDelayed(this, 60_000L)
    }
  }
  private var lastGeocodeAt = 0L
  private var lastToastAt = 0L
  private var lastSeenWriteAt = 0L
  private var lastActiveTripAt = 0L
  private var eventCount = 0
  private val currencyAliases = mapOf(
    "\u20C1" to "SAR", "SR" to "SAR", "﷼" to "SAR", "ر.س" to "SAR", "ر.س." to "SAR", "ريال سعودي" to "SAR",
    "د.أ" to "JOD", "د.إ" to "AED", "€" to "EUR", "£" to "GBP",
    "zł" to "PLN", "Kč" to "CZK", "Ft" to "HUF", "lei" to "RON",
    "₹" to "INR", "₦" to "NGN", "₴" to "UAH", "₺" to "TRY"
  )
  private val currencyCodes = Currency.getAvailableCurrencies().map { it.currencyCode }.toSet()
  private val currencyToken = (currencyCodes + currencyAliases.keys).sortedByDescending(String::length)
    .joinToString("|", prefix = "(?:", postfix = ")") { Regex.escape(it) }
  private val fareAmount = """[0-9]+(?:[., ][0-9]+)*"""
  private val localizedMoney = Regex(
    """(?<![\p{L}\p{N}.,+−-])(?:($currencyToken)\s*($fareAmount)|($fareAmount)\s*($currencyToken))(?![\p{L}\p{N}.,])""",
    RegexOption.IGNORE_CASE
  )
  private val minuteUnit = """(?:minutes?|mins?|minutos?|Minuten?|minut(?:es|os|y)?|perc|хв(?:илин[аи]?)?|мин(?:ут[аы]?)?|دقيقة|دقائق|منٹ|د)"""
  private val etaRegex = Regex("""\d+(?:[.,]\d{1,2})?\s*$minuteUnit(?![\p{L}])""", RegexOption.IGNORE_CASE)
  private val pickupLabel = """(?:pick[- ]?up(?: time)?|وقت الاستلام|وقت الوصول|استلام|tiempo de recogida|recogida|embarque|tempo de recolha|prise en charge|abholung|abholzeit|odbiór|czas odbioru|час подачі|وقتِ پک اپ)"""
  private val pickupDuration = """(\d+(?:[.,]\d{1,2})?)\s*$minuteUnit"""
  private val pickupBefore = Regex("""(?:^|\|)\s*$pickupLabel\s*[:：]?\s*(?:\|\s*)?$pickupDuration\s*(?=\||$)""", RegexOption.IGNORE_CASE)
  private val pickupAfter = Regex("""(?:^|\|)\s*$pickupDuration\s+(?:to\s+pick[- ]?up|hasta la recogida|avant la prise en charge)\s*(?=\||$)""", RegexOption.IGNORE_CASE)
  private val jeenyPickupAway = Regex("""(?:^|\|)\s*$pickupDuration\s+away\s*(?=\||$)""", RegexOption.IGNORE_CASE)
  private val jeenyEarningsAmount = Regex(
    """(?:^|\|)\s*(?:you['’]ll earn|you will earn)\s*[:：]?\s*\|\s*($fareAmount)\s*\|\s*net earning after fees and vat\s*(?=\||$)""",
    RegexOption.IGNORE_CASE
  )
  private val saudiCountry = Regex("""(?:Saudi Arabia|السعودية)(?=\s*[,|]|\s*$)""", RegexOption.IGNORE_CASE)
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

  fun startJeenyHomeActions() {
    mainHandler.post {
      val session = getSharedPreferences(PREFS, MODE_PRIVATE).getString("operationSession", null) ?: return@post
      if (!isJeenySession(session)) return@post
      onlineRequestedSession = session
      onlineClicksSent = 0
      lastOnlineActionAt = 0L
      startRecenterTimer(session)
      val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
      prefs.edit().putString("lastEvent", "Waiting for Jeeny to open").apply()
      for (delay in listOf(0L, 500L, 1500L, 3000L, 5000L, 8000L)) {
        mainHandler.postDelayed({
          if (onlineConfirmedSession != session && isJeenySession(session)) {
            val root = foregroundDriverRoot(JEENY)
            if (root == null) {
              prefs.edit().putString("lastEvent", "Jeeny screen is not visible to Android Accessibility").apply()
            } else {
              inspectDriverWindow(root, true, prefs, prefs.getString("settings", null), JEENY, session)
            }
          }
        }, delay)
      }
    }
  }

  private fun isJeenySession(session: String): Boolean {
    val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
    return serviceConnected && prefs.getBoolean("operationEnabled", false) &&
      prefs.getString("operationSession", null) == session &&
      driverPackage(prefs.getString("settings", null)) == JEENY
  }

  private fun startRecenterTimer(session: String) {
    if (recenterSession == session) return
    recenterSession = session
    mainHandler.removeCallbacks(periodicRecenter)
    mainHandler.postDelayed(periodicRecenter, 60_000L)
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
    val operationSession = prefs.getString("operationSession", null)
    if (target == JEENY && operationSession != null) startRecenterTimer(operationSession)
    val foreground = rootInActiveWindow
    if (windowChanged) {
      val previous = activeOffer
      if (previous != null && visibleDriverRoot(previous.windowId, target, foreground) == null) activeOffer = null
    }
    // Some window events report an unset or different ID during a transition.
    // Fall back only to a verified foreground window owned by the selected app.
    val primaryRoot = visibleDriverRoot(event.windowId, target, foreground) ?: foregroundDriverRoot(target)
    if (primaryRoot == null) {
      if (sender == target) prefs.edit().putString("lastEvent", "Driver app screen is not visible to Android Accessibility").apply()
      return
    }
    val isForeground = foreground?.windowId == primaryRoot.windowId || primaryRoot.window?.isActive == true
    inspectDriverWindow(primaryRoot, isForeground, prefs, settingsJson, target, operationSession)
  }

  private fun foregroundDriverRoot(target: String): AccessibilityNodeInfo? {
    val active = rootInActiveWindow
    if (active != null) return active.takeIf { it.packageName?.toString() == target }
    return windows.orEmpty().firstOrNull { it.isActive }?.root?.takeIf { it.packageName?.toString() == target }
  }

  private fun inspectDriverWindow(
    primaryRoot: AccessibilityNodeInfo,
    isForeground: Boolean,
    prefs: SharedPreferences,
    settingsJson: String?,
    target: String,
    operationSession: String?,
  ) {
    eventCount++

    val allText = collectText(primaryRoot).joinToString(" | ").take(5000)
    if (allText.isBlank()) {
      prefs.edit().putString("lastEvent", "Driver app opened, but its screen text is unavailable").apply()
      return
    }
    val screen = classifyScreen(allText, listOf(primaryRoot))
    if (screen != DriverScreen.OFFER && activeOffer?.windowId == primaryRoot.windowId) activeOffer = null
    if (pendingAcceptance?.offer?.let { it.windowId == primaryRoot.windowId && it.driverPackage == target } == true) confirmAcceptance(prefs, primaryRoot, screen)
    if (screen == DriverScreen.ACTIVE_TRIP) {
      lastActiveTripAt = SystemClock.elapsedRealtime()
      recordSeen(prefs, "[state=ACTIVE_TRIP] Ignored active trip")
      return
    }
    if (screen == DriverScreen.OFFLINE_HOME) {
      if (target == JEENY && isForeground && operationSession != null) ensureOnline(primaryRoot, operationSession)
      recordSeen(prefs, "[state=OFFLINE_HOME] No offer")
      return
    }
    if (target == JEENY && isForeground && operationSession != null &&
        onlineRequestedSession == operationSession && onlineClicksSent > 0 && onlineConfirmedSession != operationSession &&
        (screen == DriverScreen.OFFER || collectText(primaryRoot).any { isOnlineLabel(it) })) {
      onlineConfirmedSession = operationSession
      prefs.edit().putString("lastEvent", "Jeeny is online").apply()
      if (screen == DriverScreen.ONLINE_HOME) {
        recordSeen(prefs, "[state=ONLINE_HOME]")
        return
      }
    }
    if (screen != DriverScreen.OFFER) {
      if (screen == DriverScreen.ONLINE_HOME) {
        if (prefs.getString("lastSeen", "").orEmpty().contains("[state=ONLINE_HOME]").not()) {
          prefs.edit().putString("lastEvent", "Driver app is visible. Waiting for an offer.").apply()
        }
      } else if (findAcceptNode(primaryRoot) != null) {
        prefs.edit().putString("lastEvent", "Offer button found. Fare or pickup time is unreadable.").apply()
      } else if (prefs.getString("lastEvent", null) in setOf("Waiting for Jeeny to open", "Jeeny screen is not visible to Android Accessibility")) {
        prefs.edit().putString("lastEvent", "Jeeny is visible. No recognized ride or home control.").apply()
      }
      recordSeen(prefs, "[state=${screen.name}] Ignored non-offer screen")
      return
    }
    val snapshot = Offer(primaryRoot.windowId, target, allText, settingsJson, prefs.getString("operationSession", null))
    val offer = activeOffer?.takeIf { it == snapshot } ?: snapshot.also { activeOffer = it }
    if (offer === handledOffer || offer === pendingLookup) return
    settings = readSettings(offer.settingsJson)
    val candidate = parseDetails(allText, target)
    if (candidate == null) {
      prefs.edit().putString("lastEvent", "Skipped: fare, currency, or pickup time was unclear").apply()
      return
    }
    val ruleFailure = ruleFailure(candidate)
    if (ruleFailure != null) {
      if (!validRules()) {
        prefs.edit().putString("lastEvent", ruleFailure).apply()
        return
      }
      declineOffer(offer, ruleFailure)
      return
    }
    val excluded = readCircles("excludedAreas")
    val preferred = readCircle(settings.optJSONObject("preferredArea"))
    val destinationQuery = candidate.destination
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
    if (destinationQuery.isBlank()) {
      if (excluded.isEmpty()) completeDecision(offer, emptyList())
      else prefs.edit().putString("lastEvent", "Skipped: destination name could not be identified for area matching").apply()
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
    val root = visibleDriverRoot(offer.windowId, offer.driverPackage, rootInActiveWindow)
      ?: foregroundDriverRoot(offer.driverPackage)?.takeIf { it.windowId == offer.windowId }
      ?: return null
    val text = collectText(root).joinToString(" | ").take(5000)
    return root.takeIf { text == offer.text && classifyScreen(text, listOf(root)) == DriverScreen.OFFER }
  }

  private fun declineOffer(offer: Offer, reason: String) {
    val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
    val root = currentOfferRoot(offer, prefs) ?: return
    handledOffer = offer
    if (performNodeClick(findRejectNode(root, offer.driverPackage), root.windowId, offer.driverPackage)) {
      prefs.edit().putString("lastEvent", "Decline requested (unconfirmed): $reason").apply()
      if (offer.driverPackage == JEENY) offer.operationSession?.let(::scheduleMapRecenter)
    } else {
      prefs.edit().putString("lastEvent", "Skipped: $reason; decline control unavailable").apply()
    }
  }

  private fun ensureOnline(root: AccessibilityNodeInfo, session: String) {
    if (onlineRequestedSession != session || onlineConfirmedSession == session || !isJeenySession(session)) return
    val now = SystemClock.elapsedRealtime()
    if (lastOnlineActionAt != 0L && now - lastOnlineActionAt < 3000L) return
    val current = foregroundDriverRoot(JEENY)?.takeIf { it.windowId == root.windowId } ?: return
    if (classifyScreen(collectText(current).joinToString(" | "), listOf(current)) != DriverScreen.OFFLINE_HOME) return
    val prefs = getSharedPreferences(PREFS, MODE_PRIVATE)
    if (onlineClicksSent >= 2) {
      prefs.edit().putString("lastEvent", "Go Online was sent twice. Jeeny still shows Offline.").apply()
      return
    }
    lastOnlineActionAt = now
    val control = findGoOnlineNode(current)
    if (control == null) {
      prefs.edit().putString("lastEvent", "Jeeny is offline. Go Online is unavailable to Accessibility.").apply()
      return
    }
    if (!clickGoOnlineControl(control, current.windowId)) {
      prefs.edit().putString("lastEvent", "Jeeny is offline. Android did not accept the Go Online click.").apply()
      return
    }
    onlineClicksSent++
    prefs.edit().putString("lastEvent", "Go Online sent. Waiting for Jeeny to confirm.").apply()
  }

  private fun clickGoOnlineControl(control: AccessibilityNodeInfo, windowId: Int): Boolean {
    var node: AccessibilityNodeInfo? = control
    // A button can expose its label on a child and ACTION_CLICK on its wrapper.
    repeat(3) {
      val candidate = node ?: return false
      if (candidate.windowId != windowId || candidate.packageName?.toString() != JEENY ||
          !candidate.isVisibleToUser || !candidate.isEnabled) return false
      val supportsClick = candidate.isClickable ||
        candidate.actionList.any { it.id == AccessibilityNodeInfo.ACTION_CLICK }
      if (supportsClick && candidate.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
      val parent = candidate.parent ?: return false
      if (parent.childCount != 1 && !isGoOnlineControl(parent)) return false
      node = parent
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

  private fun scheduleMapRecenter(session: String) {
    var recentered = false
    for (delay in listOf(350L, 900L, 1800L)) {
      mainHandler.postDelayed({
        if (!recentered) recentered = recenterJeenyMap(session)
      }, delay)
    }
  }

  private fun recenterJeenyMap(session: String): Boolean {
    if (!isJeenySession(session) || SystemClock.elapsedRealtime() - lastActiveTripAt < 5000L) return false
    val root = foregroundDriverRoot(JEENY) ?: return false
    val visibleWindows = windows.orEmpty()
    val homeLayer = visibleWindows.firstOrNull { it.id == root.windowId }?.layer ?: return false
    // A separate Jeeny offer window may be displayed above the map.
    if (visibleWindows.any { it.layer > homeLayer && it.root?.packageName?.toString() == JEENY }) return false
    val text = collectText(root).joinToString(" | ").take(5000)
    if (classifyScreen(text, listOf(root)) != DriverScreen.ONLINE_HOME) return false
    return performNodeClick(findMapRecenterNode(root), root.windowId)
  }

  private fun findMapRecenterNode(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
    val labels = listOfNotNull(node.contentDescription, node.text).map(::normalizedControlLabel)
    val resourceId = node.viewIdResourceName?.substringAfterLast('/')?.lowercase(Locale.ROOT)
    val recenterLabel = listOf("my location", "current location", "your location", "recenter", "re-center", "recenter map", "موقعي", "موقعك", "الموقع الحالي", "إعادة التمركز", "تحديد الموقع").any { it in labels }
    val recenterResource = resourceId in setOf("my_location", "current_location", "recenter", "recenter_map", "location_button", "user_location")
    if ((recenterLabel || recenterResource) && node.isVisibleToUser && node.isEnabled &&
        (node.isClickable || node.childCount == 0)) return node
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

  private fun normalizeOfferText(text: String): String = buildString {
    for (character in text) {
      val digit = Character.digit(character, 10)
      when {
        digit >= 0 -> append(digit)
        character == '٫' -> append('.')
        character == '٬' -> append(',')
        character == '\u00a0' || character == '\u202f' -> append(' ')
        Character.getType(character) == Character.FORMAT.toInt() -> Unit
        else -> append(character)
      }
    }
  }

  private fun parseFareAmount(raw: String, currencyCode: String): Double? {
    val separators = raw.filter { it == '.' || it == ',' }
    val lastSeparator = raw.indexOfLast { it == '.' || it == ',' }
    val precision = Currency.getInstance(currencyCode).defaultFractionDigits
    val trailingDigits = raw.length - lastSeparator - 1
    if (lastSeparator >= 0 && trailingDigits == 3 && precision >= 3 && separators.length == 1 && ' ' !in raw) return null
    val decimal = lastSeparator >= 0 && trailingDigits in 1..precision
    val whole = if (decimal) raw.substring(0, lastSeparator) else raw
    val groups = whole.split('.', ',', ' ')
    if (groups.any(String::isEmpty) || (groups.size > 1 &&
        (groups.first().length !in 1..3 || groups.drop(1).any { it.length != 3 }))) return null
    if (decimal && separators.dropLast(1).contains(raw[lastSeparator])) return null
    val fraction = if (decimal) "." + raw.substring(lastSeparator + 1) else ""
    return (groups.joinToString("") + fraction).toDoubleOrNull()?.takeIf { it.isFinite() }
  }

  private fun parseDetails(text: String, target: String): Parsed? {
    val fares = localizedMoney.findAll(text).map { match ->
      val token = match.groupValues[1].ifBlank { match.groupValues[4] }
      val code = currencyAliases.entries.firstOrNull { it.key.equals(token, ignoreCase = true) }?.value
        ?: token.uppercase(Locale.ROOT)
      val amount = parseFareAmount(match.groupValues[2].ifBlank { match.groupValues[3] }, code)
      code to amount
    }.distinct().toList()
    val (currency, amount) = when {
      fares.size == 1 -> fares.single()
      fares.isEmpty() && target == JEENY -> "SAR" to jeenySaudiFare(text)
      else -> return null
    }
    val fare = amount ?: return null
    val pickupMatches = pickupBefore.findAll(text) + pickupAfter.findAll(text)
    val pickupValues = (if (target == JEENY) pickupMatches + jeenyPickupAway.findAll(text) else pickupMatches)
      .mapNotNull { it.groupValues[1].replace(',', '.').toDoubleOrNull() }.distinct().toList()
    val pickup = pickupValues.singleOrNull()
      ?: if (pickupValues.isEmpty() && target == JEENY && currency == "SAR") {
        // Some Jeeny cards only expose the ETA as a standalone duration.
        etaRegex.findAll(text).map { it.value.takeWhile { char -> char.isDigit() || char == '.' || char == ',' } }
          .mapNotNull { it.replace(',', '.').toDoubleOrNull() }.distinct().singleOrNull()
      } else null
    return Parsed(fare, currency, pickup ?: return null, extractDestination(text, target).orEmpty())
  }

  private fun jeenySaudiFare(text: String): Double? {
    // Some cards display the currency as an image with no accessible label.
    if (!saudiCountry.containsMatchIn(text)) return null
    val amount = jeenyEarningsAmount.findAll(text).singleOrNull()?.groupValues?.get(1) ?: return null
    return parseFareAmount(amount, "SAR")
  }

  private fun classifyScreen(allText: String, roots: List<AccessibilityNodeInfo>): DriverScreen {
    val normalized = allText.lowercase(Locale.ROOT)
    val activeMarkers = listOf(
      "arrived at pickup", "pickup passenger", "picking", "start trip", "end trip", "complete trip", "navigate",
      "وصل إلى موقع الاستلام", "وصل لموقع الاستلام", "استلام الراكب", "جاري الاستلام", "بدء الرحلة", "إنهاء الرحلة", "إكمال الرحلة", "ملاحة"
    )
    if (activeMarkers.any(normalized::contains)) return DriverScreen.ACTIVE_TRIP

    val offlineLabel = normalized.contains("you're offline") || normalized.contains("you’re offline") || normalized.contains("غير متصل")
    if (offlineLabel) return DriverScreen.OFFLINE_HOME

    val hasMoney = localizedMoney.containsMatchIn(allText) ||
      (roots.any { it.packageName?.toString() == JEENY } && jeenySaudiFare(allText) != null)
    val hasMinutes = etaRegex.containsMatchIn(allText)
    val hasAccept = roots.any { findAcceptNode(it) != null }
    if (hasMoney && hasMinutes && hasAccept) return DriverScreen.OFFER

    val looksOnline = listOf("online", "ready", "start accepting", "متصل", "جاهز").any(normalized::contains)
    return if (looksOnline) DriverScreen.ONLINE_HOME else DriverScreen.UNKNOWN
  }

  private fun validRules(): Boolean {
    val min = settings.optDouble("minFare", Double.NaN)
    val max = settings.optDouble("maxFare", Double.NaN)
    val pickup = settings.optDouble("maxPickupMinutes", Double.NaN)
    return settings.optString("currency", "SAR").uppercase(Locale.ROOT) in currencyCodes &&
      min.isFinite() && max.isFinite() && min >= 0 && max > min && pickup.isFinite() && pickup > 0
  }

  private fun matchesRules(parsed: Parsed): Boolean = ruleFailure(parsed) == null

  private fun ruleFailure(parsed: Parsed): String? {
    val currency = settings.optString("currency", "SAR").uppercase(Locale.ROOT)
    val min = settings.optDouble("minFare", Double.NaN)
    val max = settings.optDouble("maxFare", Double.NaN)
    val maxPickup = settings.optDouble("maxPickupMinutes", Double.NaN)
    return when {
      !validRules() -> "Check your saved ride rules"
      parsed.currency != currency -> "Fare currency is ${parsed.currency}, expected $currency"
      parsed.fare < min -> "Fare is below your minimum"
      parsed.fare > max -> "Fare is above your maximum"
      parsed.pickupMinutes > maxPickup -> "Pickup is over your time limit"
      else -> null
    }
  }

  private fun extractDestination(text: String, target: String): String? {
    if (target == BOLT || settings.optString("currency", "SAR") != "SAR") {
      val label = Regex("""(?:^|\|)\s*(?:destination|drop[- ]?off|destino|destinazione|ziel|zielort|miejsce docelowe|punkt docelowy|місце призначення|الوجهة|موقع النزول|منزل)\b\s*[:：]?\s*([^|]{2,80})""", RegexOption.IGNORE_CASE)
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

  private fun collectText(node: AccessibilityNodeInfo): List<String> {
    val own = sequenceOf(node.text?.toString(), node.contentDescription?.toString()).filterNotNull().map(::normalizeOfferText).filter(String::isNotBlank).toList()
    val children = (0 until node.childCount).flatMap { index -> node.getChild(index)?.let(::collectText) ?: emptyList() }
    return own + children
  }

  private fun normalizedControlLabel(value: CharSequence): String =
    normalizeOfferText(value.toString()).trim().lowercase(Locale.ROOT).replace(Regex("""\s+"""), " ")

  private fun isOnlineLabel(value: CharSequence): Boolean =
    normalizedControlLabel(value) in setOf("online", "on", "you're online", "you’re online", "متصل", "أنت متصل")

  private fun isGoOnlineControl(node: AccessibilityNodeInfo): Boolean {
    val labels = listOfNotNull(node.text, node.contentDescription).map(::normalizedControlLabel)
    val goOnline = listOf("go online", "start accepting", "start accepting rides", "start work", "بدء العمل", "بدء استقبال الرحلات", "تشغيل").any { it in labels }
    val resourceId = node.viewIdResourceName?.substringAfterLast('/')
    return goOnline || resourceId in setOf("go_online", "go_online_button", "btn_go_online")
  }

  private fun findGoOnlineNode(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
    if (isGoOnlineControl(node) && node.isVisibleToUser && node.isEnabled) return node
    for (index in 0 until node.childCount) {
      val child = node.getChild(index) ?: continue
      findGoOnlineNode(child)?.let { return it }
    }
    return null
  }

  private fun findAcceptNode(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
    val labels = listOfNotNull(node.text, node.contentDescription).map { normalizeOfferText(it.toString()).trim().lowercase(Locale.ROOT) }
    val explicitAccept = listOf("accept", "accept offer", "accept ride", "accept now", "take ride", "قبول", "قبول الطلب", "قبول الرحلة", "اقبل", "aceptar", "aceitar", "accepter", "annehmen", "akzeptieren", "akceptuj", "przyjmij", "прийняти", "принять", "قبول کریں").any { it in labels }
    if (explicitAccept && node.isVisibleToUser && node.isEnabled && (node.isClickable || node.childCount == 0)) return node
    for (index in 0 until node.childCount) {
      val child = node.getChild(index) ?: continue
      findAcceptNode(child)?.let { return it }
    }
    return null
  }

  private fun findRejectNode(node: AccessibilityNodeInfo, target: String): AccessibilityNodeInfo? {
    val labels = listOfNotNull(node.text, node.contentDescription).map { normalizeOfferText(it.toString()).trim().lowercase(Locale.ROOT) }
    val resourceId = node.viewIdResourceName?.lowercase(Locale.ROOT).orEmpty()
    val explicitDecline = listOf("decline", "decline ride", "reject", "reject ride", "skip", "skip ride", "ignore", "not interested", "dismiss", "cancel request", "no thanks", "رفض", "رفض الطلب", "تخطي", "تخطي الرحلة", "تجاهل", "rechazar", "recusar", "refuser", "ablehnen", "odrzuć", "відхилити", "отклонить", "مسترد کریں").any { it in labels }
    val declineResource = listOf("decline_ride", "reject_ride", "skip_ride", "cancel_request", "dismiss_offer").any { resourceId.substringAfterLast('/') == it }
    val jeenyOfferClose = target == JEENY && (
      listOf("close offer", "close ride offer", "close ride request", "dismiss offer", "dismiss ride request", "إغلاق العرض", "إغلاق طلب الرحلة").any { it in labels } ||
      resourceId.substringAfterLast('/') in setOf("close_offer", "close_ride_offer", "close_ride_request", "btn_close_offer")
    )
    if ((explicitDecline || declineResource || jeenyOfferClose) && node.isVisibleToUser && node.isEnabled &&
        (node.isClickable || node.childCount == 0)) return node
    for (index in 0 until node.childCount) {
      val child = node.getChild(index) ?: continue
      findRejectNode(child, target)?.let { return it }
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
