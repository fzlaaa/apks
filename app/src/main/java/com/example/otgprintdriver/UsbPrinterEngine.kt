package com.example.otgprintdriver

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.pdf.PdfRenderer
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.ParcelFileDescriptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

object UsbPrinterEngine {

    fun deviceKey(device: UsbDevice): String =
        "${device.deviceId}:${device.vendorId}:${device.productId}:${device.serialNumber ?: "no_serial"}"

    fun connectedDevices(context: Context): List<UsbDevice> {
        val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
        return usbManager.deviceList.values.sortedBy { it.deviceName }
    }

    fun resolveTargetDevice(context: Context, preferredKey: String? = null): UsbDevice? {
        val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
        val all = usbManager.deviceList.values.toList()
        if (all.isEmpty()) return null

        if (!preferredKey.isNullOrBlank()) {
            all.firstOrNull { deviceKey(it) == preferredKey }?.let { return it }
        }
        return all.firstOrNull { usbManager.hasPermission(it) } ?: all.first()
    }

    suspend fun printPdfFile(
        context: Context,
        pfd: ParcelFileDescriptor,
        profile: PrintPaperProfile,
        preferredDeviceKey: String? = null
    ): Result<Unit> = withContext(Dispatchers.IO) {
        val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
        val device = resolveTargetDevice(context, preferredDeviceKey)
            ?: return@withContext Result.failure(IllegalStateException("Printer USB OTG belum terhubung"))

        if (!usbManager.hasPermission(device)) {
            return@withContext Result.failure(
                SecurityException("Izin akses USB belum diberikan untuk ${device.productName ?: "perangkat"}")
            )
        }

        val payload = try {
            renderPdfToPrinterBytes(pfd, profile)
        } catch (e: Exception) {
            return@withContext Result.failure(e)
        }

        sendRawBytes(usbManager, device, payload)
    }

    private fun mmToPx(mm: Float, dpi: Int): Int =
        ((mm / 25.4f) * dpi).roundToInt().coerceAtLeast(0)

