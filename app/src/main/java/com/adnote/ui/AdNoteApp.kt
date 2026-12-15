package com.adnote.ui

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.util.Log
import org.lsposed.hiddenapibypass.HiddenApiBypass
import com.adnote.ink.ClipContent
import com.adnote.model.StylusButtonAction
import com.adnote.model.ToolState
import com.adnote.pen.DeviceDetector
import com.adnote.pen.ScreenCategory
import com.adnote.recognition.MlKitRecognizer
import com.adnote.recognition.RecognitionLanguages
import com.adnote.recognition.Recognizer
import com.adnote.storage.NoteRepository
import com.adnote.sync.SyncEngine
import com.adnote.sync.SyncPolicy
import com.adnote.sync.SyncResult
import com.adnote.sync.SyncSettings
import com.adnote.sync.WebDavClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AdNoteApp : Application() {

    lateinit var repository: NoteRepository
        private set

    lateinit var recognizer: Recognizer
        private set

    var syncSettings: SyncSettings = SyncSettings()
        private set

    var syncEngine: SyncEngine? = null
        private set

    /** 墨水屏默认开启笔手分离（仅手写笔书写，手掌压屏不乱画，手指直接翻页与双指撤销）。 */
    var stylusOnly: Boolean = true
        private set

    var preferOnyx: Boolean = true
        private set

    var recognitionLanguage: String = RecognitionLanguages.DEFAULT
        private set

    var volumeKeyPaging: Boolean = true
        private set

    var fingerSwipePaging: Boolean = true
        private set

    var multiFingerUndo: Boolean = true
        private set

    var autoRecognize: Boolean = true
        private set

    var scratchOut: Boolean = true
        private set

    var shapeHold: Boolean = false
        private set

    var stylusButtonAction: StylusButtonAction = StylusButtonAction.ERASER
        private set

    var fullRefreshEvery: Int = 6
        private set

    var autoSync: Boolean = true
        private set

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncPolicy = SyncPolicy()
    private val syncLock = Any()
    @Volatile private var syncRunning = false
    @Volatile private var lastAutoSyncAt = 0L

    val isSyncing: Boolean get() = syncRunning

    @Volatile var onSyncFinished: ((SyncResult) -> Unit)? = null

    var clipboard: ClipContent? = null

    var toolState: ToolState = ToolState()
        private set

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        // 关键适配：得到阅读器 Max 搭载 Android 10 定制文石固件，必须在类加载前豁免隐藏 API 限制，
        // 确保文石 SDK 正常反射 Build.getString("ro.board.platform") 与 android.onyx.ViewUpdateHelper
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            runCatching { HiddenApiBypass.addHiddenApiExemptions("") }
        }
    }

    override fun onCreate() {
        super.onCreate()
        instance = this
        repository = NoteRepository(filesDir)
        loadSettings()
    }

    fun loadSettings() {
        val prefs = getSharedPreferences("adnote_settings", Context.MODE_PRIVATE)
        val json = prefs.getString("sync_settings", null)
        syncSettings = SyncSettings.fromJson(json)
        val defaultStylusOnly = DeviceDetector.detect().screenCategory == ScreenCategory.EINK
        stylusOnly = if (prefs.contains("stylus_only")) {
            prefs.getBoolean("stylus_only", defaultStylusOnly)
        } else {
            defaultStylusOnly
        }
        preferOnyx = prefs.getBoolean("prefer_onyx", true)
        volumeKeyPaging = prefs.getBoolean("volume_key_paging", true)
        fingerSwipePaging = prefs.getBoolean("finger_swipe_paging", true)
        multiFingerUndo = prefs.getBoolean("multi_finger_undo", true)
        toolState = ToolState.fromJson(prefs.getString("tool_state", null))
        autoRecognize = prefs.getBoolean("auto_recognize", true)
        scratchOut = prefs.getBoolean("scratch_out", true)
        shapeHold = prefs.getBoolean("shape_hold_v2", false)
        stylusButtonAction = runCatching {
            StylusButtonAction.valueOf(prefs.getString("stylus_button", null) ?: "ERASER")
        }.getOrDefault(StylusButtonAction.ERASER)
        fullRefreshEvery = prefs.getInt("full_refresh_every", 6)
        autoSync = prefs.getBoolean("auto_sync", true)
        val previousLanguage = recognitionLanguage
        recognitionLanguage = prefs.getString("recognition_language", null) ?: RecognitionLanguages.DEFAULT
        if (!::recognizer.isInitialized || previousLanguage != recognitionLanguage) {
            if (::recognizer.isInitialized) (recognizer as? MlKitRecognizer)?.close()
            recognizer = MlKitRecognizer(recognitionLanguage)
        }

        syncEngine = if (syncSettings.isConfigured) {
            val client = WebDavClient(
                baseUrl = syncSettings.serverUrl,
                username = syncSettings.username,
                password = syncSettings.password,
                remoteRootDir = syncSettings.remoteRootDir,
            )
            SyncEngine(repository, client)
        } else null
    }

    private fun prefs() = getSharedPreferences("adnote_settings", Context.MODE_PRIVATE)

    fun setStylusOnly(enabled: Boolean) { stylusOnly = enabled; prefs().edit().putBoolean("stylus_only", enabled).apply() }
    fun setPreferOnyx(enabled: Boolean) { preferOnyx = enabled; prefs().edit().putBoolean("prefer_onyx", enabled).apply() }
    fun setVolumeKeyPaging(enabled: Boolean) { volumeKeyPaging = enabled; prefs().edit().putBoolean("volume_key_paging", enabled).apply() }
    fun setFingerSwipePaging(enabled: Boolean) { fingerSwipePaging = enabled; prefs().edit().putBoolean("finger_swipe_paging", enabled).apply() }
    fun setMultiFingerUndo(enabled: Boolean) { multiFingerUndo = enabled; prefs().edit().putBoolean("multi_finger_undo", enabled).apply() }
    fun setAutoRecognize(v: Boolean) { autoRecognize = v; prefs().edit().putBoolean("auto_recognize", v).apply() }
    fun setScratchOut(v: Boolean) { scratchOut = v; prefs().edit().putBoolean("scratch_out", v).apply() }
    fun setShapeHold(v: Boolean) { shapeHold = v; prefs().edit().putBoolean("shape_hold_v2", v).apply() }

    fun setStylusButtonAction(v: StylusButtonAction) {
        stylusButtonAction = v
        prefs().edit().putString("stylus_button", v.name).apply()
    }

    fun setFullRefreshEvery(v: Int) { fullRefreshEvery = v; prefs().edit().putInt("full_refresh_every", v).apply() }

    fun setRecognitionLanguage(tag: String) {
        recognitionLanguage = tag
        prefs().edit().putString("recognition_language", tag).apply()
        (recognizer as? MlKitRecognizer)?.close()
        recognizer = MlKitRecognizer(tag)
    }

    fun setAutoSync(v: Boolean) { autoSync = v; prefs().edit().putBoolean("auto_sync", v).apply() }

    fun runSyncBlocking(): SyncResult? {
        val engine = syncEngine ?: return null
        synchronized(syncLock) {
            if (syncRunning) return null
            syncRunning = true
        }
        return try {
            engine.sync()
        } finally {
            syncRunning = false
        }
    }

    private fun isOnline(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    fun requestAutoSync() {
        if (!autoSync || syncEngine == null) return
        appScope.launch {
            val hasDirty = runCatching { repository.summaries().any { it.isDirty } }.getOrDefault(false)
            val ok = syncPolicy.shouldRun(
                enabled = autoSync,
                configured = syncEngine != null,
                online = runCatching { isOnline() }.getOrDefault(false),
                hasDirty = hasDirty,
                lastRunAt = lastAutoSyncAt,
                now = System.currentTimeMillis(),
            )
            if (!ok) return@launch
            val result = runCatching { runSyncBlocking() }
                .onFailure { Log.w("AdNoteApp", "auto sync failed", it) }
                .getOrNull() ?: return@launch
            lastAutoSyncAt = System.currentTimeMillis()
            onSyncFinished?.let { cb -> withContext(Dispatchers.Main) { cb(result) } }
        }
    }

    fun saveToolState(state: ToolState) {
        toolState = state
        prefs().edit().putString("tool_state", ToolState.toJson(state)).apply()
    }

    fun updateSettings(newSettings: SyncSettings) {
        prefs().edit().putString("sync_settings", SyncSettings.toJson(newSettings)).apply()
        loadSettings()
    }

    companion object {
        lateinit var instance: AdNoteApp
            private set
    }
}
