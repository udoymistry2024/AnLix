package com.anlix.shell.device.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import com.anlix.shell.util.AnLixLog
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Android USB-host side of `anlix serial` / `anlix flash`.
 *
 * One session at a time (one board on the OTG port is the realistic case,
 * and the device bridge answers one command at a time anyway). The session
 * survives between bridge commands: `serial open` once, then `serial read`,
 * `serial send`, `flash ...` reuse it until `serial close` or the cable is
 * pulled — detach is watched with a broadcast receiver and closes the
 * session cleanly instead of leaving a zombie handle.
 *
 * Permission follows the Android model exactly: no permission is requested
 * until a command actually opens a device, the system dialog is the grant,
 * and a refusal is reported as a refusal. Devices matching the manifest
 * USB_DEVICE_ATTACHED filter (serial VID/PIDs) are granted automatically
 * when the user opens AnLix from the attach prompt.
 */
class UsbSerialManager(private val context: Context) {

    companion object {
        private const val TAG = "UsbSerial"
        const val ACTION_USB_PERMISSION = "com.anlix.shell.action.USB_PERMISSION"
        private const val BUFFER_CAP_BYTES = 256 * 1024
        private const val CONTROL_TIMEOUT_MS = 1000
    }

    private val usbManager: UsbManager? =
        context.getSystemService(Context.USB_SERVICE) as? UsbManager

    data class PortInfo(
        val index: Int,
        val device: UsbDevice,
        val kind: SerialDriverKind,
        val hint: String
    ) {
        val vidPid: String
            get() = "%04x:%04x".format(device.vendorId, device.productId)
    }

    @Volatile var lastEvent: String = ""
        private set

    @Volatile private var session: Session? = null
    private val receiversRegistered = AtomicBoolean(false)

    fun hasUsbHost(): Boolean =
        context.packageManager.hasSystemFeature("android.hardware.usb.host")

    fun ports(): List<PortInfo> {
        val devices = usbManager?.deviceList?.values.orEmpty()
            .sortedBy { it.deviceName }
        return devices.mapIndexed { index, device ->
            val classes = (0 until device.interfaceCount).map {
                device.getInterface(it).interfaceClass
            }
            PortInfo(
                index = index,
                device = device,
                kind = UsbSerialDrivers.kindFor(device.vendorId, device.productId, classes),
                hint = UsbSerialDrivers.boardHint(device.vendorId, device.productId)
            )
        }
    }

    fun hasPermission(device: UsbDevice): Boolean =
        usbManager?.hasPermission(device) == true

    /**
     * Resolve a user selector: list index ("0"), VID:PID ("10c4:ea60"),
     * device-name fragment, or blank/"auto" for the first known serial
     * device. Unknown-class devices are only selectable explicitly.
     */
    fun resolve(selector: String?): PortInfo? {
        val all = ports()
        if (all.isEmpty()) return null
        val wanted = selector?.trim().orEmpty()
        if (wanted.isEmpty() || wanted.equals("auto", ignoreCase = true)) {
            return all.firstOrNull { it.kind != SerialDriverKind.UNKNOWN } ?: all.first()
        }
        wanted.toIntOrNull()?.let { index ->
            return all.firstOrNull { it.index == index }
        }
        if (wanted.contains(':')) {
            return all.firstOrNull { it.vidPid.equals(wanted, ignoreCase = true) }
        }
        return all.firstOrNull {
            it.device.deviceName.contains(wanted, ignoreCase = true) ||
                (it.device.productName?.contains(wanted, ignoreCase = true) == true)
        }
    }

