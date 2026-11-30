package com.urbanica.sunhome

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class SunHomeEngine(
    private val context: Context,
    private val onUiEvent: (kind: String, payloadJson: String) -> Unit,
    private val onNeedPermissions: (kind: String, pendingAction: () -> Unit) -> Unit,
) {
    companion object {
        const val DEFAULT_ADDRESS = "2B:80:03:E5:4B:9C"
        const val DEFAULT_NAME = "iStar&4B9C"
        const val DEFAULT_PORT = 47865
        const val DISCOVERY_PORT = 47866
        private const val PREFS_NAME = "sun_home_prefs"
    }

    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val netExecutor = Executors.newSingleThreadExecutor()
    private val clockExecutor = Executors.newSingleThreadScheduledExecutor()

    @Volatile
    var connMode: String = prefs.getString("conn_mode", "auto") ?: "auto"
        private set

    @Volatile
    var activeTransport: String = "ble" // "wifi" or "ble"
        private set

    @Volatile
    var pcHost: String = prefs.getString("pc_host", "") ?: ""
        private set

    @Volatile
    private var wifiConnected = false

    @Volatile
    private var wifiVer = 0

    @Volatile
    private var wifiPolling = false

    @Volatile
    private var appPaused = false

    @Volatile
    private var uiInitialized = false

    @Volatile
    private var bleReleasedOnBackground = false

    private val bgReleaseRunnable = Runnable {
        if (appPaused && activeTransport == "ble" && bleManager.isConnected && !micSync.isRunning) {
            bleReleasedOnBackground = true
            bleManager.disconnect(silent = true)
            emit("connection", JSONObject().apply {
                put("connected", false)
                put("connecting", false)
                put("msg", "BLE освобождён в фоне")
            })
        }
    }

    @Volatile
    private var appliedOnBleConnect = false

    private val settingsObj: JSONObject = loadSavedSettings()
    private val devicesList = JSONArray().apply {
        val addr = settingsObj.optString("device_address", DEFAULT_ADDRESS)
        val lbl = settingsObj.optString("device_label", "$DEFAULT_NAME ($DEFAULT_ADDRESS)")
        put(JSONObject().put("address", addr).put("label", lbl))
        if (!addr.equals(DEFAULT_ADDRESS, ignoreCase = true)) {
            put(JSONObject().put("address", DEFAULT_ADDRESS).put("label", "$DEFAULT_NAME ($DEFAULT_ADDRESS)"))
        }
    }

    private val liveState = JSONObject().apply {
        put("connected", false)
        put("connecting", false)
        put("statusMsg", "Готово")
        put("powerAll", true)
        put("powerFront", settingsObj.optBoolean("front_on", true))
        put("powerBack", settingsObj.optBoolean("back_on", true))
        put("frontMode", settingsObj.optString("front_mode", "mix"))
        put("frontTone", settingsObj.optInt("front_tone", 127))
        put("frontWW", settingsObj.optInt("front_ww", 128))
        put("frontCW", settingsObj.optInt("front_cw", 127))
        put("frontBr", settingsObj.optInt("front_brightness", 100))
        put("rgb", settingsObj.optJSONArray("rgb") ?: JSONArray(listOf(0, 180, 255)))
        put("rgbBr", settingsObj.optInt("rgb_brightness", 100))
        put("backMode", settingsObj.optString("active_back_mode", "color"))
        put("effectId", settingsObj.optInt("effect_id", 1))
        put("effectSpeed", settingsObj.optInt("effect_speed", 65))
        put("smoothness", settingsObj.optInt("smoothness", 35))
        put("ambiRunning", false)
        put("musicRunning", false)
        put("countdownRunning", false)
        put("countdownText", "--:--")
    }

    private var countdownTargetMs: Long? = null
    private var countdownAction = "off"
    private var lastScheduleMinute: String? = null
    private var clientId = "andr" + (1000..9999).random()

    val bleManager = BleLampManager(
        context = context,
        onConnectionChanged = { connected, connecting, msg ->
            if (activeTransport != "ble") return@BleLampManager
            if (!connected) appliedOnBleConnect = false
            liveState.put("connected", connected)
            liveState.put("connecting", connecting)
            liveState.put("statusMsg", msg)
            emit("connection", JSONObject().apply {
                put("connected", connected)
                put("connecting", connecting)
                put("msg", msg)
            })
        },
        onStateReceived = { st ->
            if (activeTransport != "ble") return@BleLampManager
            liveState.put("powerAll", st.power)
            if (!appliedOnBleConnect) {
                appliedOnBleConnect = true
                if (settingsObj.optBoolean("restore_on_connect", true) && prefs.contains("ui_settings")) {
                    emit("state", JSONObject().apply {
                        put("powerAll", st.power)
                        put("rgb", JSONObject.NULL)
                        put("mode", 0)
                    })
                    if (st.power) applySavedToBle()
                    return@BleLampManager
                }
            }
            val rgbArr = if (st.r != 0 || st.g != 0 || st.b != 0) {
                JSONArray(listOf(st.r, st.g, st.b)).also { liveState.put("rgb", it) }
            } else null
            if (st.mode in 1..32) {
                liveState.put("backMode", "effect")
                liveState.put("effectId", st.mode)
            }
            emit("state", JSONObject().apply {
                put("powerAll", st.power)
                put("rgb", rgbArr ?: JSONObject.NULL)
                put("mode", st.mode)
            })
        },
        onScanFinished = { items ->
            if (items.isNotEmpty()) {
                val arr = JSONArray()
                items.forEach {
                    arr.put(JSONObject().put("address", it.address).put("label", "${it.name} (${it.address}) [${it.rssi} dBm]"))
                }
                while (devicesList.length() > 0) devicesList.remove(0)
                for (i in 0 until arr.length()) devicesList.put(arr.getJSONObject(i))
            }
            var selected = settingsObj.optString("device_address", DEFAULT_ADDRESS)
            for (i in 0 until items.size) {
                if (items[i].name.contains("istar", ignoreCase = true)) {
                    selected = items[i].address
                    break
                }
            }
            emit("devices", JSONObject().put("list", devicesList).put("selected", selected))
        },
    )

    private val micSync = MicAudioSync(
        context = context,
        onColor = { r, g, b, brPct, level ->
            if (activeTransport != "ble") return@MicAudioSync
            bleManager.setColor(r, g, b, brPct)
            liveState.put("rgb", JSONArray(listOf(r, g, b)))
            emit("liveColor", JSONObject().apply {
                put("rgb", JSONArray(listOf(r, g, b)))
                put("level", level)
            })
        },
        onError = { err ->
            liveState.put("musicRunning", false)
            emit("liveStopped", JSONObject().put("kind", "music").put("err", err))
        },
    )

    init {
        bleManager.setSmoothness(settingsObj.optInt("smoothness", 35))
        clockExecutor.scheduleAtFixedRate({ clockTick() }, 1, 1, TimeUnit.SECONDS)
    }

    private fun loadSavedSettings(): JSONObject {
        val raw = prefs.getString("ui_settings", null) ?: return JSONObject()
        return try {
            JSONObject(raw)
        } catch (_: Exception) {
            JSONObject()
        }
    }

    private fun emit(kind: String, payload: JSONObject) {
        onUiEvent(kind, payload.toString())
    }

    private fun emitTransportMeta() {
        emit("androidMeta", JSONObject().apply {
            put("connMode", connMode)
            put("activeTransport", activeTransport)
            put("pcHost", pcHost)
        })
    }

    fun getInitJson(): String {
        val out = JSONObject()
        out.put("settings", settingsObj)
        out.put("devices", devicesList)
        out.put("monitors", JSONArray().put(JSONObject().put("index", 1).put("label", "Экран ПК")))
        out.put("autostart", false)
        out.put("liveState", liveState)
        out.put("android", JSONObject().apply {
            put("connMode", connMode)
            put("activeTransport", activeTransport)
            put("pcHost", pcHost)
        })
        return out.toString()
    }

    fun onUiReady() {
        uiInitialized = true
        emitTransportMeta()
        startConnectionFlow()
    }

    fun onAppResume() {
        appPaused = false
        mainHandler.removeCallbacks(bgReleaseRunnable)
        if (!uiInitialized) return
        if (bleReleasedOnBackground || (activeTransport == "ble" && !bleManager.isConnected) || (connMode == "auto" && activeTransport == "wifi" && !wifiConnected)) {
            bleReleasedOnBackground = false
            startConnectionFlow()
        } else if (activeTransport == "wifi" && !wifiPolling) {
            startWifiPollLoop()
        }
    }

    fun onAppPause() {
        appPaused = true
    }

    fun onAppStop() {
        appPaused = true
        mainHandler.removeCallbacks(bgReleaseRunnable)
        if (activeTransport == "ble" && bleManager.isConnected && !micSync.isRunning) {
            mainHandler.postDelayed(bgReleaseRunnable, 3000L)
        }
    }

    fun shutdown() {
        wifiPolling = false
        micSync.stop()
        bleManager.shutdown()
        clockExecutor.shutdownNow()
        netExecutor.shutdownNow()
    }

    fun setConnMode(mode: String) {
        val clean = when (mode) {
            "wifi", "ble", "auto" -> mode
            else -> "auto"
        }
        connMode = clean
        prefs.edit().putString("conn_mode", clean).apply()
        emitTransportMeta()
        startConnectionFlow()
    }

    fun setPcHost(hostInput: String) {
        val norm = normalizeHost(hostInput)
        pcHost = norm
        prefs.edit().putString("pc_host", norm).apply()
        emitTransportMeta()
        if (connMode == "ble") {
            setConnMode("wifi")
        } else {
            startConnectionFlow()
        }
    }

    fun discoverPc() {
        emit("connection", JSONObject().apply {
            put("connected", false)
            put("connecting", true)
            put("msg", "Поиск Sun Home PC в Wi-Fi...")
        })
        netExecutor.execute {
            val found = probeOrDiscoverPc(allowSaved = false)
            if (found != null) {
                pcHost = found
                prefs.edit().putString("pc_host", found).apply()
                activeTransport = "wifi"
                if (connMode == "ble") {
                    connMode = "wifi"
                    prefs.edit().putString("conn_mode", "wifi").apply()
                }
                bleManager.disconnect(silent = true)
                emitTransportMeta()
                fetchWifiInitAndPoll(found)
            } else {
                emit("connection", JSONObject().apply {
                    put("connected", activeTransport == "ble" && bleManager.isConnected)
                    put("connecting", false)
                    put("msg", "ПК не найден (проверьте Wi-Fi / порт 47865)")
                })
                emit("toast", JSONObject().put("msg", "Sun Home PC не найден в сети. Убедитесь, что программа запущена на ПК."))
            }
        }
    }

    private fun startConnectionFlow() {
        when (connMode) {
            "wifi" -> {
                micSync.stop()
                bleManager.disconnect(silent = true)
                activeTransport = "wifi"
                emitTransportMeta()
                emit("connection", JSONObject().apply {
                    put("connected", false)
                    put("connecting", true)
                    put("msg", if (pcHost.isNotBlank()) "Wi-Fi: подключение к $pcHost..." else "Поиск ПК в Wi-Fi...")
                })
                netExecutor.execute {
                    val host = probeOrDiscoverPc(allowSaved = true)
                    if (host != null) {
                        pcHost = host
                        prefs.edit().putString("pc_host", host).apply()
                        emitTransportMeta()
                        fetchWifiInitAndPoll(host)
                    } else {
                        wifiConnected = false
                        emit("connection", JSONObject().apply {
                            put("connected", false)
                            put("connecting", false)
                            put("msg", "ПК не в сети (Wi-Fi)")
                        })
                    }
                }
            }

            "ble" -> {
                wifiPolling = false
                wifiConnected = false
                activeTransport = "ble"
                emitTransportMeta()
                connectBleTarget()
            }

            else -> {
                // AUTO: try Wi-Fi PC first so PC+phone share control seamlessly; fallback to direct BLE
                emit("connection", JSONObject().apply {
                    put("connected", false)
                    put("connecting", true)
                    put("msg", "Автопоиск (ПК Wi-Fi / Bluetooth)...")
                })
                netExecutor.execute {
                    val host = probeOrDiscoverPc(allowSaved = true)
                    if (host != null) {
                        pcHost = host
                        prefs.edit().putString("pc_host", host).apply()
                        activeTransport = "wifi"
                        bleManager.disconnect(silent = true)
                        emitTransportMeta()
                        fetchWifiInitAndPoll(host)
                    } else {
                        activeTransport = "ble"
                        emitTransportMeta()
                        connectBleTarget()
                    }
                }
            }
        }
    }

    private fun connectBleTarget() {
        val addr = settingsObj.optString("device_address", DEFAULT_ADDRESS).ifBlank { DEFAULT_ADDRESS }
        onNeedPermissions("ble") {
            if (activeTransport == "ble") {
                bleManager.connect(addr)
            }
        }
    }

    private fun normalizeHost(raw: String): String {
        val clean = raw.trim()
            .removePrefix("http://")
            .removePrefix("https://")
            .substringBefore("/")
        if (clean.isBlank()) return ""
        return if (":" in clean) clean else "$clean:$DEFAULT_PORT"
    }

    private fun probeOrDiscoverPc(allowSaved: Boolean): String? {
        if (allowSaved && pcHost.isNotBlank()) {
            if (isPcAlive(pcHost, 550)) return pcHost
        }
        // UDP broadcast discovery on port 47866
        val candidates = linkedSetOf<String>()
        try {
            DatagramSocket().use { sock ->
                sock.broadcast = true
                sock.soTimeout = 700
                val probe = "SUNHOME_DISCOVER".toByteArray(Charsets.UTF_8)
                val targets = linkedSetOf(InetAddress.getByName("255.255.255.255"))
                try {
                    val ifaces = NetworkInterface.getNetworkInterfaces()
                    while (ifaces.hasMoreElements()) {
                        val iface = ifaces.nextElement()
                        if (!iface.isUp || iface.isLoopback) continue
                        for (ia in iface.interfaceAddresses) {
                            ia.broadcast?.let { targets.add(it) }
                        }
                    }
                } catch (_: Exception) {
                }
                for (t in targets) {
                    try {
                        sock.send(DatagramPacket(probe, probe.size, t, DISCOVERY_PORT))
                    } catch (_: Exception) {
                    }
                }
                val buf = ByteArray(1024)
                val deadline = System.currentTimeMillis() + 750
                while (System.currentTimeMillis() < deadline) {
                    try {
                        val resp = DatagramPacket(buf, buf.size)
                        sock.receive(resp)
                        val json = JSONObject(String(resp.data, 0, resp.length, Charsets.UTF_8))
                        if (json.optString("app") == "SunHomePC") {
                            val port = json.optInt("port", DEFAULT_PORT)
                            resp.address?.hostAddress?.let { candidates.add("$it:$port") }
                            val ips = json.optJSONArray("ips")
                            if (ips != null) {
                                for (i in 0 until ips.length()) {
                                    candidates.add("${ips.getString(i)}:$port")
                                }
                            }
                        }
                    } catch (_: Exception) {
                        break
                    }
                }
            }
        } catch (_: Exception) {
        }

        for (c in candidates) {
            if (isPcAlive(c, 500)) return c
        }
        return null
    }

    private fun isPcAlive(host: String, timeoutMs: Int): Boolean {
        return try {
            val conn = URL("http://$host/api/poll?ver=0").openConnection() as HttpURLConnection
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.requestMethod = "GET"
            val ok = conn.responseCode == 200
            conn.disconnect()
            ok
        } catch (_: Exception) {
            false
        }
    }

    private fun fetchWifiInitAndPoll(host: String) {
        try {
            val txt = httpGet("http://$host/api/init", 2500)
            if (txt != null) {
                val init = JSONObject(txt)
                wifiVer = init.optInt("ver", 0)
                wifiConnected = true
                init.optJSONObject("settings")?.let { s ->
                    val keys = s.keys()
                    while (keys.hasNext()) {
                        val k = keys.next()
                        settingsObj.put(k, s.get(k))
                    }
                }
                init.optJSONObject("liveState")?.let { st ->
                    emit("stateSync", st)
                }
                init.optJSONArray("devices")?.let { devs ->
                    emit("devices", JSONObject().put("list", devs).put("selected", settingsObj.optString("device_address", DEFAULT_ADDRESS)))
                }
                init.optJSONArray("monitors")?.let { mons ->
                    emit("monitors", JSONObject().put("list", mons).put("selected", settingsObj.optInt("ambi_monitor", 1)))
                }
                startWifiPollLoop()
            }
        } catch (_: Exception) {
            wifiConnected = false
            emit("connection", JSONObject().apply {
                put("connected", false)
                put("connecting", false)
                put("msg", "Нет ответа от $host")
            })
        }
    }

    private fun startWifiPollLoop() {
        if (wifiPolling) return
        wifiPolling = true
        thread(name = "SunHomeWifiPoll", isDaemon = true) {
            var fails = 0
            while (wifiPolling && activeTransport == "wifi") {
                if (appPaused) {
                    Thread.sleep(350)
                    continue
                }
                val host = pcHost
                if (host.isBlank()) break
                val raw = httpGet("http://$host/api/poll?ver=$wifiVer", 1200)
                if (raw == null) {
                    fails++
                    if (fails >= 6) {
                        wifiConnected = false
                        emit("connection", JSONObject().apply {
                            put("connected", false)
                            put("connecting", false)
                            put("msg", "Потеряна связь с ПК ($host)")
                        })
                        if (connMode == "auto") {
                            wifiPolling = false
                            activeTransport = "ble"
                            emitTransportMeta()
                            connectBleTarget()
                            break
                        }
                    }
                    Thread.sleep(600)
                    continue
                }
                fails = 0
                try {
                    val data = JSONObject(raw)
                    val ver = data.optInt("ver", wifiVer)
                    if (ver != wifiVer) {
                        wifiVer = ver
                        val cid = data.optString("cid", "")
                        if (cid != clientId && data.has("state")) {
                            emit("stateSync", data.getJSONObject("state"))
                        }
                        if (data.has("devices")) {
                            emit("devices", JSONObject()
                                .put("list", data.getJSONArray("devices"))
                                .put("selected", settingsObj.optString("device_address", DEFAULT_ADDRESS)))
                        }
                    }
                } catch (_: Exception) {
                }
                Thread.sleep(190)
            }
            wifiPolling = false
        }
    }

    private fun httpGet(urlStr: String, timeoutMs: Int): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = URL(urlStr).openConnection() as HttpURLConnection
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.requestMethod = "GET"
            if (conn.responseCode != 200) return null
            BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun postWifiCmd(method: String, args: JSONArray) {
        val host = pcHost
        if (host.isBlank()) return
        netExecutor.execute {
            var conn: HttpURLConnection? = null
            try {
                conn = URL("http://$host/api/cmd").openConnection() as HttpURLConnection
                conn.connectTimeout = 1500
                conn.readTimeout = 1500
                conn.requestMethod = "POST"
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.doOutput = true
                val body = JSONObject().apply {
                    put("method", method)
                    put("args", args)
                    put("cid", clientId)
                }.toString()
                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body) }
                conn.responseCode
            } catch (_: Exception) {
            } finally {
                conn?.disconnect()
            }
        }
    }

    private fun applySavedToBle() {
        thread(name = "BleRestore", isDaemon = true) {
            if (!bleManager.isConnected) return@thread
            val frontOn = settingsObj.optBoolean("front_on", true)
            bleManager.setFrontPower(frontOn)
            if (frontOn) {
                Thread.sleep(70)
                bleManager.setFrontWhite(
                    settingsObj.optInt("front_ww", 128),
                    settingsObj.optInt("front_cw", 127),
                    settingsObj.optInt("front_brightness", 100),
                )
            }
            Thread.sleep(70)
            val backOn = settingsObj.optBoolean("back_on", true)
            bleManager.setBackPower(backOn)
            if (backOn) {
                Thread.sleep(70)
                if (settingsObj.optString("active_back_mode", "color") == "effect") {
                    bleManager.setEffect(
                        settingsObj.optInt("effect_id", 1),
                        settingsObj.optInt("effect_speed", 65),
                        settingsObj.optInt("rgb_brightness", 100),
                    )
                } else {
                    val rgb = settingsObj.optJSONArray("rgb")
                    val r = rgb?.optInt(0, 0) ?: 0
                    val g = rgb?.optInt(1, 180) ?: 180
                    val b = rgb?.optInt(2, 255) ?: 255
                    bleManager.setColor(r, g, b, settingsObj.optInt("rgb_brightness", 100))
                }
            }
        }
    }

    private fun stopBleMusic() {
        if (micSync.isRunning) {
            micSync.stop()
            liveState.put("musicRunning", false)
            emit("liveStopped", JSONObject().put("kind", "music").put("err", JSONObject.NULL))
        }
    }

    fun dispatch(method: String, argsJson: String) {
        val args = try {
            JSONArray(argsJson)
        } catch (_: Exception) {
            JSONArray()
        }

        // Local Android navigation & transport controls
        when (method) {
            "set_conn_mode" -> {
                setConnMode(args.optString(0, "auto"))
                return
            }
            "set_pc_host" -> {
                setPcHost(args.optString(0, ""))
                return
            }
            "discover_pc" -> {
                discoverPc()
                return
            }
        }

        if (activeTransport == "wifi") {
            postWifiCmd(method, args)
            return
        }

        // Direct BLE mode execution
        when (method) {
            "scan_devices" -> {
                onNeedPermissions("ble") {
                    bleManager.scanDevices(4000L)
                }
            }
            "toggle_connect" -> {
                if (bleManager.isConnected) {
                    bleManager.disconnect()
                } else {
                    val addr = args.optString(0, DEFAULT_ADDRESS).ifBlank { DEFAULT_ADDRESS }
                    onNeedPermissions("ble") {
                        bleManager.connect(addr)
                    }
                }
            }
            "set_smoothness" -> {
                val valPct = args.optInt(0, 35).coerceIn(0, 100)
                bleManager.setSmoothness(valPct)
                liveState.put("smoothness", valPct)
            }
            "set_power" -> {
                val zone = args.optString(0, "all")
                val on = args.optBoolean(1, true)
                when (zone) {
                    "all" -> {
                        bleManager.setPower(on)
                        liveState.put("powerAll", on)
                    }
                    "front" -> {
                        bleManager.setFrontPower(on)
                        liveState.put("powerFront", on)
                    }
                    "back" -> {
                        bleManager.setBackPower(on)
                        liveState.put("powerBack", on)
                    }
                }
            }
            "set_front_white" -> {
                val ww = args.optInt(0, 128)
                val cw = args.optInt(1, 127)
                val br = args.optInt(2, 100)
                bleManager.setFrontWhite(ww, cw, br)
                liveState.put("powerFront", true)
                liveState.put("frontWW", ww)
                liveState.put("frontCW", cw)
                liveState.put("frontBr", br)
            }
            "set_rgb" -> {
                stopBleMusic()
                val r = args.optInt(0, 0)
                val g = args.optInt(1, 180)
                val b = args.optInt(2, 255)
                val br = args.optInt(3, 100)
                bleManager.setColor(r, g, b, br)
                liveState.put("powerBack", true)
                liveState.put("backMode", "color")
                liveState.put("rgb", JSONArray(listOf(r, g, b)))
                liveState.put("rgbBr", br)
            }
            "set_effect" -> {
                stopBleMusic()
                val effId = args.optInt(0, 1)
                val sp = args.optInt(1, 65)
                val br = args.optInt(2, 100)
                bleManager.setEffect(effId, sp, br)
                liveState.put("powerBack", true)
                liveState.put("backMode", "effect")
                liveState.put("effectId", effId)
                liveState.put("effectSpeed", sp)
                liveState.put("rgbBr", br)
            }
            "start_picker" -> {
                onUiEvent("pickerDone", "null")
                emit("toast", JSONObject().put("msg", "Пипетка экрана доступна в режиме «Wi-Fi ПК»"))
            }
            "toggle_ambilight" -> {
                liveState.put("ambiRunning", false)
                emit("liveStopped", JSONObject().put("kind", "ambi").put("err", "Ambilight захватывает экран ПК — переключитесь на Wi-Fi ПК"))
            }
            "update_audio" -> {
                val mode = args.optString(1, "disco")
                val sens = args.optDouble(2, 1.5)
                val rgb = args.optJSONArray(3)
                micSync.mode = mode
                micSync.sensitivity = sens
                if (rgb != null && rgb.length() == 3) {
                    micSync.baseRgb = intArrayOf(rgb.optInt(0), rgb.optInt(1), rgb.optInt(2))
                }
            }
            "toggle_music" -> {
                val enabled = args.optBoolean(0, false)
                if (enabled) {
                    onNeedPermissions("mic") {
                        liveState.put("musicRunning", true)
                        micSync.start()
                    }
                } else {
                    liveState.put("musicRunning", false)
                    micSync.stop()
                }
            }
            "toggle_countdown" -> {
                if (countdownTargetMs != null) {
                    countdownTargetMs = null
                    liveState.put("countdownRunning", false)
                    liveState.put("countdownText", "--:--")
                    emit("countdown", JSONObject().put("running", false).put("text", "--:--"))
                } else {
                    countdownAction = args.optString(0, "off")
                    val mins = maxOf(1, args.optInt(1, 30))
                    countdownTargetMs = System.currentTimeMillis() + mins * 60_000L
                    val txt = String.format(Locale.US, "%02d:00", mins)
                    liveState.put("countdownRunning", true)
                    liveState.put("countdownText", txt)
                    emit("countdown", JSONObject().put("running", true).put("text", txt))
                }
            }
            "save_ui_settings" -> {
                val incoming = args.optJSONObject(0) ?: return
                val keys = incoming.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    settingsObj.put(k, incoming.get(k))
                }
                prefs.edit().putString("ui_settings", settingsObj.toString()).apply()
            }
        }
    }

    private fun clockTick() {
        if (activeTransport != "ble") return
        val target = countdownTargetMs
        if (target != null) {
            val secs = ((target - System.currentTimeMillis()) / 1000L).toInt()
            if (secs <= 0) {
                countdownTargetMs = null
                val on = countdownAction == "on"
                bleManager.setPower(on)
                liveState.put("powerAll", on)
                liveState.put("countdownRunning", false)
                liveState.put("countdownText", "00:00")
                emit("countdown", JSONObject().put("running", false).put("text", "00:00"))
                emit("state", JSONObject().put("powerAll", on).put("rgb", JSONObject.NULL).put("mode", 0))
            } else {
                val txt = String.format(Locale.US, "%02d:%02d", secs / 60, secs % 60)
                emit("countdown", JSONObject().put("running", true).put("text", txt))
            }
        }

        val hhmm = SimpleDateFormat("HH:mm", Locale.US).format(Date())
        if (hhmm != lastScheduleMinute) {
            lastScheduleMinute = hhmm
            if (settingsObj.optBoolean("sch_on_enabled", false) &&
                settingsObj.optString("sch_on_time", "") == hhmm
            ) {
                bleManager.setPower(true)
                liveState.put("powerAll", true)
                emit("state", JSONObject().put("powerAll", true).put("rgb", JSONObject.NULL).put("mode", 0))
            }
            if (settingsObj.optBoolean("sch_off_enabled", false) &&
                settingsObj.optString("sch_off_time", "") == hhmm
            ) {
                bleManager.setPower(false)
                liveState.put("powerAll", false)
                emit("state", JSONObject().put("powerAll", false).put("rgb", JSONObject.NULL).put("mode", 0))
            }
        }
    }
}