    private fun renderPdfToPrinterBytes(
        pfd: ParcelFileDescriptor,
        profile: PrintPaperProfile
    ): ByteArray {
        val effWidthMm = profile.effectiveWidthMm()
        val effHeightMm = profile.effectiveHeightMm()

        val targetWidthPx = mmToPx(effWidthMm, profile.dpi).coerceAtLeast(160)
        val targetHeightPx = mmToPx(effHeightMm, profile.dpi).coerceAtLeast(160)

        val marginLeftPx = min(mmToPx(profile.marginLeftMm, profile.dpi), targetWidthPx / 3)
        val marginRightPx = min(mmToPx(profile.marginRightMm, profile.dpi), targetWidthPx / 3)
        val marginTopPx = min(mmToPx(profile.marginTopMm, profile.dpi), targetHeightPx / 3)
        val marginBottomPx = min(mmToPx(profile.marginBottomMm, profile.dpi), targetHeightPx / 3)

        val printableLeft = marginLeftPx
        val printableTop = marginTopPx
        val printableWidth = max(40, targetWidthPx - marginLeftPx - marginRightPx)
        val printableHeight = max(40, targetHeightPx - marginTopPx - marginBottomPx)

        val outStream = ByteArrayOutputStream()
        var renderer: PdfRenderer? = null
        try {
            renderer = PdfRenderer(pfd)
            for (pageIndex in 0 until renderer.pageCount) {
                val page = renderer.openPage(pageIndex)
                page.use {
                    val rawBitmap = Bitmap.createBitmap(targetWidthPx, targetHeightPx, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(rawBitmap)
                    canvas.drawColor(Color.WHITE)

                    val pageW = max(1, page.width).toFloat()
                    val pageH = max(1, page.height).toFloat()
                    val pageRatio = pageW / pageH
                    val boxRatio = printableWidth.toFloat() / printableHeight.toFloat()

                    val destRect = when (profile.fitMode) {
                        FitMode.FIT -> {
                            if (pageRatio > boxRatio) {
                                val h = (printableWidth / pageRatio).roundToInt().coerceAtLeast(1)
                                val top = printableTop + ((printableHeight - h) / 2f).roundToInt()
                                Rect(printableLeft, top, printableLeft + printableWidth, top + h)
                            } else {
                                val w = (printableHeight * pageRatio).roundToInt().coerceAtLeast(1)
                                val left = printableLeft + ((printableWidth - w) / 2f).roundToInt()
                                Rect(left, printableTop, left + w, printableTop + printableHeight)
                            }
                        }
                        FitMode.FILL -> Rect(
                            printableLeft,
                            printableTop,
                            printableLeft + printableWidth,
                            printableTop + printableHeight
                        )
                        FitMode.ACTUAL -> {
                            val scale = profile.dpi / 72f
                            val w = (pageW * scale).roundToInt().coerceAtLeast(1)
                            val h = (pageH * scale).roundToInt().coerceAtLeast(1)
                            Rect(
                                printableLeft,
                                printableTop,
                                min(targetWidthPx - marginRightPx, printableLeft + w),
                                min(targetHeightPx - marginBottomPx, printableTop + h)
                            )
                        }
                    }

                    page.render(rawBitmap, destRect, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)

                    val finalBitmap = if (profile.mirrorHorizontal) {
                        val matrix = Matrix().apply { preScale(-1f, 1f) }
                        val mirrored = Bitmap.createBitmap(
                            rawBitmap, 0, 0, rawBitmap.width, rawBitmap.height, matrix, false
                        )
                        rawBitmap.recycle()
                        mirrored
                    } else {
                        rawBitmap
                    }

                    val encoded = when (profile.protocol) {
                        PrinterProtocol.ESC_POS -> encodeEscPosRaster(finalBitmap, profile)
                        PrinterProtocol.TSPL -> encodeTsplBitmap(finalBitmap, profile, effWidthMm, effHeightMm)
                        PrinterProtocol.CPCL -> encodeCpclGraphics(finalBitmap, profile)
                        PrinterProtocol.RAW -> encodeRawRaster(finalBitmap, profile)
                    }
                    outStream.write(encoded)
                    finalBitmap.recycle()
                }
            }
        } finally {
            try {
                renderer?.close()
            } catch (_: Exception) {
            }
        }
        return outStream.toByteArray()
    }

    private fun toMonochromeMatrix(bitmap: Bitmap, profile: PrintPaperProfile): Array<BooleanArray> {
        val width = bitmap.width
        val height = bitmap.height
        val rawPixels = IntArray(width * height)
        bitmap.getPixels(rawPixels, 0, width, 0, 0, width, height)

        val bias = profile.darkness - 128
        val lumGrid = DoubleArray(width * height) { idx ->
            val c = rawPixels[idx]
            val baseLum = 0.299 * Color.red(c) + 0.587 * Color.green(c) + 0.114 * Color.blue(c)
            (baseLum + bias).coerceIn(0.0, 255.0)
        }

        val isBlack = Array(height) { BooleanArray(width) }

        if (profile.ditherMode == DitherMode.THRESHOLD) {
            for (y in 0 until height) {
                val rowOffset = y * width
                for (x in 0 until width) {
                    isBlack[y][x] = lumGrid[rowOffset + x] < 128.0
                }
            }
            return isBlack
        }

        for (y in 0 until height) {
            for (x in 0 until width) {
                val idx = y * width + x
                val oldVal = lumGrid[idx]
                val black = oldVal < 128.0
                isBlack[y][x] = black
                val newVal = if (black) 0.0 else 255.0
                val err = oldVal - newVal

                if (x + 1 < width) lumGrid[idx + 1] += err * (7.0 / 16.0)
                if (y + 1 < height) {
                    if (x > 0) lumGrid[(y + 1) * width + (x - 1)] += err * (3.0 / 16.0)
                    lumGrid[(y + 1) * width + x] += err * (5.0 / 16.0)
                    if (x + 1 < width) lumGrid[(y + 1) * width + (x + 1)] += err * (1.0 / 16.0)
                }
            }
        }
        return isBlack
    }

    private fun encodeEscPosRaster(bitmap: Bitmap, profile: PrintPaperProfile): ByteArray {
        val width = bitmap.width
        val height = bitmap.height
        val bytesPerRow = (width + 7) / 8
        val blackMatrix = toMonochromeMatrix(bitmap, profile)

        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x1B, 0x40))

        val xL = (bytesPerRow and 0xFF).toByte()
        val xH = ((bytesPerRow shr 8) and 0xFF).toByte()
        val yL = (height and 0xFF).toByte()
        val yH = ((height shr 8) and 0xFF).toByte()
        out.write(byteArrayOf(0x1D, 0x76, 0x30, 0x00, xL, xH, yL, yH))

        for (y in 0 until height) {
            for (b in 0 until bytesPerRow) {
                var byteVal = 0
                for (bit in 0 until 8) {
                    val x = b * 8 + bit
                    if (x < width && blackMatrix[y][x]) {
                        byteVal = byteVal or (1 shl (7 - bit))
                    }
                }
                out.write(byteVal)
            }
        }

