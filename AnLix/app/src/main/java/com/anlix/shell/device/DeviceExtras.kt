package com.anlix.shell.device

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.ConsumerIrManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.TotalCaptureResult
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.ImageReader
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.media.MediaScannerConnection
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.telephony.TelephonyManager
import android.util.Size
import android.widget.Toast
import androidx.core.content.ContextCompat
import com.anlix.shell.runtime.ParityEnv
import com.anlix.shell.runtime.UbuntuRuntime
import com.anlix.shell.util.StorageHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.util.Locale
import kotlin.coroutines.resume

/**
 * Second half of the `anlix` device bridge: hardware/feature commands added for
 * parity with what terminal users expect on a phone (torch, camera, clipboard,
 * location, sensors, wifi detail, tts, recording, media playback...).
 *
 * Permission rule: a dangerous permission is only ever needed by the one
 * command that uses it, and a missing grant opens the permission screen with
 * an explanation instead of failing silently. Torch is the notable exception:
 * CameraManager.setTorchMode needs no CAMERA permission on Android.
 */
class DeviceExtras(
    private val context: Context,
    private val runtimeProvider: () -> UbuntuRuntime
) {
    private var torchOn = false
    private var torchCameraId: String? = null
    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var player: MediaPlayer? = null

    private fun has(permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    private fun permissionHandoff(command: String, what: String): DeviceControl.Outcome {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            .setData(Uri.fromParts("package", context.packageName, null))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return DeviceControl.Outcome.Handoff(
            intent = intent,
            exit = 1,
            title = "Allow AnLix: $what",
            body = "anlix $command: Android needs the $what permission for this one command.\n" +
                "Opening AnLix's permission screen — grant it there, then run the command again.\n" +
                "Nothing else in AnLix uses this permission."
        )
    }

    /** Guest path -> host file for /sdcard, /mnt and the Ubuntu home. */
    internal fun guestToHost(raw: String): File? {
        val sdcard = StorageHelper.getSdcardMountDir(context)
        val volumes = StorageHelper.getVolumesDir(context)
        val home = File(runtimeProvider().rootfsDir, "home/ubuntu")
        val tmp = File(runtimeProvider().rootfsDir, "tmp")
        val (root, rel) = when {
            raw == "/sdcard" -> sdcard to ""
            raw.startsWith("/sdcard/") -> sdcard to raw.removePrefix("/sdcard/")
            raw == ParityEnv.GUEST_MOUNT_ROOT -> volumes to ""
            raw.startsWith("${ParityEnv.GUEST_MOUNT_ROOT}/") ->
                volumes to raw.removePrefix("${ParityEnv.GUEST_MOUNT_ROOT}/")
            raw == ParityEnv.GUEST_HOME -> home to ""
            raw.startsWith("${ParityEnv.GUEST_HOME}/") ->
                home to raw.removePrefix("${ParityEnv.GUEST_HOME}/")
            raw.startsWith("~/") -> home to raw.removePrefix("~/")
            raw.startsWith("/tmp/") -> tmp to raw.removePrefix("/tmp/")
            else -> return null
        }
        val rootC = root.canonicalFile
        val target = if (rel.isEmpty()) rootC else File(rootC, rel).canonicalFile
        return if (target.path == rootC.path || target.path.startsWith(rootC.path + File.separator)) target else null
    }

    // ------------------------------------------------------------------ torch

    fun torch(args: List<String>): DeviceControl.Outcome {
        val wanted = args.firstOrNull()?.lowercase() ?: "status"
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return DeviceControl.Outcome.Text(1, "anlix torch: no camera service on this phone")
        val id = torchCameraId ?: runCatching {
            manager.cameraIdList.firstOrNull { camId ->
                manager.getCameraCharacteristics(camId)
                    .get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
        }.getOrNull()?.also { torchCameraId = it }
            ?: return DeviceControl.Outcome.Text(1, "anlix torch: this phone reports no camera with a flash unit")
        if (wanted == "status" || wanted == "get") {
            return DeviceControl.Outcome.Text(0, "torch is ${if (torchOn) "on" else "off"} (camera $id)")
        }
        val turnOn = when (wanted) {
            "on", "enable" -> true
            "off", "disable" -> false
            "toggle" -> !torchOn
            else -> return DeviceControl.Outcome.Text(2, "anlix torch: use 'on', 'off', 'toggle' or 'status'")
        }
        return try {
            // setTorchMode is explicitly permission-free: Android does not
            // require CAMERA for the flashlight, only for capturing images.
            manager.setTorchMode(id, turnOn)
            torchOn = turnOn
            DeviceControl.Outcome.Text(0, "Torch ${if (turnOn) "on" else "off"}")
        } catch (e: Exception) {
            DeviceControl.Outcome.Text(1, "anlix torch failed: ${e.message}")
        }
    }

    // ----------------------------------------------------------------- camera

    fun cameraInfo(): DeviceControl.Outcome {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return DeviceControl.Outcome.Text(1, "anlix camera: no camera service")
        val ids = runCatching { manager.cameraIdList }.getOrDefault(emptyArray())
        if (ids.isEmpty()) return DeviceControl.Outcome.Text(0, "This phone reports no cameras.")
        val body = buildString {
            ids.forEach { id ->
                val ch = runCatching { manager.getCameraCharacteristics(id) }.getOrNull()
                val facing = when (ch?.get(CameraCharacteristics.LENS_FACING)) {
                    CameraCharacteristics.LENS_FACING_BACK -> "back"
                    CameraCharacteristics.LENS_FACING_FRONT -> "front"
                    CameraCharacteristics.LENS_FACING_EXTERNAL -> "external"
                    else -> "unknown"
                }
                val flash = ch?.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                val sizes = ch?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    ?.getOutputSizes(android.graphics.ImageFormat.JPEG)
                    ?.sortedByDescending { it.width.toLong() * it.height }
                    ?.take(3)?.joinToString(", ") { "${it.width}x${it.height}" } ?: "-"
                append("camera $id: $facing, flash=${if (flash) "yes" else "no"}, jpeg sizes: $sizes\n")
            }
            append("Take a photo: anlix camera photo /sdcard/DCIM/anlix.jpg [camera-id]")
        }
        return DeviceControl.Outcome.Text(0, body)
    }

    @SuppressLint("MissingPermission")
    suspend fun cameraPhoto(args: List<String>): DeviceControl.Outcome {
        val rawPath = args.firstOrNull().orEmpty()
        if (rawPath.isBlank()) return DeviceControl.Outcome.Text(2, "anlix camera photo: <path> required")
        if (!has(Manifest.permission.CAMERA)) return permissionHandoff("camera photo", "camera")
        val outFile = guestToHost(rawPath)
            ?: return DeviceControl.Outcome.Text(
                1, "anlix camera photo: '$rawPath' is not reachable. Use /sdcard/..., ~/... or /tmp/..."
            )
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
            ?: return DeviceControl.Outcome.Text(1, "anlix camera: no camera service")
        val wantedId = args.getOrNull(1)
        val cameraId = wantedId ?: runCatching {
            manager.cameraIdList.firstOrNull {
                manager.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                    CameraCharacteristics.LENS_FACING_BACK
            } ?: manager.cameraIdList.firstOrNull()
        }.getOrNull() ?: return DeviceControl.Outcome.Text(1, "anlix camera: no camera found")

        val chars = runCatching { manager.getCameraCharacteristics(cameraId) }.getOrNull()
        val size: Size = chars?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            ?.getOutputSizes(android.graphics.ImageFormat.JPEG)
            ?.maxByOrNull { it.width.toLong() * it.height }
            ?: Size(1920, 1080)

        val thread = HandlerThread("AnLixCamera").apply { start() }
        val handler = Handler(thread.looper)
        try {
            val bytes = withTimeoutOrNull(20_000) {
                suspendCancellableCoroutine<ByteArray?> { cont ->
                    val reader = ImageReader.newInstance(size.width, size.height, android.graphics.ImageFormat.JPEG, 1)
                    var device: CameraDevice? = null
                    var session: CameraCaptureSession? = null
                    fun finish(result: ByteArray?) {
                        runCatching { session?.close() }
                        runCatching { device?.close() }
                        runCatching { reader.close() }
                        if (cont.isActive) cont.resume(result)
                    }
                    reader.setOnImageAvailableListener({ r ->
                        val image = runCatching { r.acquireLatestImage() }.getOrNull()
                        val data = image?.let {
                            val buffer = it.planes[0].buffer
                            ByteArray(buffer.remaining()).also { b -> buffer.get(b) }
                        }
                        runCatching { image?.close() }
                        finish(data)
                    }, handler)
                    try {
                        manager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                            override fun onOpened(cam: CameraDevice) {
                                device = cam
                                @Suppress("DEPRECATION")
                                cam.createCaptureSession(
                                    listOf(reader.surface),
                                    object : CameraCaptureSession.StateCallback() {
                                        override fun onConfigured(s: CameraCaptureSession) {
                                            session = s
                                            try {
                                                val request = cam.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                                                request.addTarget(reader.surface)
                                                request.set(CaptureRequest.JPEG_ORIENTATION, 90)
                                                s.capture(request.build(), object : CameraCaptureSession.CaptureCallback() {
                                                    override fun onCaptureFailed(
                                                        sess: CameraCaptureSession,
                                                        req: CaptureRequest,
                                                        failure: android.hardware.camera2.CaptureFailure
                                                    ) = finish(null)
                                                }, handler)
                                            } catch (e: Exception) {
                                                finish(null)
                                            }
                                        }
                                        override fun onConfigureFailed(s: CameraCaptureSession) = finish(null)
                                    },
                                    handler
                                )
                            }
                            override fun onDisconnected(cam: CameraDevice) { cam.close(); finish(null) }
                            override fun onError(cam: CameraDevice, error: Int) { cam.close(); finish(null) }
                        }, handler)
                    } catch (e: Exception) {
                        finish(null)
                    }
                    cont.invokeOnCancellation {
                        runCatching { session?.close() }
                        runCatching { device?.close() }
                        runCatching { reader.close() }
                    }
                }
            } ?: return DeviceControl.Outcome.Text(
                1, "anlix camera photo: capture timed out or failed (is another app using the camera?)"
            )
            outFile.parentFile?.mkdirs()
            withContext(Dispatchers.IO) { outFile.writeBytes(bytes) }
            return DeviceControl.Outcome.Text(
                0, "Photo saved: $rawPath (${bytes.size / 1024} KB, ${size.width}x${size.height}, camera $cameraId)"
            )
        } finally {
            thread.quitSafely()
        }
    }

    // ------------------------------------------------------- clipboard / toast

    suspend fun clipboardGet(): DeviceControl.Outcome = withContext(Dispatchers.Main) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return@withContext DeviceControl.Outcome.Text(1, "anlix clipboard: no clipboard service")
        val text = runCatching { cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(context)?.toString() }
            .getOrNull()
        if (text.isNullOrEmpty()) {
            DeviceControl.Outcome.Text(
                1,
                "anlix clipboard get: clipboard is empty, or Android blocked a background read " +
                    "(Android 10+ only lets the focused app read the clipboard). " +
                    "Bring AnLix to the front and retry."
            )
        } else {
            DeviceControl.Outcome.Text(0, text)
        }
    }

    suspend fun clipboardSet(args: List<String>): DeviceControl.Outcome = withContext(Dispatchers.Main) {
        val text = args.joinToString(" ")
        if (text.isBlank()) return@withContext DeviceControl.Outcome.Text(2, "anlix clipboard set: <text> required")
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            ?: return@withContext DeviceControl.Outcome.Text(1, "anlix clipboard: no clipboard service")
        runCatching { cm.setPrimaryClip(ClipData.newPlainText("AnLix", text)) }
            .fold(
                onSuccess = { DeviceControl.Outcome.Text(0, "Clipboard set (${text.length} chars)") },
                onFailure = { DeviceControl.Outcome.Text(1, "anlix clipboard set failed: ${it.message}") }
            )
    }

    suspend fun toast(args: List<String>): DeviceControl.Outcome = withContext(Dispatchers.Main) {
        val text = args.joinToString(" ").ifBlank { "AnLix" }
        runCatching { Toast.makeText(context, text, Toast.LENGTH_LONG).show() }
        DeviceControl.Outcome.Text(0, "Toast shown: $text")
    }

    // ---------------------------------------------------------------- location

    @SuppressLint("MissingPermission")
    suspend fun location(): DeviceControl.Outcome {
        if (!has(Manifest.permission.ACCESS_FINE_LOCATION) &&
            !has(Manifest.permission.ACCESS_COARSE_LOCATION)
        ) return permissionHandoff("location", "location")
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
            ?: return DeviceControl.Outcome.Text(1, "anlix location: no location service")
        val providers = listOf(LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER, LocationManager.PASSIVE_PROVIDER)
            .filter { runCatching { lm.isProviderEnabled(it) }.getOrDefault(false) }
        if (providers.isEmpty()) {
            return DeviceControl.Outcome.Text(1, "anlix location: location is turned off on the phone. Turn it on in quick settings, then retry.")
        }
        val last: Location? = providers.mapNotNull {
            runCatching { lm.getLastKnownLocation(it) }.getOrNull()
        }.maxByOrNull { it.time }
        val fresh: Location? = if (last == null || System.currentTimeMillis() - last.time > 60_000) {
            withTimeoutOrNull(12_000) {
                suspendCancellableCoroutine<Location?> { cont ->
                    val listener = object : LocationListener {
                        override fun onLocationChanged(loc: Location) {
                            runCatching { lm.removeUpdates(this) }
                            if (cont.isActive) cont.resume(loc)
                        }
                        @Deprecated("Deprecated in Java")
                        override fun onStatusChanged(p: String?, s: Int, e: android.os.Bundle?) {}
                        override fun onProviderEnabled(p: String) {}
                        override fun onProviderDisabled(p: String) {}
                    }
                    try {
                        lm.requestLocationUpdates(providers.first(), 0L, 0f, listener, Looper.getMainLooper())
                    } catch (e: Exception) {
                        if (cont.isActive) cont.resume(null)
                    }
                    cont.invokeOnCancellation { runCatching { lm.removeUpdates(listener) } }
                }
            }
        } else null
        val loc = fresh ?: last
            ?: return DeviceControl.Outcome.Text(1, "anlix location: no fix yet. Go near a window/outdoors and retry.")
        val ageSec = ((System.currentTimeMillis() - loc.time) / 1000).coerceAtLeast(0)
        return DeviceControl.Outcome.Text(
            0,
            "latitude : ${loc.latitude}\n" +
                "longitude: ${loc.longitude}\n" +
                "accuracy : ${if (loc.hasAccuracy()) "${loc.accuracy} m" else "-"}\n" +
                "altitude : ${if (loc.hasAltitude()) "${loc.altitude} m" else "-"}\n" +
                "provider : ${loc.provider ?: "-"}\n" +
                "age      : ${ageSec}s${if (fresh == null && ageSec > 60) " (last known; fresh fix timed out)" else ""}"
        )
    }

    // ----------------------------------------------------------------- sensors

    fun sensorList(): DeviceControl.Outcome {
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            ?: return DeviceControl.Outcome.Text(1, "anlix sensor: no sensor service")
        val sensors = sm.getSensorList(Sensor.TYPE_ALL)
        if (sensors.isEmpty()) return DeviceControl.Outcome.Text(0, "This phone reports no sensors.")
        val body = buildString {
            sensors.forEach { append("${sensorToken(it.type).padEnd(22)} ${it.name} (${it.vendor})\n") }
            append("Read one: anlix sensor read accelerometer")
        }
        return DeviceControl.Outcome.Text(0, body.trimEnd())
    }

    suspend fun sensorRead(args: List<String>): DeviceControl.Outcome {
        val wanted = args.joinToString(" ").lowercase().replace(' ', '_')
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            ?: return DeviceControl.Outcome.Text(1, "anlix sensor: no sensor service")
        val sensor = sm.getSensorList(Sensor.TYPE_ALL).firstOrNull {
            sensorToken(it.type) == wanted || it.name.lowercase().contains(wanted.replace('_', ' '))
        } ?: return DeviceControl.Outcome.Text(1, "anlix sensor read: no sensor matching '$wanted'. See 'anlix sensor list'.")
        val values = withTimeoutOrNull(5_000) {
            suspendCancellableCoroutine<FloatArray?> { cont ->
                val listener = object : SensorEventListener {
                    override fun onSensorChanged(event: SensorEvent) {
                        sm.unregisterListener(this)
                        if (cont.isActive) cont.resume(event.values.copyOf())
                    }
                    override fun onAccuracyChanged(s: Sensor?, accuracy: Int) {}
                }
                if (!sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_NORMAL)) {
                    if (cont.isActive) cont.resume(null)
                }
                cont.invokeOnCancellation { sm.unregisterListener(listener) }
            }
        } ?: return DeviceControl.Outcome.Text(1, "anlix sensor read: ${sensor.name} gave no reading within 5s")
        return DeviceControl.Outcome.Text(
            0,
            "${sensorToken(sensor.type)} (${sensor.name})\nvalues: ${values.joinToString(", ")}"
        )
    }

    private fun sensorToken(type: Int): String = when (type) {
        Sensor.TYPE_ACCELEROMETER -> "accelerometer"
        Sensor.TYPE_GYROSCOPE -> "gyroscope"
        Sensor.TYPE_MAGNETIC_FIELD -> "magnetometer"
        Sensor.TYPE_LIGHT -> "light"
        Sensor.TYPE_PROXIMITY -> "proximity"
        Sensor.TYPE_PRESSURE -> "pressure"
        Sensor.TYPE_AMBIENT_TEMPERATURE -> "temperature"
        Sensor.TYPE_RELATIVE_HUMIDITY -> "humidity"
        Sensor.TYPE_STEP_COUNTER -> "step_counter"
        Sensor.TYPE_HEART_RATE -> "heart_rate"
        Sensor.TYPE_GRAVITY -> "gravity"
        Sensor.TYPE_LINEAR_ACCELERATION -> "linear_acceleration"
        Sensor.TYPE_ROTATION_VECTOR -> "rotation_vector"
        Sensor.TYPE_GAME_ROTATION_VECTOR -> "game_rotation"
        Sensor.TYPE_ORIENTATION -> "orientation"
        else -> "type_$type"
    }

    // ------------------------------------------------------------ wifi / phone

    @SuppressLint("MissingPermission")
    fun wifiInfo(): DeviceControl.Outcome {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return DeviceControl.Outcome.Text(1, "anlix wifi info: no wifi service")
        if (!wifi.isWifiEnabled) return DeviceControl.Outcome.Text(0, "Wi-Fi is off.")
        val info = runCatching { wifi.connectionInfo }.getOrNull()
            ?: return DeviceControl.Outcome.Text(1, "anlix wifi info: Android returned no connection info")
        @Suppress("DEPRECATION")
        val ssid = info.ssid?.trim('"').orEmpty().ifBlank { "hidden/unknown (location permission may be needed for the name)" }
        @Suppress("DEPRECATION")
        val ip = info.ipAddress.let { "${it and 0xff}.${it shr 8 and 0xff}.${it shr 16 and 0xff}.${it shr 24 and 0xff}" }
        return DeviceControl.Outcome.Text(
            0,
            "ssid      : $ssid\n" +
                "signal    : ${info.rssi} dBm\n" +
                "link speed: ${info.linkSpeed} Mbps\n" +
                "frequency : ${info.frequency} MHz\n" +
                "ip        : $ip"
        )
    }

    @SuppressLint("MissingPermission")
    fun wifiScan(): DeviceControl.Outcome {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            ?: return DeviceControl.Outcome.Text(1, "anlix wifi scan: no wifi service")
        if (!wifi.isWifiEnabled) return DeviceControl.Outcome.Text(0, "Wi-Fi is off — turn it on first.")
        // Android throttles scans (4 per 2 min for foreground apps) and gates
        // results behind location/nearby-wifi permission on newer versions.
        val started = runCatching { @Suppress("DEPRECATION") wifi.startScan() }.getOrDefault(false)
        val results = runCatching { wifi.scanResults }.getOrNull().orEmpty()
        if (results.isEmpty()) {
            return DeviceControl.Outcome.Text(
                1,
                "anlix wifi scan: no results${if (!started) " (scan throttled by Android)" else ""}. " +
                    "Grant location/nearby-devices permission (anlix open permissions) and retry in a minute."
            )
        }
        val body = results.sortedByDescending { it.level }.take(30).joinToString("\n") {
            @Suppress("DEPRECATION")
            val name = it.SSID.ifBlank { "(hidden)" }
            "${it.level} dBm  ${it.frequency} MHz  $name"
        }
        return DeviceControl.Outcome.Text(0, "Nearby Wi-Fi networks:\n$body")
    }

    @SuppressLint("MissingPermission")
    fun telephony(): DeviceControl.Outcome {
        val tm = context.getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager
            ?: return DeviceControl.Outcome.Text(1, "anlix telephony: no telephony service (tablet?)")
        val simState = when (tm.simState) {
            TelephonyManager.SIM_STATE_READY -> "ready"
            TelephonyManager.SIM_STATE_ABSENT -> "absent"
            TelephonyManager.SIM_STATE_PIN_REQUIRED -> "pin required"
            TelephonyManager.SIM_STATE_PUK_REQUIRED -> "puk required"
            else -> "unknown (${tm.simState})"
        }
        val networkType = if (has(Manifest.permission.READ_PHONE_STATE)) {
            when (runCatching { tm.dataNetworkType }.getOrDefault(TelephonyManager.NETWORK_TYPE_UNKNOWN)) {
                TelephonyManager.NETWORK_TYPE_LTE -> "LTE (4G)"
                TelephonyManager.NETWORK_TYPE_NR -> "NR (5G)"
                TelephonyManager.NETWORK_TYPE_HSPA, TelephonyManager.NETWORK_TYPE_HSPAP -> "HSPA (3G)"
                TelephonyManager.NETWORK_TYPE_EDGE -> "EDGE (2G)"
                TelephonyManager.NETWORK_TYPE_GPRS -> "GPRS (2G)"
                else -> "unknown"
            }
        } else "unknown (phone-state permission not granted)"
        return DeviceControl.Outcome.Text(
            0,
            "operator   : ${tm.networkOperatorName.ifBlank { "-" }}\n" +
                "sim operator: ${tm.simOperatorName.ifBlank { "-" }}\n" +
                "sim state  : $simState\n" +
                "network    : $networkType\n" +
                "roaming    : ${if (tm.isNetworkRoaming) "yes" else "no"}\n" +
                "data       : ${if (runCatching { tm.isDataEnabled }.getOrDefault(false)) "on" else "off/unknown"}"
        )
    }

    // ------------------------------------------------------ media / share / tts

    fun mediaScan(args: List<String>): DeviceControl.Outcome {
        val raw = args.firstOrNull().orEmpty()
        val file = guestToHost(raw)
            ?: return DeviceControl.Outcome.Text(1, "anlix media scan: '$raw' is not reachable. Use /sdcard/... paths.")
        if (!file.exists()) return DeviceControl.Outcome.Text(1, "anlix media scan: no such file: $raw")
        MediaScannerConnection.scanFile(context, arrayOf(file.absolutePath), null, null)
        return DeviceControl.Outcome.Text(0, "Media scan requested for $raw — gallery apps should see it shortly.")
    }

    fun share(args: List<String>): DeviceControl.Outcome {
        val text = args.joinToString(" ")
        if (text.isBlank()) return DeviceControl.Outcome.Text(2, "anlix share: <text> required")
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        val chooser = Intent.createChooser(send, "Share via").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return DeviceControl.Outcome.Handoff(
            intent = chooser, exit = 0, title = "Share",
            body = "Opening the Android share sheet for: ${text.take(80)}"
        )
    }

    suspend fun ttsSpeak(args: List<String>): DeviceControl.Outcome {
        val text = args.joinToString(" ")
        if (text.isBlank()) return DeviceControl.Outcome.Text(2, "anlix tts: <text> required")
        if (tts == null || !ttsReady) {
            val ok = withTimeoutOrNull(8_000) {
                suspendCancellableCoroutine<Boolean> { cont ->
                    var engine: TextToSpeech? = null
                    engine = TextToSpeech(context) { status ->
                        ttsReady = status == TextToSpeech.SUCCESS
                        if (ttsReady) engine?.language = Locale.getDefault()
                        if (cont.isActive) cont.resume(ttsReady)
                    }
                    tts = engine
                }
            } ?: false
            if (!ok) return DeviceControl.Outcome.Text(1, "anlix tts: speech engine failed to start (is a TTS engine installed?)")
        }
        val result = tts?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "anlix-tts")
        return if (result == TextToSpeech.SUCCESS) {
            DeviceControl.Outcome.Text(0, "Speaking: ${text.take(80)}")
        } else {
            DeviceControl.Outcome.Text(1, "anlix tts: speak request was rejected")
        }
    }

    fun download(args: List<String>): DeviceControl.Outcome {
        val url = args.firstOrNull().orEmpty()
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            return DeviceControl.Outcome.Text(2, "anlix download: <http(s) url> required")
        }
        val name = Uri.parse(url).lastPathSegment?.takeIf { it.isNotBlank() } ?: "anlix-download"
        return try {
            val request = DownloadManager.Request(Uri.parse(url))
                .setTitle(name)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
            val dm = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val id = dm.enqueue(request)
            DeviceControl.Outcome.Text(0, "Download started (id $id): $name -> /sdcard/Download/$name")
        } catch (e: Exception) {
            DeviceControl.Outcome.Text(1, "anlix download failed: ${e.message}")
        }
    }

    fun irInfo(): DeviceControl.Outcome {
        val ir = context.getSystemService(Context.CONSUMER_IR_SERVICE) as? ConsumerIrManager
        if (ir?.hasIrEmitter() != true) {
            return DeviceControl.Outcome.Text(0, "This phone has no infrared blaster.")
        }
        val ranges = ir.carrierFrequencies.joinToString(", ") { "${it.minFrequency}-${it.maxFrequency} Hz" }
        return DeviceControl.Outcome.Text(0, "Infrared blaster present. Carrier ranges: $ranges")
    }

    // ------------------------------------------------------------- record/play

    suspend fun record(args: List<String>): DeviceControl.Outcome {
        val raw = args.firstOrNull().orEmpty()
        if (raw.isBlank()) return DeviceControl.Outcome.Text(2, "anlix record: <path> [seconds] required")
        if (!has(Manifest.permission.RECORD_AUDIO)) return permissionHandoff("record", "microphone")
        val seconds = (args.getOrNull(1)?.toIntOrNull() ?: 10).coerceIn(1, 300)
        val outFile = guestToHost(raw)
            ?: return DeviceControl.Outcome.Text(1, "anlix record: '$raw' is not reachable. Use /sdcard/..., ~/... or /tmp/...")
        outFile.parentFile?.mkdirs()
        val recorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(context)
        } else {
            @Suppress("DEPRECATION") MediaRecorder()
        }
        return try {
            recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            recorder.setOutputFile(outFile.absolutePath)
            recorder.prepare()
            recorder.start()
            delay(seconds * 1000L)
            recorder.stop()
            DeviceControl.Outcome.Text(0, "Recorded ${seconds}s -> $raw (${outFile.length() / 1024} KB)")
        } catch (e: Exception) {
            DeviceControl.Outcome.Text(1, "anlix record failed: ${e.message}")
        } finally {
            runCatching { recorder.release() }
        }
    }

    fun mediaPlay(args: List<String>): DeviceControl.Outcome {
        val raw = args.firstOrNull().orEmpty()
        val file = guestToHost(raw)
            ?: return DeviceControl.Outcome.Text(1, "anlix media play: '$raw' is not reachable. Use /sdcard/... or ~/...")
        if (!file.isFile) return DeviceControl.Outcome.Text(1, "anlix media play: no such file: $raw")
        return try {
            player?.release()
            player = MediaPlayer().apply {
                setDataSource(file.absolutePath)
                prepare()
                start()
            }
            DeviceControl.Outcome.Text(0, "Playing $raw (${(player?.duration ?: 0) / 1000}s). 'anlix media pause|stop' controls it.")
        } catch (e: Exception) {
            DeviceControl.Outcome.Text(1, "anlix media play failed: ${e.message}")
        }
    }

    fun mediaPause(): DeviceControl.Outcome {
        val p = player ?: return DeviceControl.Outcome.Text(1, "anlix media pause: nothing is playing")
        return try {
            if (p.isPlaying) { p.pause(); DeviceControl.Outcome.Text(0, "Paused.") }
            else { p.start(); DeviceControl.Outcome.Text(0, "Resumed.") }
        } catch (e: Exception) {
            DeviceControl.Outcome.Text(1, "anlix media pause failed: ${e.message}")
        }
    }

    fun mediaStop(): DeviceControl.Outcome {
        val p = player ?: return DeviceControl.Outcome.Text(0, "Nothing was playing.")
        runCatching { p.stop() }
        runCatching { p.release() }
        player = null
        return DeviceControl.Outcome.Text(0, "Stopped.")
    }
}