    /** Ask Android for USB permission; true when granted. */
    suspend fun requestPermission(device: UsbDevice, timeoutMs: Long = 60_000): Boolean {
        val manager = usbManager ?: return false
        if (manager.hasPermission(device)) return true
        ensureReceivers()
        val granted = withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine<Boolean> { continuation ->
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(ctx: Context, intent: Intent) {
                        if (intent.action != ACTION_USB_PERMISSION) return
                        val grantedExtra = intent.getBooleanExtra(
                            UsbManager.EXTRA_PERMISSION_GRANTED, false
                        )
                        runCatching { context.unregisterReceiver(this) }
                        if (continuation.isActive) continuation.resume(grantedExtra)
                    }
                }
                val filter = IntentFilter(ACTION_USB_PERMISSION)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    @Suppress("UnspecifiedRegisterReceiverFlag")
                    context.registerReceiver(receiver, filter)
                }
                continuation.invokeOnCancellation {
                    runCatching { context.unregisterReceiver(receiver) }
                }
                // FLAG_MUTABLE is required: UsbManager fills in the device
                // and grant extras on this PendingIntent before sending it.
                val intent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
                val pending = PendingIntent.getBroadcast(
                    context, device.deviceId, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                )
                manager.requestPermission(device, pending)
            }
        }
        return granted == true || manager.hasPermission(device)
    }

    private fun ensureReceivers() {
        if (!receiversRegistered.compareAndSet(false, true)) return
        val filter = IntentFilter().apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                val device: UsbDevice? =
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                    } else {
                        @Suppress("DEPRECATION")
                        intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    }
                val name = device?.let {
                    "%04x:%04x %s".format(it.vendorId, it.productId, it.productName ?: "")
                } ?: "usb device"
                when (intent.action) {
                    UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                        lastEvent = "attached: $name"
                        AnLixLog.write(context, TAG, "INFO", lastEvent)
                    }
                    UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                        lastEvent = "detached: $name"
                        AnLixLog.write(context, TAG, "INFO", lastEvent)
                        val current = session
                        if (current != null && device != null &&
                            current.device.deviceName == device.deviceName
                        ) {
                            current.close(reason = "cable detached")
                            session = null
                        }
                    }
                }
            }
        }
        // System broadcasts: exported is required for attach/detach on
        // Android 13+ dynamic registration.
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(receiver, filter)
        }
    }

    fun currentSession(): Session? = session?.takeIf { it.isOpen }

    /**
     * Open [port] at [baud]. Caller must already hold USB permission
     * (see [requestPermission]). Reuses the live session when it is the
     * same device, re-setting baud instead of reopening.
     */
    fun open(port: PortInfo, baud: Int): Session {
        ensureReceivers()
        val existing = currentSession()
        if (existing != null && existing.device.deviceName == port.device.deviceName) {
            if (existing.baud != baud) existing.setBaud(baud)
            return existing
        }
        existing?.close(reason = "switching device")
        session = null

        val manager = usbManager ?: throw FlashException("no USB service on this phone")
        if (port.kind == SerialDriverKind.UNKNOWN) {
            throw FlashException(
                "${port.vidPid} is not a serial chip AnLix knows " +
                    "(CP210x, CH340/CH9102, FTDI and CDC-ACM are supported). " +
                    "Mass-storage devices belong to 'anlix storage list'."
            )
        }
        val connection = manager.openDevice(port.device)
            ?: throw FlashException(
                "Android refused to open ${port.vidPid}. Permission may have " +
                    "been revoked; run the command again and approve the dialog."
            )
        try {
            val session = Session(context, port, connection, baud)
            session.start()
            this.session = session
            lastEvent = "opened ${port.vidPid} (${port.kind.label}) at $baud baud"
            AnLixLog.write(context, TAG, "INFO", lastEvent)
            return session
        } catch (e: Exception) {
            runCatching { connection.close() }
            throw e
        }
    }

    fun closeSession(): Boolean {
        val current = session ?: return false
        current.close(reason = "closed by user")
        session = null
        return true
    }

    /**
     * A live serial connection. Reader thread buffers everything the board
     * sends (capped, oldest dropped with a counter) so `serial read` after
     * `serial send` sees the reply even though each bridge command is a
     * separate request/response round-trip.
     */
    class Session internal constructor(
        private val context: Context,
        val port: PortInfo,
        private val connection: UsbDeviceConnection,
        initialBaud: Int
    ) : SerialTransport {

        val device: UsbDevice get() = port.device
        val kind: SerialDriverKind get() = port.kind

        @Volatile var baud: Int = initialBaud
            private set
        @Volatile var isOpen: Boolean = false
            private set
        @Volatile var droppedBytes: Long = 0
            private set
        @Volatile var closeReason: String = ""
            private set

        private lateinit var dataInterface: UsbInterface
        private var controlInterfaceIndex: Int = 0
        private lateinit var inEndpoint: UsbEndpoint
        private lateinit var outEndpoint: UsbEndpoint
        private val claimed = mutableListOf<UsbInterface>()

        private val buffer = ArrayDeque<Byte>()
        private val bufferLock = Object()
        @Volatile private var dtrState = false
        @Volatile private var rtsState = false
        private var readerThread: Thread? = null

        val warnings = mutableListOf<String>()

        internal fun start() {
            pickInterfaces()
            for (iface in claimedInterfacesToClaim()) {
                if (connection.claimInterface(iface, true)) {
                    claimed.add(iface)
                } else {
                    warnings.add("could not claim interface ${iface.id}")
                }
            }
            if (claimed.isEmpty()) {
                throw FlashException(
                    "could not claim any USB interface on ${port.vidPid}; " +
                        "another app may be holding the device"
                )
            }
            for (transfer in UsbSerialDrivers.openTransfers(kind, controlInterfaceIndex, baud)) {
                if (!control(transfer)) {
                    warnings.add(
                        "control transfer 0x${transfer.request.toString(16)} was not acknowledged"
                    )
                }
            }
            isOpen = true
            readerThread = Thread({ readLoop() }, "anlix-usb-serial-reader").apply {
                isDaemon = true
                start()
            }
        }

        private fun claimedInterfacesToClaim(): List<UsbInterface> {
            val list = mutableListOf(dataInterface)
            // CDC-ACM: control interface must be claimed for line coding.
            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                if (iface.interfaceClass == 2 && iface.id != dataInterface.id) list.add(iface)
            }
            return list
        }

        private fun pickInterfaces() {
            var best: Triple<UsbInterface, UsbEndpoint, UsbEndpoint>? = null
            var controlIndex = 0
            for (i in 0 until device.interfaceCount) {
                val iface = device.getInterface(i)
                if (iface.interfaceClass == 2) controlIndex = iface.id
                var bulkIn: UsbEndpoint? = null
                var bulkOut: UsbEndpoint? = null
                for (e in 0 until iface.endpointCount) {
                    val ep = iface.getEndpoint(e)
                    if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
                    if (ep.direction == UsbConstants.USB_DIR_IN) bulkIn = ep else bulkOut = ep
                }
                if (bulkIn != null && bulkOut != null) {
                    // Prefer CDC data class (10), then vendor-specific (255).
                    val score = when (iface.interfaceClass) {
                        10 -> 3
                        255 -> 2
                        else -> 1
                    }
                    val bestScore = best?.let {
                        when (it.first.interfaceClass) {
                            10 -> 3
                            255 -> 2
                            else -> 1
                        }
                    } ?: 0
                    if (score > bestScore) best = Triple(iface, bulkIn, bulkOut)
                }
            }
            val picked = best ?: throw FlashException(
                "${port.vidPid} (${kind.label}) exposes no bulk IN/OUT endpoint pair; " +
                    "it cannot be driven as a serial port"
            )
            dataInterface = picked.first
            inEndpoint = picked.second
            outEndpoint = picked.third
            controlInterfaceIndex = when (kind) {
                SerialDriverKind.CDC_ACM -> controlIndex
                else -> dataInterface.id
            }
        }

        private fun control(transfer: ControlTransfer): Boolean {
            val data = transfer.data
            val result = runCatching {
                connection.controlTransfer(
                    transfer.requestType, transfer.request, transfer.value,
                    transfer.index, data, data?.size ?: 0, CONTROL_TIMEOUT_MS
                )
            }.getOrDefault(-1)
            return result >= 0
        }

        private fun readLoop() {
            val packetSize = maxOf(inEndpoint.maxPacketSize, 64)
            val chunk = ByteArray(packetSize)
            while (isOpen) {
                val read = runCatching {
                    connection.bulkTransfer(inEndpoint, chunk, chunk.size, 200)
                }.getOrDefault(-1)
                if (read <= 0) continue
                var offset = 0
                var length = read
                if (kind == SerialDriverKind.FTDI) {
                    // Every FTDI bulk-IN packet starts with 2 status bytes.
                    if (length <= UsbSerialDrivers.FTDI_STATUS_BYTES) continue
                    offset = UsbSerialDrivers.FTDI_STATUS_BYTES
                    length -= UsbSerialDrivers.FTDI_STATUS_BYTES
                }
                synchronized(bufferLock) {
                    for (i in offset until offset + length) {
                        if (buffer.size >= BUFFER_CAP_BYTES) {
                            buffer.removeFirst()
                            droppedBytes++
                        }
                        buffer.addLast(chunk[i])
                    }
                    bufferLock.notifyAll()
                }
            }
        }

        /** Drain up to [maxBytes] already-buffered bytes without waiting. */
        fun drainBuffered(maxBytes: Int = BUFFER_CAP_BYTES): ByteArray =
            synchronized(bufferLock) {
                val count = minOf(buffer.size, maxBytes)
                ByteArray(count) { buffer.removeFirst() }
            }

        fun bufferedCount(): Int = synchronized(bufferLock) { buffer.size }

        // -------------------------------------------------- SerialTransport

        override fun write(bytes: ByteArray) {
            if (!isOpen) throw FlashException("serial port is closed")
            var offset = 0
            val packet = maxOf(outEndpoint.maxPacketSize, 64)
            while (offset < bytes.size) {
                val length = minOf(packet, bytes.size - offset)
                val slice = bytes.copyOfRange(offset, offset + length)
                val sent = connection.bulkTransfer(outEndpoint, slice, slice.size, 5000)
                if (sent <= 0) { // 0 would spin forever making no progress
                    throw FlashException(
                        "USB write failed at byte $offset/${bytes.size}; " +
                            "the board may have been unplugged or reset"
                    )
                }
                offset += sent
            }
        }

        override fun read(timeoutMs: Int): ByteArray {
            val deadline = System.currentTimeMillis() + timeoutMs
            synchronized(bufferLock) {
                while (buffer.isEmpty() && isOpen) {
                    val remaining = deadline - System.currentTimeMillis()
                    if (remaining <= 0) break
                    bufferLock.wait(remaining)
                }
                if (buffer.isEmpty()) return ByteArray(0)
                return ByteArray(buffer.size) { buffer.removeFirst() }
            }
        }

        override fun setModemLines(dtr: Boolean, rts: Boolean) {
            dtrState = dtr
            rtsState = rts
            val transfer = UsbSerialDrivers.modemLineTransfer(
                kind, controlInterfaceIndex, dtr, rts
            ) ?: return
            control(transfer)
        }

        fun modemLines(): Pair<Boolean, Boolean> = dtrState to rtsState

        override fun setBaud(baud: Int) {
            for (transfer in UsbSerialDrivers.baudTransfers(kind, controlInterfaceIndex, baud)) {
                control(transfer)
            }
            this.baud = baud
        }

        override fun flushInput() {
            synchronized(bufferLock) { buffer.clear() }
        }

        fun close(reason: String) {
            if (!isOpen && closeReason.isNotEmpty()) return
            closeReason = reason
            isOpen = false
            synchronized(bufferLock) { bufferLock.notifyAll() }
            if (kind == SerialDriverKind.CP210X) {
                runCatching {
                    control(UsbSerialDrivers.cp210xClose(controlInterfaceIndex))
                }
            }
            for (iface in claimed) {
                runCatching { connection.releaseInterface(iface) }
            }
            runCatching { connection.close() }
            readerThread?.interrupt()
            AnLixLog.write(context, TAG, "INFO", "serial session closed: $reason")
        }
    }
}
