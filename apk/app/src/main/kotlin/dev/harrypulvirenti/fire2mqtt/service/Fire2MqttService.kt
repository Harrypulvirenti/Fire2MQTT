package dev.harrypulvirenti.fire2mqtt.service

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import co.touchlab.kermit.Logger
import dev.harrypulvirenti.fire2mqtt.Fire2MqttApp
import dev.harrypulvirenti.fire2mqtt.R
import dev.harrypulvirenti.fire2mqtt.commands.CommandRouter
import dev.harrypulvirenti.fire2mqtt.commands.Fire2MqttAccessibilityService
import dev.harrypulvirenti.fire2mqtt.media.AudioPlaybackWatcher
import dev.harrypulvirenti.fire2mqtt.media.MediaSessionWatcher
import dev.harrypulvirenti.fire2mqtt.media.PlaybackStateMapper
import dev.harrypulvirenti.fire2mqtt.mqtt.AppPayload
import dev.harrypulvirenti.fire2mqtt.mqtt.DevicePayload
import dev.harrypulvirenti.fire2mqtt.mqtt.Fire2MqttClient
import dev.harrypulvirenti.fire2mqtt.mqtt.InstalledAppsPayload
import dev.harrypulvirenti.fire2mqtt.mqtt.MqttConfig
import dev.harrypulvirenti.fire2mqtt.mqtt.ScreenPayload
import dev.harrypulvirenti.fire2mqtt.mqtt.TopicSchema
import dev.harrypulvirenti.fire2mqtt.mqtt.WireJson
import dev.harrypulvirenti.fire2mqtt.system.ForegroundAppWatcher
import dev.harrypulvirenti.fire2mqtt.system.InstalledAppsProvider
import dev.harrypulvirenti.fire2mqtt.system.ScreenWatcher
import dev.harrypulvirenti.fire2mqtt.system.SecureSettingsManager
import dev.harrypulvirenti.fire2mqtt.system.UsageStatsForegroundSource
import dev.harrypulvirenti.fire2mqtt.system.VolumeWatcher
import dev.harrypulvirenti.fire2mqtt.data.SettingsRepository
import dev.harrypulvirenti.fire2mqtt.ui.MainActivity
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.serialization.encodeToString
import org.koin.android.ext.android.get
import org.koin.android.ext.android.inject
import org.koin.core.parameter.parametersOf
import java.net.NetworkInterface

private val logger = Logger.withTag("Fire2MQTT/Service")
private const val NOTIFICATION_ID = 1
private const val ACCESSIBILITY_BIND_GRACE_MS = 5_000L

