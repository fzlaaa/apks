package com.example.otgprintdriver

import android.print.PrintAttributes
import android.print.PrinterCapabilitiesInfo
import android.print.PrinterId
import android.print.PrinterInfo
import android.printservice.PrintJob
import android.printservice.PrintService
import android.printservice.PrinterDiscoverySession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class CustomPrintService : PrintService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var store: PrintPreferencesStore

    override fun onCreate() {
        super.onCreate()
        store = PrintPreferencesStore(this)
    }

    override fun onCreatePrinterDiscoverySession(): PrinterDiscoverySession {
        return object : PrinterDiscoverySession() {
            override fun onStartPrinterDiscovery(priorityList: List<PrinterId>) {
                val profiles = store.getProfiles()
                val printerId = generatePrinterId("otg_windows_style_printer")
                val capBuilder = PrinterCapabilitiesInfo.Builder(printerId)

                profiles.forEachIndexed { index, profile ->
                    capBuilder.addMediaSize(profile.toMediaSize(), index == 0)
                }

                capBuilder
                    .addResolution(PrintAttributes.Resolution("RES_203", "203 DPI", 203, 203), true)
                    .setColorModes(PrintAttributes.COLOR_MODE_MONOCHROME, PrintAttributes.COLOR_MODE_MONOCHROME)
                    .setMinMargins(PrintAttributes.Margins.NO_MARGINS)

                val selectedKey = store.getSelectedDeviceKey()
                val connected = UsbPrinterEngine.resolveTargetDevice(this@CustomPrintService, selectedKey)
                val status = if (connected != null) PrinterInfo.STATUS_IDLE else PrinterInfo.STATUS_UNAVAILABLE
                val label = connected?.productName?.takeIf { it.isNotBlank() } ?: "OTG Print Driver"

                val info = PrinterInfo.Builder(printerId, label, status)
                    .setCapabilities(capBuilder.build())
                    .build()

                addPrinters(listOf(info))
            }

            override fun onStopPrinterDiscovery() = Unit
            override fun onValidatePrinters(printerIds: List<PrinterId>) = Unit
            override fun onStartPrinterStateTracking(printerId: PrinterId) = Unit
            override fun onStopPrinterStateTracking(printerId: PrinterId) = Unit
            override fun onDestroy() = Unit
        }
    }

    override fun onPrintJobQueued(printJob: PrintJob) {
        if (!printJob.isQueued) return
        printJob.start()

        val pfd = printJob.document.data
        if (pfd == null) {
            printJob.fail("Dokumen cetak kosong")
            return
        }

        val profiles = store.getProfiles()
        val chosenMedia = printJob.info.attributes.mediaSize
        val baseProfile = profiles.firstOrNull { it.id == chosenMedia?.id } ?: profiles.first()
        val selectedDeviceKey = store.getSelectedDeviceKey()

        serviceScope.launch {
            val result = UsbPrinterEngine.printPdfFile(
                context = this@CustomPrintService,
                pfd = pfd,
                profile = baseProfile,
                preferredDeviceKey = selectedDeviceKey
            )
            try {
                pfd.close()
            } catch (_: Exception) {
            }

            result.onSuccess {
                printJob.complete()
            }.onFailure { err ->
                printJob.fail(err.message ?: "Gagal mencetak melalui USB OTG")
            }
        }
    }

    override fun onRequestCancelPrintJob(printJob: PrintJob) {
        if (printJob.isQueued || printJob.isStarted) {
            printJob.cancel()
        }
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }
}