        if (profile.feedLines > 0) {
            out.write(byteArrayOf(0x1B, 0x64, profile.feedLines.toByte()))
        }
        if (profile.autoCut) {
            out.write(byteArrayOf(0x1D, 0x56, 0x42, 0x00))
        }
        return out.toByteArray()
    }

    private fun encodeTsplBitmap(
        bitmap: Bitmap,
        profile: PrintPaperProfile,
        effWidthMm: Float,
        effHeightMm: Float
    ): ByteArray {
        val width = bitmap.width
        val height = bitmap.height
        val bytesPerRow = (width + 7) / 8
        val blackMatrix = toMonochromeMatrix(bitmap, profile)

        val out = ByteArrayOutputStream()
        val header = "SIZE $effWidthMm mm,$effHeightMm mm
" +
            "GAP 2 mm,0 mm
" +
            "CLS
" +
            "BITMAP 0,0,$bytesPerRow,$height,1,"
        out.write(header.toByteArray(Charsets.US_ASCII))

        for (y in 0 until height) {
            for (b in 0 until bytesPerRow) {
                var byteVal = 0
                for (bit in 0 until 8) {
                    val x = b * 8 + bit
                    val isWhite = if (x < width) !blackMatrix[y][x] else true
                    if (isWhite) {
                        byteVal = byteVal or (1 shl (7 - bit))
                    }
                }
                out.write(byteVal)
            }
        }

        out.write("
PRINT 1,1
".toByteArray(Charsets.US_ASCII))
        return out.toByteArray()
    }

    private fun encodeCpclGraphics(bitmap: Bitmap, profile: PrintPaperProfile): ByteArray {
        val width = bitmap.width
        val height = bitmap.height
        val bytesPerRow = (width + 7) / 8
        val blackMatrix = toMonochromeMatrix(bitmap, profile)

        val out = ByteArrayOutputStream()
        val header = "! 0 $profile.dpi $profile.dpi $height 1
" +
            "EG $bytesPerRow $height 0 0 "
        out.write(header.toByteArray(Charsets.US_ASCII))

        for (y in 0 until height) {
            for (b in 0 until bytesPerRow) {
                var byteVal = 0
                for (bit in 0 until 8) {
                    val x = b * 8 + bit
                    if (x < width && blackMatrix[y][x]) {
                        byteVal = byteVal or (1 shl (7 - bit))
                    }
                }
                out.write(byteVal)
            }
        }
        out.write("
FORM
PRINT
".toByteArray(Charsets.US_ASCII))
        return out.toByteArray()
    }

    private fun encodeRawRaster(bitmap: Bitmap, profile: PrintPaperProfile): ByteArray {
        val width = bitmap.width
        val height = bitmap.height
        val bytesPerRow = (width + 7) / 8
        val blackMatrix = toMonochromeMatrix(bitmap, profile)
        val out = ByteArrayOutputStream(height * bytesPerRow)

        for (y in 0 until height) {
            for (b in 0 until bytesPerRow) {
                var byteVal = 0
                for (bit in 0 until 8) {
                    val x = b * 8 + bit
                    if (x < width && blackMatrix[y][x]) {
                        byteVal = byteVal or (1 shl (7 - bit))
                    }
                }
                out.write(byteVal)
            }
        }
        return out.toByteArray()
    }

    private fun findBulkOutTarget(device: UsbDevice): Pair<UsbInterface, UsbEndpoint>? {
        for (i in 0 until device.interfaceCount) {
            val intf = device.getInterface(i)
            for (j in 0 until intf.endpointCount) {
                val ep = intf.getEndpoint(j)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK &&
                    ep.direction == UsbConstants.USB_DIR_OUT
                ) {
                    return intf to ep
                }
            }
        }
        return null
    }

    private fun sendRawBytes(
        usbManager: UsbManager,
        device: UsbDevice,
        data: ByteArray
    ): Result<Unit> {
        val target = findBulkOutTarget(device)
            ?: return Result.failure(IllegalStateException("Endpoint Bulk OUT tidak ditemukan pada perangkat USB"))

        val (intf, ep) = target
        var connection: UsbDeviceConnection? = null
        var claimed = false
        try {
            connection = usbManager.openDevice(device)
                ?: return Result.failure(IllegalStateException("Gagal membuka koneksi USB"))
            claimed = connection.claimInterface(intf, true)
            if (!claimed) {
                return Result.failure(IllegalStateException("Gagal mengklaim interface USB #${intf.id}"))
            }

            var offset = 0
            val chunkSize = 4096
            while (offset < data.size) {
                val len = min(chunkSize, data.size - offset)
                val written = connection.bulkTransfer(ep, data, offset, len, 5000)
                if (written < 0) {
                    return Result.failure(IllegalStateException("Gagal mengirim data bulkTransfer (kode: $written)"))
                }
                offset += written
            }
            return Result.success(Unit)
        } catch (e: Exception) {
            return Result.failure(e)
        } finally {
            try {
                if (connection != null && claimed) {
                    connection.releaseInterface(intf)
                }
            } catch (_: Exception) {
            }
            try {
                connection?.close()
            } catch (_: Exception) {
            }
        }
    }
}
