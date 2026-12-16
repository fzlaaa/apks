package com.example.otgprintdriver

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfDocument
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color as ComposeColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

class MainActivity : ComponentActivity() {

    private lateinit var store: PrintPreferencesStore
    private var usbDevicesState = mutableStateOf<List<UsbDevice>>(emptyList())
    private var selectedDeviceState = mutableStateOf<UsbDevice?>(null)
    private var usbStatusText = mutableStateOf("Menunggu perangkat USB OTG...")

    private val actionUsbPermission by lazy { "$packageName.USB_PERMISSION" }

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    val dev = extractUsbDevice(intent)
                    refreshUsbDevices(focusDevice = dev)
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    refreshUsbDevices(focusDevice = null)
                }
                actionUsbPermission -> {
                    val dev = extractUsbDevice(intent) ?: return
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    refreshUsbDevices(focusDevice = if (granted) dev else null)
                    if (!granted) {
                        usbStatusText.value = "Izin USB ditolak untuk ${dev.productName ?: "perangkat"}."
                    }
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = PrintPreferencesStore(this)

        registerUsbReceiver()
        refreshUsbDevices(focusDevice = extractUsbDevice(intent))

        setContent {
            WindowsFullPrintApp(
                store = store,
                usbDevices = usbDevicesState.value,
                selectedDevice = selectedDeviceState.value,
                statusMessage = usbStatusText.value,
                onSelectDevice = { dev ->
                    store.setSelectedDeviceKey(UsbPrinterEngine.deviceKey(dev))
                    handleDeviceSelection(dev)
                },
                onRefreshUsb = { refreshUsbDevices(focusDevice = null) },
                onOpenSystemPrintSettings = {
                    runCatching {
                        startActivity(Intent(Settings.ACTION_PRINT_SETTINGS))
                    }
                }
            )
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        refreshUsbDevices(focusDevice = extractUsbDevice(intent))
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(usbReceiver)
        } catch (_: IllegalArgumentException) {
        }
        super.onDestroy()
    }

    private fun registerUsbReceiver() {
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
            addAction(actionUsbPermission)
        }
        ContextCompat.registerReceiver(this, usbReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    private fun refreshUsbDevices(focusDevice: UsbDevice?) {
        val list = UsbPrinterEngine.connectedDevices(this)
        usbDevicesState.value = list

        if (list.isEmpty()) {
            selectedDeviceState.value = null
            usbStatusText.value = "Belum ada perangkat USB OTG terhubung."
            return
        }

        val target = focusDevice
            ?: UsbPrinterEngine.resolveTargetDevice(this, store.getSelectedDeviceKey())
            ?: list.first()

        store.setSelectedDeviceKey(UsbPrinterEngine.deviceKey(target))
        handleDeviceSelection(target)
    }

    private fun handleDeviceSelection(device: UsbDevice) {
        val usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
        selectedDeviceState.value = device
        if (usbManager.hasPermission(device)) {
            usbStatusText.value = "Terhubung: ${device.productName ?: "USB Printer"} (VID:${device.vendorId}, PID:${device.productId})"
        } else {
            usbStatusText.value = "Meminta izin USB untuk ${device.productName ?: "perangkat"}..."
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_MUTABLE
            } else {
                0
            }
            val pi = PendingIntent.getBroadcast(
                this,
                0,
                Intent(actionUsbPermission).setPackage(packageName),
                flags
            )
            usbManager.requestPermission(device, pi)
        }
    }

    private fun extractUsbDevice(intent: Intent?): UsbDevice? {
        if (intent == null) return null
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }
}

