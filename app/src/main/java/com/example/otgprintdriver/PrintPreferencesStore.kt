package com.example.otgprintdriver

import android.content.Context
import android.print.PrintAttributes
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.roundToInt

enum class PrinterProtocol {
    ESC_POS,
    TSPL,
    CPCL,
    RAW
}

enum class FitMode {
    FIT,
    FILL,
    ACTUAL
}

enum class PaperOrientation {
    PORTRAIT,
    LANDSCAPE
}

enum class DitherMode {
    THRESHOLD,
    FLOYD_STEINBERG
}

data class PrintPaperProfile(
    val id: String,
    val name: String,
    val widthMm: Float,
    val heightMm: Float,
    val marginTopMm: Float = 2f,
    val marginBottomMm: Float = 2f,
    val marginLeftMm: Float = 2f,
    val marginRightMm: Float = 2f,
    val orientation: PaperOrientation = PaperOrientation.PORTRAIT,
    val dpi: Int = 203,
    val darkness: Int = 128,
    val ditherMode: DitherMode = DitherMode.FLOYD_STEINBERG,
    val mirrorHorizontal: Boolean = false,
    val autoCut: Boolean = true,
    val feedLines: Int = 3,
    val fitMode: FitMode = FitMode.FIT,
    val protocol: PrinterProtocol = PrinterProtocol.ESC_POS
) {
    fun effectiveWidthMm(): Float =
        if (orientation == PaperOrientation.LANDSCAPE) heightMm else widthMm

    fun effectiveHeightMm(): Float =
        if (orientation == PaperOrientation.LANDSCAPE) widthMm else heightMm

    fun toMediaSize(): PrintAttributes.MediaSize {
        val wMm = effectiveWidthMm()
        val hMm = effectiveHeightMm()
        val widthMils = (wMm * 39.3701f).roundToInt().coerceAtLeast(100)
        val heightMils = (hMm * 39.3701f).roundToInt().coerceAtLeast(100)
        val orientLabel = if (orientation == PaperOrientation.LANDSCAPE) "Landscape" else "Portrait"
        return PrintAttributes.MediaSize(
            id,
            "$name (${wMm}x${hMm}mm • $orientLabel)",
            widthMils,
            heightMils
        )
    }

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("name", name)
        put("widthMm", widthMm)
        put("heightMm", heightMm)
        put("marginTopMm", marginTopMm)
        put("marginBottomMm", marginBottomMm)
        put("marginLeftMm", marginLeftMm)
        put("marginRightMm", marginRightMm)
        put("orientation", orientation.name)
        put("dpi", dpi)
        put("darkness", darkness)
        put("ditherMode", ditherMode.name)
        put("mirrorHorizontal", mirrorHorizontal)
        put("autoCut", autoCut)
        put("feedLines", feedLines)
        put("fitMode", fitMode.name)
        put("protocol", protocol.name)
    }

    companion object {
        fun fromJson(json: JSONObject): PrintPaperProfile {
            return PrintPaperProfile(
                id = json.optString("id", "custom_default"),
                name = json.optString("name", "Custom Paper"),
                widthMm = json.optDouble("widthMm", 80.0).toFloat().coerceIn(20f, 300f),
                heightMm = json.optDouble("heightMm", 200.0).toFloat().coerceIn(20f, 1000f),
                marginTopMm = json.optDouble("marginTopMm", 2.0).toFloat().coerceIn(0f, 50f),
                marginBottomMm = json.optDouble("marginBottomMm", 2.0).toFloat().coerceIn(0f, 50f),
                marginLeftMm = json.optDouble("marginLeftMm", 2.0).toFloat().coerceIn(0f, 50f),
                marginRightMm = json.optDouble("marginRightMm", 2.0).toFloat().coerceIn(0f, 50f),
                orientation = runCatching {
                    PaperOrientation.valueOf(json.optString("orientation"))
                }.getOrDefault(PaperOrientation.PORTRAIT),
                dpi = json.optInt("dpi", 203).coerceIn(100, 600),
                darkness = json.optInt("darkness", 128).coerceIn(0, 255),
                ditherMode = runCatching {
                    DitherMode.valueOf(json.optString("ditherMode"))
                }.getOrDefault(DitherMode.FLOYD_STEINBERG),
                mirrorHorizontal = json.optBoolean("mirrorHorizontal", false),
                autoCut = json.optBoolean("autoCut", true),
                feedLines = json.optInt("feedLines", 3).coerceIn(0, 20),
                fitMode = runCatching {
                    FitMode.valueOf(json.optString("fitMode"))
                }.getOrDefault(FitMode.FIT),
                protocol = runCatching {
                    PrinterProtocol.valueOf(json.optString("protocol"))
                }.getOrDefault(PrinterProtocol.ESC_POS)
            )
        }
    }
}

class PrintPreferencesStore(context: Context) {
    private val prefs = context.getSharedPreferences("otg_print_profiles", Context.MODE_PRIVATE)

    fun getProfiles(): List<PrintPaperProfile> {
        val raw = prefs.getString("profiles_json", null)
        if (raw.isNullOrBlank()) {
            return defaultProfiles()
        }
        return runCatching {
            val arr = JSONArray(raw)
            val list = mutableListOf<PrintPaperProfile>()
            for (i in 0 until arr.length()) {
                list.add(PrintPaperProfile.fromJson(arr.getJSONObject(i)))
            }
            if (list.isEmpty()) defaultProfiles() else list
        }.getOrDefault(defaultProfiles())
    }

    fun saveProfiles(profiles: List<PrintPaperProfile>) {
        val arr = JSONArray()
        profiles.forEach { arr.put(it.toJson()) }
        prefs.edit().putString("profiles_json", arr.toString()).apply()
    }

    fun addOrUpdateProfile(profile: PrintPaperProfile) {
        val current = getProfiles().toMutableList()
        val index = current.indexOfFirst { it.id == profile.id }
        if (index >= 0) current[index] = profile else current.add(profile)
        saveProfiles(current)
    }

    fun setSelectedDeviceKey(deviceKey: String?) {
        prefs.edit().putString("selected_usb_device_key", deviceKey).apply()
    }

    fun getSelectedDeviceKey(): String? = prefs.getString("selected_usb_device_key", null)

    private fun defaultProfiles(): List<PrintPaperProfile> = listOf(
        PrintPaperProfile(
            id = "paper_58mm",
            name = "Thermal 58mm",
            widthMm = 58f,
            heightMm = 200f,
            marginTopMm = 1f,
            marginBottomMm = 1f,
            marginLeftMm = 1f,
            marginRightMm = 1f,
            protocol = PrinterProtocol.ESC_POS
        ),
        PrintPaperProfile(
            id = "paper_80mm",
            name = "Thermal 80mm",
            widthMm = 80f,
            heightMm = 250f,
            marginTopMm = 2f,
            marginBottomMm = 2f,
            marginLeftMm = 2f,
            marginRightMm = 2f,
            protocol = PrinterProtocol.ESC_POS
        ),
        PrintPaperProfile(
            id = "paper_label_100x150",
            name = "Label 100x150mm",
            widthMm = 100f,
            heightMm = 150f,
            marginTopMm = 2f,
            marginBottomMm = 2f,
            marginLeftMm = 2f,
            marginRightMm = 2f,
            protocol = PrinterProtocol.TSPL
        )
    )
}