class Fire2MqttService : Service() {

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val settings: SettingsRepository by inject()
    private val pipeline = PipelineHandover(scope)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, buildNotification())
        val session = BrokerSession.start()
        // If WRITE_SECURE_SETTINGS is held, self-enable accessibility + notification-listener
        // access so the watchers (key injection, media sessions, foreground app) work.
        SecureSettingsManager.ensureAllEnabled(this)
        logCapabilities()
        pipeline.start { startPipeline(session, startId) }
        return START_STICKY
    }

    /**
     * Once the framework has had a moment to bind the accessibility service, log what this
     * device can actually do. Fire OS 6.7 refuses third-party accessibility services, which only
     * shows up as "enabled but not bound"; this line makes that visible in a field log.
     */
    private fun logCapabilities() {
        scope.launch {
            delay(ACCESSIBILITY_BIND_GRACE_MS)
            val ctx = this@Fire2MqttService
            val enabled = SecureSettingsManager.isAccessibilityEnabled(ctx)
            val bound = Fire2MqttAccessibilityService.instance != null
            val usageAccess = UsageStatsForegroundSource.hasUsageAccess(ctx)
            logger.i {
                "Capabilities: sdk=${Build.VERSION.SDK_INT} accessibility enabled=$enabled " +
                    "bound=$bound usageAccess=$usageAccess " +
                    "notificationListener=${SecureSettingsManager.isNotificationListenerEnabled(ctx)}"
            }
            if (enabled && !bound) {
                logger.w {
                    "Fire OS did not bind the accessibility service (Fire OS 6.7 refuses " +
                        "sideloaded ones). HOME uses the launcher; BACK, MENU and D-pad are " +
                        "unavailable. " + if (usageAccess) {
                            "Current App uses usage stats instead."
                        } else {
                            "Current App needs usage access: re-provision from Home Assistant, or " +
                                "run adb shell appops set $packageName GET_USAGE_STATS allow"
                        }
                }
            }
        }
    }

    override fun onDestroy() {
        BrokerSession.stop()
        scope.cancel()
        pipeline.destroy()
        super.onDestroy()
    }

    private suspend fun startPipeline(session: BrokerSession, startId: Int) {
        val context = currentCoroutineContext()
        val s = settings.load()
        context.ensureActive()
        val host = s.host
        val port = s.port
        val username = s.username.ifBlank { null }
        val password = s.password.ifBlank { null }
        val deviceId = s.deviceId
        val prefix = s.topicPrefix

        val targetHost = session.targetHost(host, s.useTls)
        context.ensureActive()
        if (targetHost == null) {
            logger.e {
                if (host.isBlank()) "Broker host not configured — stopping service"
                else "No private broker address — refusing cleartext connection. Use TLS or a LAN address."
            }
            stopSelf(startId)
            return
        }

        val config = MqttConfig(
            host = targetHost,
            port = port,
            username = username,
            password = password,
            useTls = s.useTls,
            willTopic = TopicSchema.status(prefix, deviceId),
            willPayload = "offline",
            prefix = prefix,
            deviceId = deviceId,
        )

        val client = pipeline.createClient { get<Fire2MqttClient> { parametersOf(config) } }
        client.onStatus = session::report

        // Pre-seed the retained-state cache before connecting. These publishes
        // no-op the network send (client not built yet) but populate the cache
        // so the very first CONNACK can replay them via republishRetained().
        client.publish(TopicSchema.status(prefix, deviceId), "online", retain = true)
        client.publish(
            TopicSchema.stateDevice(prefix, deviceId),
            WireJson.encodeToString(buildDevicePayload()),
            retain = true,
        )
        // Installed-apps inventory: lets HA show only the apps actually on the device.
        // Published once at startup; a service restart re-publishes after install/uninstall.
        client.publish(
            TopicSchema.stateApps(prefix, deviceId),
            WireJson.encodeToString(
                InstalledAppsPayload(packages = get<InstalledAppsProvider>().launchablePackages())
            ),
            retain = true,
        )

        // Replay every retained topic and re-issue command subscriptions on
        // every (re)connect. HiveMQ fires this on the first CONNACK and after
        // each auto-reconnect. Watcher publishes between connects update the
        // cache, so playback/app/screen/volume are restored alongside
        // status + device even when the broker lost session state.
        // MQTT 5 SUBSCRIBE is idempotent, so re-issuing is safe.
        client.setOnConnected {
            if (!context.isActive) return@setOnConnected
            client.republishRetained()
            client.subscribe(
                TopicSchema.cmdLaunch(prefix, deviceId),
                TopicSchema.cmdKey(prefix, deviceId),
                TopicSchema.cmdVolume(prefix, deviceId),
                TopicSchema.cmdPower(prefix, deviceId),
                TopicSchema.cmdMedia(prefix, deviceId),
            )
        }

        // Initial connect with exponential backoff. HiveMQ's auto-reconnect only
        // engages after the first successful CONNACK, so we own retries until then.
        var backoffMs = 2_000L
        while (true) {
            context.ensureActive()
            if (client.connect()) break
            logger.w { "Initial broker connect failed — retrying in ${backoffMs}ms" }
            delay(backoffMs)
            backoffMs = (backoffMs * 2).coerceAtMost(60_000L)
        }

        context.ensureActive()
        val commandRouter = get<CommandRouter> { parametersOf(prefix, deviceId) }
        val mediaWatcher = get<MediaSessionWatcher>()
        val audioWatcher = get<AudioPlaybackWatcher>()

        // Keep ownership until all watchers have finished cancelling.
        coroutineScope {
            // Route incoming commands
            launch {
                client.incomingMessages().collect { (topic, payload) ->
                    commandRouter.route(topic, payload)
                }
            }

            // Playback events: MediaSession metadata/state merged with the
            // session-independent audio_state, so apps that publish no MediaSession
            // (e.g. F1 TV) still report playing via active audio playback.
            launch {
                combine(
                    mediaWatcher.playbackEvents(),
                    audioWatcher.audioStateFlow(),
                ) { playback, audioState ->
                    // Restamp so an audio_state-only change doesn't republish the last session
                    // payload's old ts (and its position stays consistent with the new ts).
                    PlaybackStateMapper.restamp(
                        playback.copy(audioState = audioState),
                        System.currentTimeMillis(),
                    )
                }
                    .catch { logger.e(it) { "Playback pipeline error: ${it.message}" } }
                    .collect { payload ->
                        client.publish(
                            TopicSchema.statePlayback(prefix, deviceId),
                            WireJson.encodeToString(payload),
                            retain = true,
                        )
                    }
            }

            // Foreground app
            launch {
                this@Fire2MqttService.get<ForegroundAppWatcher>().foregroundAppFlow()
                    .catch { logger.e(it) { "ForegroundApp error: ${it.message}" } }
                    .collect { event ->
                        val appJson = WireJson.encodeToString(
                            AppPayload(`package` = event.packageName, name = event.appName)
                        )
                        client.publish(TopicSchema.stateApp(prefix, deviceId), appJson, retain = true)
                    }
            }

            // Screen state
            launch {
                this@Fire2MqttService.get<ScreenWatcher>().screenStateFlow()
                    .catch { logger.e(it) { "Screen error: ${it.message}" } }
                    .collect { screen ->
                        val json = WireJson.encodeToString(
                            ScreenPayload(on = screen.on, dreaming = screen.dreaming)
                        )
                        client.publish(TopicSchema.stateScreen(prefix, deviceId), json, retain = true)
                    }
            }

            // Volume
            launch {
                this@Fire2MqttService.get<VolumeWatcher>().volumeFlow()
                    .catch { logger.e(it) { "Volume error: ${it.message}" } }
                    .collect { vol ->
                        client.publish(
                            TopicSchema.stateVolume(prefix, deviceId),
                            WireJson.encodeToString(vol),
                            retain = true,
                        )
                    }
            }
        }
    }

    private fun buildDevicePayload(): DevicePayload {
        val model = android.os.Build.MODEL
        val fireOs = android.os.Build.VERSION.RELEASE
        val ip = getLocalIpAddress()
        val mac = getMacAddress()
        val pkg = packageManager.getPackageInfo(packageName, 0)
        return DevicePayload(
            model = model,
            fireOs = fireOs,
            ip = ip,
            mac = mac,
            appVersion = pkg.versionName ?: "",
            appVersionCode = androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(pkg),
        )
    }

    private fun getLocalIpAddress(): String {
        return try {
            NetworkInterface.getNetworkInterfaces().toList()
                .flatMap { it.inetAddresses.toList() }
                .firstOrNull { !it.isLoopbackAddress && it.hostAddress?.contains(':') == false }
                ?.hostAddress ?: "unknown"
        } catch (_: Exception) { "unknown" }
    }

    private fun getMacAddress(): String {
        return try {
            NetworkInterface.getNetworkInterfaces().toList()
                .firstOrNull { it.name == "wlan0" }
                ?.hardwareAddress
                ?.joinToString(":") { "%02x".format(it) }
                ?: "unknown"
        } catch (_: Exception) { "unknown" }
    }

    private fun buildNotification(): Notification {
        val intent = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, Fire2MqttApp.SERVICE_CHANNEL_ID)
            .setContentTitle("Fire2MQTT")
            .setContentText("Publishing to MQTT broker")
            .setSmallIcon(R.drawable.ic_notification)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
    }
}