@Composable
fun WindowsFullPrintApp(
    store: PrintPreferencesStore,
    usbDevices: List<UsbDevice>,
    selectedDevice: UsbDevice?,
    statusMessage: String,
    onSelectDevice: (UsbDevice) -> Unit,
    onRefreshUsb: () -> Unit,
    onOpenSystemPrintSettings: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var profiles by remember { mutableStateOf(store.getProfiles()) }
    var selectedId by remember { mutableStateOf(profiles.first().id) }
    val activeProfile = profiles.firstOrNull { it.id == selectedId } ?: profiles.first()

    var selectedTab by remember { mutableIntStateOf(0) }
    var nameInput by remember(activeProfile.id) { mutableStateOf(activeProfile.name) }
    var widthInput by remember(activeProfile.id) { mutableStateOf(activeProfile.widthMm.toString()) }
    var heightInput by remember(activeProfile.id) { mutableStateOf(activeProfile.heightMm.toString()) }
    var marginTopInput by remember(activeProfile.id) { mutableStateOf(activeProfile.marginTopMm.toString()) }
    var marginBottomInput by remember(activeProfile.id) { mutableStateOf(activeProfile.marginBottomMm.toString()) }
    var marginLeftInput by remember(activeProfile.id) { mutableStateOf(activeProfile.marginLeftMm.toString()) }
    var marginRightInput by remember(activeProfile.id) { mutableStateOf(activeProfile.marginRightMm.toString()) }
    var orientation by remember(activeProfile.id) { mutableStateOf(activeProfile.orientation) }
    var dpiInput by remember(activeProfile.id) { mutableStateOf(activeProfile.dpi.toString()) }
    var darknessSlider by remember(activeProfile.id) { mutableFloatStateOf(activeProfile.darkness.toFloat()) }
    var ditherMode by remember(activeProfile.id) { mutableStateOf(activeProfile.ditherMode) }
    var mirrorHorizontal by remember(activeProfile.id) { mutableStateOf(activeProfile.mirrorHorizontal) }
    var feedLinesInput by remember(activeProfile.id) { mutableStateOf(activeProfile.feedLines.toString()) }
    var autoCut by remember(activeProfile.id) { mutableStateOf(activeProfile.autoCut) }
    var fitMode by remember(activeProfile.id) { mutableStateOf(activeProfile.fitMode) }
    var protocol by remember(activeProfile.id) { mutableStateOf(activeProfile.protocol) }

    var profileToDelete by remember { mutableStateOf<PrintPaperProfile?>(null) }
    var actionFeedback by remember { mutableStateOf("Siap digunakan.") }
    var isPrinting by remember { mutableStateOf(false) }

    fun parseValidProfileOrNull(targetId: String): Pair<PrintPaperProfile?, String?> {
        fun parseMm(raw: String): Float? = raw.trim().replace(',', '.').toFloatOrNull()

        val w = parseMm(widthInput)
        val h = parseMm(heightInput)
        val mTop = parseMm(marginTopInput)
        val mBottom = parseMm(marginBottomInput)
        val mLeft = parseMm(marginLeftInput)
        val mRight = parseMm(marginRightInput)
        val dpi = dpiInput.trim().toIntOrNull()
        val feed = feedLinesInput.trim().toIntOrNull()

        if (w == null || w !in 20f..300f) return null to "Lebar kertas harus 20–300 mm."
        if (h == null || h !in 20f..1000f) return null to "Tinggi kertas harus 20–1000 mm."
        if (listOf(mTop, mBottom, mLeft, mRight).any { it == null || it !in 0f..50f }) {
            return null to "Margin harus berupa angka 0–50 mm."
        }
        if (dpi == null || dpi !in 100..600) return null to "DPI harus berupa angka 100–600."
        if (feed == null || feed !in 0..20) return null to "Feed lines harus berupa angka 0–20."

        val cleanName = nameInput.trim().ifBlank { "Custom ${w}x${h}mm" }
        return PrintPaperProfile(
            id = targetId,
            name = cleanName,
            widthMm = w,
            heightMm = h,
            marginTopMm = mTop!!,
            marginBottomMm = mBottom!!,
            marginLeftMm = mLeft!!,
            marginRightMm = mRight!!,
            orientation = orientation,
            dpi = dpi,
            darkness = darknessSlider.toInt().coerceIn(0, 255),
            ditherMode = ditherMode,
            mirrorHorizontal = mirrorHorizontal,
            autoCut = autoCut,
            feedLines = feed,
            fitMode = fitMode,
            protocol = protocol
        ) to null
    }

    fun deleteProfile(target: PrintPaperProfile) {
        if (profiles.size <= 1) {
            actionFeedback = "Minimal harus ada 1 profil ukuran kertas."
            return
        }
        val remaining = profiles.filterNot { it.id == target.id }
        store.saveProfiles(remaining)
        profiles = remaining
        if (selectedId == target.id) {
            selectedId = remaining.first().id
        }
        actionFeedback = "Profil '${target.name}' dihapus."
    }

    if (profileToDelete != null) {
        val target = profileToDelete!!
        AlertDialog(
            onDismissRequest = { profileToDelete = null },
            title = { Text("Hapus Profil Kertas?") },
            text = { Text("Hapus profil '${target.name}' (${target.widthMm}x${target.heightMm} mm)?") },
            confirmButton = {
                Button(onClick = {
                    deleteProfile(target)
                    profileToDelete = null
                }) { Text("Hapus") }
            },
            dismissButton = {
                OutlinedButton(onClick = { profileToDelete = null }) { Text("Batal") }
            }
        )
    }

    MaterialTheme(
        colorScheme = lightColorScheme(
            primary = ComposeColor(0xFF005FB8),
            surface = ComposeColor(0xFFF3F3F3),
            background = ComposeColor(0xFFE9ECEF)
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background)
                .padding(10.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(6.dp),
                tonalElevation = 2.dp,
                color = ComposeColor.White,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(10.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Printing Preferences",
                                fontSize = 17.sp,
                                fontWeight = FontWeight.Bold,
                                color = ComposeColor(0xFF1A1A1A)
                            )
                            Text(
                                text = statusMessage,
                                fontSize = 12.sp,
                                color = if (selectedDevice != null) ComposeColor(0xFF0F766E) else ComposeColor(0xFFB45309)
                            )
                        }
                        OutlinedButton(onClick = onRefreshUsb) {
                            Text("Scan OTG", fontSize = 12.sp)
                        }
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Profil: ${activeProfile.name} (${activeProfile.effectiveWidthMm()}x${activeProfile.effectiveHeightMm()} mm • ${activeProfile.orientation.name} • ${activeProfile.protocol.name})",
                        fontSize = 11.sp,
                        color = ComposeColor(0xFF374151)
                    )
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            val tabs = listOf("Layout", "Quality", "Profiles", "USB OTG")
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(ComposeColor(0xFFDDE2E7), RoundedCornerShape(6.dp))
                    .padding(3.dp)
            ) {
                tabs.forEachIndexed { idx, title ->
                    val active = selectedTab == idx
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .weight(1f)
                            .background(
                                if (active) ComposeColor.White else ComposeColor.Transparent,
                                RoundedCornerShape(4.dp)
                            )
                            .clickable { selectedTab = idx }
                            .padding(vertical = 7.dp)
                    ) {
                        Text(
                            text = title,
                            fontSize = 12.sp,
                            fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (active) ComposeColor(0xFF005FB8) else ComposeColor(0xFF374151)
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            Surface(
                shape = RoundedCornerShape(6.dp),
                color = ComposeColor.White,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                when (selectedTab) {
                    0 -> {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            item {
                                Text("Ukuran Kertas, Orientasi & Margin", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                                OutlinedTextField(
                                    value = nameInput,
                                    onValueChange = { nameInput = it },
                                    label = { Text("Nama Profil") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                            item {
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedTextField(
                                        value = widthInput,
                                        onValueChange = { widthInput = it },
                                        label = { Text("Lebar (mm)") },
                                        singleLine = true,
                                        modifier = Modifier.weight(1f)
                                    )
                                    OutlinedTextField(
                                        value = heightInput,
                                        onValueChange = { heightInput = it },
                                        label = { Text("Tinggi (mm)") },
                                        singleLine = true,
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                            }
                            item {
                                Text("Orientation", fontWeight = FontWeight.Medium, fontSize = 12.sp)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    PaperOrientation.entries.forEach { ori ->
                                        FilterChip(
                                            selected = orientation == ori,
                                            onClick = { orientation = ori },
                                            label = { Text(ori.name) }
                                        )
                                    }
                                }
                            }
                            item {
                                Text("Margins (mm)", fontWeight = FontWeight.Medium, fontSize = 12.sp)
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    OutlinedTextField(
                                        value = marginLeftInput,
                                        onValueChange = { marginLeftInput = it },
                                        label = { Text("Left") },
                                        singleLine = true,
                                        modifier = Modifier.weight(1f)
                                    )
                                    OutlinedTextField(
                                        value = marginTopInput,
                                        onValueChange = { marginTopInput = it },
                                        label = { Text("Top") },
                                        singleLine = true,
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                                Spacer(modifier = Modifier.height(6.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    OutlinedTextField(
                                        value = marginRightInput,
                                        onValueChange = { marginRightInput = it },
                                        label = { Text("Right") },
                                        singleLine = true,
                                        modifier = Modifier.weight(1f)
                                    )
                                    OutlinedTextField(
                                        value = marginBottomInput,
                                        onValueChange = { marginBottomInput = it },
                                        label = { Text("Bottom") },
                                        singleLine = true,
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                            }
                            item {
                                Text("Scaling Mode", fontWeight = FontWeight.Medium, fontSize = 12.sp)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    FitMode.entries.forEach { mode ->
                                        FilterChip(
                                            selected = fitMode == mode,
                                            onClick = { fitMode = mode },
                                            label = { Text(mode.name) }
                                        )
                                    }
                                }
                            }
                        }
                    }

                    1 -> {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            item {
                                Text("Driver Protocol & Image Quality", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    PrinterProtocol.entries.forEach { proto ->
                                        FilterChip(
                                            selected = protocol == proto,
                                            onClick = { protocol = proto },
                                            label = { Text(proto.name) }
                                        )
                                    }
                                }
                            }
                            item {
                                Text("Dithering Mode", fontWeight = FontWeight.Medium, fontSize = 12.sp)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    DitherMode.entries.forEach { dm ->
                                        FilterChip(
                                            selected = ditherMode == dm,
                                            onClick = { ditherMode = dm },
                                            label = { Text(dm.name) }
                                        )
                                    }
                                }
                            }
                            item {
                                OutlinedTextField(
                                    value = dpiInput,
                                    onValueChange = { dpiInput = it },
                                    label = { Text("DPI (100–600)") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                                Text("Darkness / Density: ${darknessSlider.toInt()}", fontSize = 12.sp)
                                Slider(
                                    value = darknessSlider,
                                    onValueChange = { darknessSlider = it },
                                    valueRange = 40f..220f
                                )
                                OutlinedTextField(
                                    value = feedLinesInput,
                                    onValueChange = { feedLinesInput = it },
                                    label = { Text("Feed Lines (0–20)") },
                                    singleLine = true,
                                    modifier = Modifier.fillMaxWidth()
                                )
                            }
                            item {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text("Mirror Horizontal", fontSize = 13.sp)
                                    Switch(checked = mirrorHorizontal, onCheckedChange = { mirrorHorizontal = it })
                                }
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text("Auto Cut setelah cetak", fontSize = 13.sp)
                                    Switch(checked = autoCut, onCheckedChange = { autoCut = it })
                                }
                            }
                        }
                    }

                    2 -> {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Profil Kertas Tersimpan", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                                Button(onClick = {
                                    val newId = "custom_${UUID.randomUUID().toString().take(8)}"
                                    val (created, err) = parseValidProfileOrNull(newId)
                                    if (created == null) {
                                        actionFeedback = err ?: "Input profil tidak valid."
                                        return@Button
                                    }
                                    store.addOrUpdateProfile(created)
                                    profiles = store.getProfiles()
                                    selectedId = created.id
                                    actionFeedback = "Profil baru '${created.name}' ditambahkan."
                                }) {
                                    Text("+ Baru", fontSize = 12.sp)
                                }
                            }

                            LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                items(profiles, key = { it.id }) { item ->
                                    val isSelected = item.id == selectedId
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .border(
                                                width = 1.dp,
                                                color = if (isSelected) ComposeColor(0xFF005FB8) else ComposeColor(0xFFE5E7EB),
                                                shape = RoundedCornerShape(4.dp)
                                            )
                                            .background(if (isSelected) ComposeColor(0xFFEBF4FF) else ComposeColor.White)
                                            .clickable { selectedId = item.id }
                                            .padding(8.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column(modifier = Modifier.weight(1f)) {
                                            Text(item.name, fontWeight = FontWeight.SemiBold, fontSize = 13.sp)
                                            Text(
                                                "${item.widthMm}x${item.heightMm}mm • ${item.orientation.name} • ${item.protocol.name}",
                                                fontSize = 11.sp,
                                                color = ComposeColor(0xFF4B5563)
                                            )
                                        }
                                        Row {
                                            TextButton(onClick = {
                                                selectedId = item.id
                                                selectedTab = 0
                                                actionFeedback = "Mengedit '${item.name}'. Ubah lalu tekan Apply."
                                            }) {
                                                Text("Edit", fontSize = 12.sp)
                                            }
                                            TextButton(
                                                enabled = profiles.size > 1,
                                                onClick = { profileToDelete = item }
                                            ) {
                                                Text("Hapus", fontSize = 12.sp, color = ComposeColor(0xFFB91C1C))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    else -> {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text("Perangkat USB OTG Terdeteksi", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                            if (usbDevices.isEmpty()) {
                                Text(
                                    "Tidak ada perangkat USB terhubung. Colokkan printer menggunakan kabel OTG.",
                                    fontSize = 12.sp,
                                    color = ComposeColor(0xFF6B7280)
                                )
                            } else {
                                LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    items(usbDevices, key = { UsbPrinterEngine.deviceKey(it) }) { dev ->
                                        val isCurrent = selectedDevice?.let {
                                            UsbPrinterEngine.deviceKey(it) == UsbPrinterEngine.deviceKey(dev)
                                        } == true
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .border(
                                                    width = 1.dp,
                                                    color = if (isCurrent) ComposeColor(0xFF005FB8) else ComposeColor(0xFFE5E7EB),
                                                    shape = RoundedCornerShape(4.dp)
                                                )
                                                .background(if (isCurrent) ComposeColor(0xFFEBF4FF) else ComposeColor.White)
                                                .clickable { onSelectDevice(dev) }
                                                .padding(10.dp),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Column(modifier = Modifier.weight(1f)) {
                                                Text(
                                                    dev.productName?.takeIf { it.isNotBlank() } ?: "USB Device #${dev.deviceId}",
                                                    fontWeight = FontWeight.SemiBold,
                                                    fontSize = 13.sp
                                                )
                                                Text(
                                                    "VID:${dev.vendorId} • PID:${dev.productId} • ${dev.deviceName}",
                                                    fontSize = 11.sp,
                                                    color = ComposeColor(0xFF4B5563)
                                                )
                                            }
                                            if (isCurrent) {
                                                Text("DIPILIH", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = ComposeColor(0xFF005FB8))
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = actionFeedback,
                fontSize = 12.sp,
                color = ComposeColor(0xFF1F2937),
                modifier = Modifier.padding(horizontal = 4.dp)
            )
            Spacer(modifier = Modifier.height(6.dp))

            Row(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                OutlinedButton(
                    enabled = !isPrinting,
                    onClick = {
                        val (updated, err) = parseValidProfileOrNull(activeProfile.id)
                        if (updated == null) {
                            actionFeedback = err ?: "Input profil tidak valid."
                            return@OutlinedButton
                        }
                        store.addOrUpdateProfile(updated)
                        profiles = store.getProfiles()
                        actionFeedback = "Pengaturan '${updated.name}' disimpan."
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Apply", fontSize = 12.sp)
                }

                Button(
                    enabled = !isPrinting,
                    onClick = {
                        val (updated, err) = parseValidProfileOrNull(activeProfile.id)
                        if (updated == null) {
                            actionFeedback = err ?: "Input profil tidak valid."
                            return@Button
                        }
                        store.addOrUpdateProfile(updated)
                        profiles = store.getProfiles()
                        isPrinting = true
                        actionFeedback = "Mengirim Test Print via USB OTG..."
                        scope.launch {
                            val selectedKey = selectedDevice?.let { UsbPrinterEngine.deviceKey(it) }
                            val testResult = sendTestPrintOverOtg(context, updated, selectedKey)
                            isPrinting = false
                            actionFeedback = testResult.fold(
                                onSuccess = { "Test Print berhasil dikirim ke printer OTG." },
                                onFailure = { "Gagal: ${it.message}" }
                            )
                        }
                    },
                    modifier = Modifier.weight(1f)
                ) {
                    Text(if (isPrinting) "Printing..." else "Test Print", fontSize = 12.sp)
                }

                OutlinedButton(
                    onClick = onOpenSystemPrintSettings,
                    modifier = Modifier.weight(1f)
                ) {
                    Text("Print Service", fontSize = 12.sp)
                }
            }
        }
    }
}

private suspend fun sendTestPrintOverOtg(
    context: Context,
    profile: PrintPaperProfile,
    preferredDeviceKey: String?
): Result<Unit> = withContext(Dispatchers.IO) {
    val cachePdf = File(context.cacheDir, "otg_test_print.pdf")
    val pdfDoc = PdfDocument()
    val pageW = ((profile.effectiveWidthMm() / 25.4f) * 72f).toInt().coerceAtLeast(140)
    val pageH = ((profile.effectiveHeightMm() / 25.4f) * 72f).toInt().coerceAtLeast(140)
    val pageInfo = PdfDocument.PageInfo.Builder(pageW, pageH, 1).create()
    val page = pdfDoc.startPage(pageInfo)

    val paint = Paint().apply {
        color = Color.BLACK
        textSize = 11f
        isAntiAlias = true
    }
    page.canvas.drawText("OTG PRINT TEST", 12f, 22f, paint)
    page.canvas.drawText("Profile: ${profile.name}", 12f, 38f, paint)
    page.canvas.drawText("Size: ${profile.effectiveWidthMm()}x${profile.effectiveHeightMm()} mm", 12f, 54f, paint)
    page.canvas.drawText("Mode: ${profile.protocol.name} (${profile.orientation.name})", 12f, 70f, paint)
    pdfDoc.finishPage(page)

    FileOutputStream(cachePdf).use { fos ->
        pdfDoc.writeTo(fos)
    }
    pdfDoc.close()

    val pfd = ParcelFileDescriptor.open(cachePdf, ParcelFileDescriptor.MODE_READ_ONLY)
    return@withContext try {
        UsbPrinterEngine.printPdfFile(context, pfd, profile, preferredDeviceKey)
    } finally {
        try {
            pfd.close()
        } catch (_: Exception) {
        }
    }
}
