// Copyright 2023-2026 Citra Emulator Project / Azahar Emulator Project
// Licensed under GPLv3 or any later version
// Refer to the LICENSE.txt file included.

package org.citra.citra_emu.activities

import android.Manifest.permission
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Window
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.net.toUri
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.navigation.NavOptions
import androidx.navigation.fragment.NavHostFragment
import androidx.preference.PreferenceManager
import org.citra.citra_emu.CitraApplication
import org.citra.citra_emu.NativeLibrary
import org.citra.citra_emu.R
import org.citra.citra_emu.camera.StillImageCameraHelper.onFilePickerResult
import org.citra.citra_emu.contracts.OpenFileResultContract
import org.citra.citra_emu.databinding.ActivityEmulationBinding
import org.citra.citra_emu.dialogs.NetPlayDialog
import org.citra.citra_emu.display.ScreenAdjustmentUtil
import org.citra.citra_emu.display.SecondaryDisplay
import org.citra.citra_emu.features.input.GamepadEventHandler
import org.citra.citra_emu.features.input.GamepadHelper
import org.citra.citra_emu.features.settings.model.BooleanSetting
import org.citra.citra_emu.features.settings.model.CitraSettings
import org.citra.citra_emu.features.settings.model.IntSetting
import org.citra.citra_emu.features.settings.model.StringSetting
import org.citra.citra_emu.features.settings.utils.SettingsFile
import org.citra.citra_emu.fragments.EmulationFragment
import org.citra.citra_emu.fragments.MessageDialogFragment
import org.citra.citra_emu.model.Game
import org.citra.citra_emu.ui.main.MainActivity
import org.citra.citra_emu.utils.BuildUtil
import org.citra.citra_emu.utils.CitraDirectoryUtils
import org.citra.citra_emu.utils.DirectoryInitialization
import org.citra.citra_emu.utils.EmulationLifecycleUtil
import org.citra.citra_emu.utils.EmulationMenuSettings
import org.citra.citra_emu.utils.FileBrowserHelper
import org.citra.citra_emu.utils.GameHelper
import org.citra.citra_emu.utils.FileUtil
import org.citra.citra_emu.utils.Log
import org.citra.citra_emu.utils.NetPlayManager
import org.citra.citra_emu.utils.PermissionsHandler
import org.citra.citra_emu.utils.RefreshRateUtil
import org.citra.citra_emu.utils.ThemeUtil
import org.citra.citra_emu.utils.LastPlayedGameManager
import org.citra.citra_emu.viewmodel.EmulationViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class EmulationActivity : AppCompatActivity() {
    var isActivityRecreated = false
    val emulationViewModel: EmulationViewModel by viewModels()
    private lateinit var binding: ActivityEmulationBinding
    private lateinit var screenAdjustmentUtil: ScreenAdjustmentUtil
    private lateinit var gamepadEventHandler: GamepadEventHandler
    lateinit var secondaryDisplayManager: SecondaryDisplay

    private val onShutdown = Runnable {
        // Upstream shortcuts use "launchedFromShortcut"; this fork's shortcuts use "launched_from_shortcut".
        if (intent.getBooleanExtra("launchedFromShortcut", false) ||
            intent.getBooleanExtra("launched_from_shortcut", false)
        ) {
            finishAffinity()
        } else {
            this.finish()
        }
    }

    private val emulationFragment: EmulationFragment
        get() {
            val navHostFragment =
                supportFragmentManager.findFragmentById(R.id.fragment_container) as NavHostFragment
            return navHostFragment.getChildFragmentManager().fragments.last() as EmulationFragment
        }

    private var isRotationBlocked: Boolean = true
    private var isEmulationRunning: Boolean = false
    private var isEmulationReady: Boolean = false
    @Volatile
    private var autoResumeCancelled = false
    private var lastAutoSaveSuccessMs: Long = 0L

    // Set once the startup auto-load has been scheduled for the current boot.
    private var autoLoadScheduled = false

    // The startup auto-load coroutine. While it runs, rotation stays locked: loading a state
    // rebuilds the renderer and reloads shaders, and rotating then freezes or blacks the screen.
    private var autoLoadJob: Job? = null
    private var lastAutoSaveFailureMs: Long = 0L
    private val autoSaveThrottleMs = 2000L
    private val autoSaveFailureBackoffMs = 1000L

    // HDR (LCD highlight brightening). The native scRGB surface is created shortly after resume,
    // so we poll getHdrPresentState() a few times and switch the Window into HDR mode once ready.
    private val hdrHandler = Handler(Looper.getMainLooper())
    private var hdrApplied = false

    fun markAutoResumeCancelled() {
        autoResumeCancelled = true
    }

    fun requestClearLastPlayed() {
        LastPlayedGameManager.clear()
    }

    private fun shouldAbortAutoLoad(): Boolean = autoResumeCancelled || isFinishing || isDestroyed


    private fun ensureUserDirectoryReady(): Boolean {
        if (DirectoryInitialization.areCitraDirectoriesReady()) return true
        CitraDirectoryUtils.attemptAutomaticUpdateDirectory() // Lime3DS -> Azahar
        if (CitraDirectoryUtils.needToUpdateManually()) return false
        if (!PermissionsHandler.hasWriteAccess(applicationContext)) return false
        return DirectoryInitialization.start() ==
            DirectoryInitialization.DirectoryInitializationState.CITRA_DIRECTORIES_INITIALIZED
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        requestWindowFeature(Window.FEATURE_NO_TITLE)

        RefreshRateUtil.enforceRefreshRate(this, sixtyHz = true)

        ThemeUtil.setTheme(this)

        if (!ensureUserDirectoryReady()) {
            super.onCreate(null) // null: don't restore fragments into an activity we're killing
            secondaryDisplayManager = SecondaryDisplay(this)
            startActivity(
                Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK or Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
            finish()
            return
        }

        screenAdjustmentUtil = ScreenAdjustmentUtil(this, windowManager)

        // Block orientation until emulation is ready to prevent unneccesary
        // surface recreation until the renderer is ready.
        isRotationBlocked = true
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED

        super.onCreate(savedInstanceState)
        isActivityRecreated = savedInstanceState != null
        if (!isActivityRecreated) processGame = null

        processGame = processGame ?: GameHelper.getGameFromIntent(this, intent)
        val game = processGame

        loadGameSettings(game)

        secondaryDisplayManager = SecondaryDisplay(this)
        secondaryDisplayManager.updateDisplay()

        NativeLibrary.initMultiplayer()

        binding = ActivityEmulationBinding.inflate(layoutInflater)
        gamepadEventHandler = GamepadEventHandler(screenAdjustmentUtil, this)
        setContentView(binding.root)

        val navHostFragment =
            supportFragmentManager.findFragmentById(R.id.fragment_container) as NavHostFragment
        val navController = navHostFragment.navController
        navController.setGraph(R.navigation.emulation_navigation, intent.extras)

        // Set these options now so that the SurfaceView the game renders into is the right size.
        enableFullscreenImmersive()

        // Override Citra core INI with the one set by our in game menu
        val displayRotation = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display.rotation
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.rotation
        }
        NativeLibrary.swapScreens(
            EmulationMenuSettings.swapScreens,
            displayRotation
        )

        EmulationLifecycleUtil.addShutdownHook(onShutdown)

        isEmulationRunning = true
        instance = this

        // Don't apply the orientation setting here: rotation stays locked (set above) until
        // onEmulationStarted(). Rotating while shaders load swaps the surface under the renderer
        // and leaves a black screen with the loading overlay stuck and no auto-load.

        // TODO: all 3dsx homebrew will have titleId = 0, so make this use something different
        if (game != null && game.titleId != 0L) NativeLibrary.playTimeManagerStart(game.titleId)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val launchUri = GameHelper.getLaunchUri(intent)
        if (launchUri != null && launchUri != Uri.EMPTY &&
            launchUri == GameHelper.getLaunchUri(this.intent)
        ) {
            Log.info("[EmulationActivity] Ignoring relaunch of the running game")
            return
        }
        setIntent(intent)

        NativeLibrary.stopEmulation()
        NativeLibrary.playTimeManagerStop()

        isEmulationReady = false
        isRotationBlocked = true
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED
        emulationViewModel.setEmulationStarted(false)
        autoLoadJob?.cancel()
        autoLoadJob = null
        autoLoadScheduled = false

        processGame = GameHelper.getGameFromIntent(this, intent)
        val game = processGame
        loadGameSettings(game)

        if (game != null && game.titleId != 0L) {
            NativeLibrary.playTimeManagerStart(game.titleId)
        }

        enableFullscreenImmersive()

        val navHostFragment =
            supportFragmentManager.findFragmentById(R.id.fragment_container) as NavHostFragment
        navHostFragment.navController.navigate(
            R.id.emulationFragment,
            intent.extras,
            NavOptions.Builder().setPopUpTo(R.id.emulationFragment, true).build()
        )
        isEmulationRunning = true
        instance = this
    }

    private fun loadGameSettings(game: Game?) {
        if (!CitraSettings.defaultsSynced) {
            CitraSettings.syncDefaultsToNative()
            NativeLibrary.reloadSettings()
        }

        // load global settings from file if this is a fresh launch from a launcher
        if (CitraSettings.activeSettings.getAllGlobal().isEmpty()) {
            SettingsFile.loadGlobalSettings(CitraSettings.activeSettings)
        }
        val gameId = if (game == null ||
            game.titleId == 0L
        ) {
            null
        } else {
            String.format("%016X", game.titleId)
        }

        // if activeSettings already matches our current game, skip this
        if (CitraSettings.activeSettings.gameId != gameId) {
            CitraSettings.activeSettings.changeToGlobalContext()
            GamepadHelper.migrateGamepadSharedPrefsToActiveSettings()
            if (gameId != null) {
                CitraSettings.activeSettings.gameId = gameId
                SettingsFile.loadCustomSettings(
                    CitraSettings.activeSettings,
                    gameId
                )
                migrateLegacyPerGameOverrides(game!!.titleId)
            }
        }
    }

    /**
     * Earlier AzaharPlus builds kept a per-game graphics API and post-processing shader choice in
     * SharedPreferences. Move them once into the per-application settings file, which is where
     * those choices live now, so nobody loses their per-game setup.
     */
    private fun migrateLegacyPerGameOverrides(titleId: Long) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(applicationContext)
        val apiKey = "override_graphics_api_value_$titleId" // 0 system, 1 OpenGL, 2 Vulkan
        val shaderKey = "override_lcd_shader_value_$titleId" // 0 system, 1 LCD, 2 none
        if (!prefs.contains(apiKey) && !prefs.contains(shaderKey)) return

        val settings = CitraSettings.activeSettings
        var changed = false
        val api = prefs.getInt(apiKey, 0)
        if ((api == 1 || api == 2) && !settings.hasOverride(IntSetting.GRAPHICS_API)) {
            settings.setOverride(IntSetting.GRAPHICS_API, api)
            changed = true
        }
        val shader = prefs.getInt(shaderKey, 0)
        if ((shader == 1 || shader == 2) && !settings.hasOverride(StringSetting.PP_SHADER_NAME)) {
            settings.setOverride(
                StringSetting.PP_SHADER_NAME,
                if (shader == 1) "lcd (builtin)" else "none (builtin)"
            )
            changed = true
        }
        if (changed) {
            SettingsFile.saveCustomFile(settings)
        }
        prefs.edit().remove(apiKey).remove(shaderKey).apply()
    }

    // On some devices, the system bars will not disappear on first boot or after some
    // rotations. Here we set full screen immersive repeatedly in onResume and in
    // onWindowFocusChanged to prevent the unwanted status bar state.
    override fun onResume() {
        enableFullscreenImmersive()
        if (isEmulationReady) {
            // If emulation is ready then unblock rotation, unless the startup save is still loading
            if (autoLoadJob == null) {
                if (emulationViewModel.loadingOverlayVisible.value && !autoResumeCancelled) {
                    // This activity was recreated in the middle of the startup auto-load:
                    // let that load finish before hiding the loading screen and unlocking.
                    launchStartupLoadJob {
                        waitForSaveStateLoad()
                        delay(500)
                        emulationViewModel.setLoadingOverlayVisible(false)
                    }
                } else {
                    isRotationBlocked = false
                    applyOrientationSettings()
                }
            }
            emulationViewModel.setEmulationStarted(true)
        } else {
            if (!isRotationBlocked) {
                applyOrientationSettings()
            }
        }
        setupHdr()
        super.onResume()
    }

    override fun onStop() {
        teardownHdr()
        secondaryDisplayManager.releasePresentation()
        super.onStop()
    }

    override fun onPause() {
        gamepadEventHandler.reset()
        super.onPause()
    }

    // --- HDR: brighten LCD-shader highlights beyond SDR white ---------------------------------
    // Requires Android 14+ (colorMode) and a native FP16/scRGB surface (LCD shader active +
    // driver support). Falls back silently to SDR otherwise, so nothing changes for other setups.
    private fun setupHdr() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        hdrHandler.removeCallbacksAndMessages(null)
        // The scRGB surface is created a moment after resume; retry a few times before giving up.
        longArrayOf(300L, 1000L, 2500L).forEach { delay ->
            hdrHandler.postDelayed({ tryEnableHdr() }, delay)
        }
    }

    private fun tryEnableHdr() {
        if (hdrApplied) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        if (NativeLibrary.getHdrPresentState() != 1) return
        window.colorMode = ActivityInfo.COLOR_MODE_HDR
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            window.setDesiredHdrHeadroom(LCD_PEAK_HEADROOM)
        }
        hdrApplied = true
        Log.info("[EmulationActivity] HDR enabled (LCD highlights, headroom $LCD_PEAK_HEADROOM)")
    }

    private fun teardownHdr() {
        hdrHandler.removeCallbacksAndMessages(null)
        if (!hdrApplied) return
        hdrApplied = false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            window.setDesiredHdrHeadroom(0f)
        }
        window.colorMode = ActivityInfo.COLOR_MODE_DEFAULT
        Log.info("[EmulationActivity] HDR disabled")
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        enableFullscreenImmersive()
        super.onWindowFocusChanged(hasFocus)
    }

    @Synchronized
    fun tryAutoSave(source: String): Boolean {
        if (autoResumeCancelled || !NativeLibrary.isRunning() || isChangingConfigurations) return false
        
        // 检查自动保存设置是否启用
        if (!CitraSettings.activeSettings.get(BooleanSetting.AUTO_SAVE_ON_EXIT)) {
            Log.debug("[EmulationActivity] Auto-save disabled by user setting")
            return false
        }
        
        val now = SystemClock.uptimeMillis()
        // 成功节流：避免短时间内重复写入同一槽位
        if (now - lastAutoSaveSuccessMs < autoSaveThrottleMs) {
            return false
        }
        // 失败退避：若最近保存失败，稍等片刻再试，防止持续快速冲刷
        if (now - lastAutoSaveFailureMs < autoSaveFailureBackoffMs) {
            return false
        }

        val slotForAutoSave = NativeLibrary.AUTO_SAVE_SLOT
        try {
            // Blocking: the callers pause or close the game right after this returns, and an
            // async save signal would be dropped before the emulation loop handled it.
            if (!NativeLibrary.saveStateBlocking(slotForAutoSave, AUTO_SAVE_TIMEOUT_MS)) {
                lastAutoSaveFailureMs = SystemClock.uptimeMillis()
                Log.error("[EmulationActivity] Auto-save from $source did not complete")
                return false
            }
            lastAutoSaveSuccessMs = SystemClock.uptimeMillis()
            Log.debug("[EmulationActivity] Auto-saved state from $source (slot $slotForAutoSave)")
            return true
        } catch (e: Exception) {
            lastAutoSaveFailureMs = SystemClock.uptimeMillis()
            Log.error("[EmulationActivity] Failed to auto-save from $source: ${e.message}")
            return false
        }
    }

    public override fun onRestart() {
        super.onRestart()
        secondaryDisplayManager.updateDisplay()
        NativeLibrary.reloadCameraDevices()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("isEmulationRunning", isEmulationRunning)
        outState.putBoolean("isEmulationReady", isEmulationReady)
        outState.putBoolean("isRotationBlocked", isRotationBlocked)
    }

    override fun onRestoreInstanceState(savedInstanceState: Bundle) {
        super.onRestoreInstanceState(savedInstanceState)
        isEmulationRunning = savedInstanceState.getBoolean("isEmulationRunning", false)
        isEmulationReady = savedInstanceState.getBoolean("isEmulationReady", false)
        isRotationBlocked = savedInstanceState.getBoolean("isRotationBlocked", isRotationBlocked)
    }

    override fun onDestroy() {
        if(!NativeLibrary.isRunning()) {
            NativeLibrary.resetProgramId()
            NativeLibrary.importQueuedZipPass()
        }
        EmulationLifecycleUtil.removeHook(onShutdown)
        NativeLibrary.playTimeManagerStop()
        isEmulationRunning = false
        instance = null
        secondaryDisplayManager.releasePresentation()
        secondaryDisplayManager.releaseVD()
        NetPlayDialog.stopWifiDirect()

        if (isFinishing) {
            CitraSettings.activeSettings.changeToGlobalContext()
            processGame = null
            NativeLibrary.stopEmulation()
        }

        super.onDestroy()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<String>,
        grantResults: IntArray
    ) {
        val granted = grantResults.isNotEmpty() &&
            grantResults[0] == PackageManager.PERMISSION_GRANTED
        when (requestCode) {
            NativeLibrary.REQUEST_CODE_NATIVE_CAMERA -> {
                if (!granted && shouldShowRequestPermissionRationale(permission.CAMERA)) {
                    MessageDialogFragment.newInstance(
                        R.string.camera,
                        R.string.camera_permission_needed
                    ).show(supportFragmentManager, MessageDialogFragment.TAG)
                }
                NativeLibrary.cameraPermissionResult(granted)
            }

            NativeLibrary.REQUEST_CODE_NATIVE_MIC -> {
                if (!granted && shouldShowRequestPermissionRationale(permission.RECORD_AUDIO)) {
                    MessageDialogFragment.newInstance(
                        R.string.microphone,
                        R.string.microphone_permission_needed
                    ).show(supportFragmentManager, MessageDialogFragment.TAG)
                }
                NativeLibrary.micPermissionResult(granted)
            }

            else -> super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        }
    }

    fun onEmulationStarted() {
        autoResumeCancelled = false
        emulationViewModel.setEmulationStarted(true) // 立即设置，不延迟游戏启动
        isEmulationReady = true

        // The core reports "shader cache loaded" again whenever the running title switches (which
        // happens right after boot for some games), so this runs more than once per boot. A second
        // auto-load then hits the first one still pending and stops on "A pending save state
        // operation has not finished yet". Only auto-load once per boot.
        if (autoLoadScheduled) {
            if (autoLoadJob == null) {
                unblockRotation()
            }
            return
        }
        autoLoadScheduled = true

        // 显示游戏加载完成提示
        // 检查是否有存档需要加载
        launchStartupLoadJob { runStartupAutoLoad() }
    }

    // Runs a startup-load step with rotation locked; unlocks when it ends.
    private fun launchStartupLoadJob(block: suspend () -> Unit) {
        autoLoadJob = lifecycleScope.launch {
            try {
                block()
            } finally {
                // Only the current boot's job may unlock rotation (a relaunch cancels the old one).
                if (autoLoadJob === coroutineContext[Job]) {
                    autoLoadJob = null
                    if (!isDestroyed) {
                        unblockRotation()
                    }
                }
            }
        }
    }

    private fun unblockRotation() {
        if (isRotationBlocked) {
            isRotationBlocked = false
            applyOrientationSettings()
        }
    }

    private val isGameOnScreen: Boolean
        get() = lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)

    // Waits until the core has finished a requested save-state load. Bounded so a stuck load
    // can't keep rotation locked forever; time in the background doesn't count, because the
    // paused emulation thread doesn't run the load until the game is back on screen.
    private suspend fun waitForSaveStateLoad() {
        var waitedMs = 0L
        while (NativeLibrary.isLoadStateInFlight() && waitedMs < AUTO_LOAD_WAIT_TIMEOUT_MS) {
            delay(100)
            if (isGameOnScreen) {
                waitedMs += 100
            }
        }
    }

    private suspend fun runStartupAutoLoad() {
        delay(1000)
        if (shouldAbortAutoLoad()) {
            return
        }

        val preferences = PreferenceManager.getDefaultSharedPreferences(CitraApplication.appContext)
        val currentGame = emulationFragment.getCurrentGame()
        val autoLoadStateKey = "auto_load_state_${currentGame.titleId}"
        val isAutoLoadEnabled = preferences.getBoolean(autoLoadStateKey, true)

        if (!isAutoLoadEnabled || autoResumeCancelled) {
            emulationViewModel.setLoadingOverlayVisible(false)
            showLoadingToast(getString(R.string.game_ready))
            return
        }

        val savestates = NativeLibrary.getSavestateInfo()
        // Saves from another build are refused by the core; skip them so the game
        // simply boots normally instead of stopping on an error dialog.
        if (savestates != null && savestates.isNotEmpty() && savestates.none { it.isLoadable }) {
            emulationViewModel.setLoadingOverlayVisible(false)
            showLoadingToast(getString(R.string.auto_load_incompatible_savestate))
            return
        }
        if (savestates != null && savestates.isNotEmpty()) {
            showLoadingToast(getString(R.string.loading_save_state))

            delay(500)
            // Don't start the load while the game is in the background (it would stay queued
            // on the paused emulation thread and run later, outside this rotation lock).
            while (!isGameOnScreen && !shouldAbortAutoLoad()) {
                delay(100)
            }
            if (shouldAbortAutoLoad()) {
                return
            }

            withContext(Dispatchers.Default) {
                autoLoadNewestSaveState()
            }

            // Keep the loading screen (and the rotation lock) until the load is really done,
            // then give the first frame a moment to land.
            waitForSaveStateLoad()
            delay(500)
            if (shouldAbortAutoLoad()) {
                return
            }

            emulationViewModel.setLoadingOverlayVisible(false)
        } else {
            emulationViewModel.setLoadingOverlayVisible(false)
            showLoadingToast(getString(R.string.game_ready))
        }
    }

    private fun showLoadingToast(message: String) {
        Toast.makeText(
            applicationContext,
            message,
            Toast.LENGTH_SHORT
        ).show()
    }

    /**
     * Automatically loads the newest save state if available
     */
    private fun autoLoadNewestSaveState() {
        try {
            // Only load if the system is powered on and running
            if (shouldAbortAutoLoad() || !NativeLibrary.isRunning()) {
                Log.debug("[EmulationActivity] System not running, skipping auto-load")
                return
            }
            
            val savestates = NativeLibrary.getSavestateInfo()
            if (savestates != null && savestates.isNotEmpty()) {
                // Find the newest save state by comparing timestamps
                val newestSaveState = savestates.filter { it.isLoadable }
                    .maxByOrNull { state: NativeLibrary.SaveStateInfo -> state.time?.time ?: 0L }
                newestSaveState?.let { saveState ->
                    if (shouldAbortAutoLoad()) {
                        return
                    }
                    // Load the newest save state
                    NativeLibrary.loadState(saveState.slot)
                    Log.debug("[EmulationActivity] Auto-loaded save state from slot ${saveState.slot}")
                }
            } else {
                Log.debug("[EmulationActivity] No save states available for auto-load")
            }
        } catch (e: Exception) {
            Log.error("[EmulationActivity] Failed to auto-load save state: ${e.message}")
        }
    }

    fun displayMultiplayerDialog() {
        val dialog = NetPlayDialog(this)
        dialog.show()
    }

    fun addNetPlayMessages(type: Int, msg: String) {
        NetPlayManager.addNetPlayMessage(type, msg)
    }

    private fun enableFullscreenImmersive() {
        val attributes = window.attributes

        attributes.layoutInDisplayCutoutMode =
            if (CitraSettings.activeSettings.get(BooleanSetting.EXPAND_TO_CUTOUT_AREA)) {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            } else {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER
            }

        window.attributes = attributes

        WindowCompat.setDecorFitsSystemWindows(window, false)

        WindowInsetsControllerCompat(window, window.decorView).let { controller ->
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    fun applyOrientationSettings() {
        requestedOrientation = CitraSettings.activeSettings.get(IntSetting.ORIENTATION_OPTION)
    }

    // Gets button presses
    @Suppress("DEPRECATION")
    @SuppressLint("GestureBackNavigation")
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        // TODO: Move this check into native code - prevents crash if input pressed before starting emulation
        if (!NativeLibrary.isRunning()) {
            return false
        }

        if (emulationFragment.isDrawerOpen()) {
            return super.dispatchKeyEvent(event)
        }

        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                // On some devices, the back gesture / button press is not intercepted by androidx
                // and fails to open the emulation menu. So we're stuck running deprecated code to
                // cover for either a fault on androidx's side or in OEM skins (MIUI at least)

                if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                    // If the hotkey is pressed, we don't want to open the drawer
                    if (!gamepadEventHandler.hotkeyIsPressed) {
                        onBackPressed()
                        return true
                    }
                }
                return gamepadEventHandler.handleKeyPress(event)
            }

            KeyEvent.ACTION_UP -> {
                return gamepadEventHandler.handleKeyRelease(event)
            }

            else -> {
                return false
            }
        }
    }

    private fun onAmiiboSelected(selectedFile: String) {
        val success = NativeLibrary.loadAmiibo(selectedFile)
        if (!success) {
            Log.error("[EmulationActivity] Failed to load Amiibo file: $selectedFile")
            MessageDialogFragment.newInstance(
                R.string.amiibo_load_error,
                R.string.amiibo_load_error_message
            ).show(supportFragmentManager, MessageDialogFragment.TAG)
        }
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        // TODO: Move this check into native code - prevents crash if input pressed before starting emulation
        if (!NativeLibrary.isRunning() ||
            (event.source and InputDevice.SOURCE_CLASS_JOYSTICK == 0) ||
            emulationFragment.isDrawerOpen()
        ) {
            return super.dispatchGenericMotionEvent(event)
        }

        return gamepadEventHandler.handleMotionEvent(event)
    }

    class SaveBinContract : ActivityResultContract<String, Intent?>() {
        override fun createIntent(context: Context, input: String): Intent {
            return Intent(Intent.ACTION_CREATE_DOCUMENT)
                .setType("application/octet-stream")
                .putExtra(Intent.EXTRA_TITLE, input)
        }

        override fun parseResult(resultCode: Int, intent: Intent?): Intent? = intent
    }

    var amiiboId = ""

    val amiiboSaver = registerForActivityResult(
        SaveBinContract()
    ) { result: Intent? ->
        if (result == null) {
            return@registerForActivityResult
        }

        val uri = result.data ?: return@registerForActivityResult

        android.util.Log.e("Amiibo", "Save file $uri")

        FileUtil.deleteDocument(uri.toString())
        var nativePath = "!" + NativeLibrary.getNativePath(uri)

        if(!nativePath.endsWith(".bin")){
            nativePath = "$nativePath.bin"
        }

        runCatching {
            NativeLibrary.deleteDocument(nativePath)
        }

        val ret = NativeLibrary.makeAmiibo(amiiboId, nativePath)

        if(ret){
            Toast.makeText(applicationContext, "Amiibo File Success", Toast.LENGTH_LONG)
                .show()
        }else{
            Toast.makeText(applicationContext, "Amiibo File Failure", Toast.LENGTH_LONG)
                .show()
        }
    }

    val openAmiiboFileLauncher =
        registerForActivityResult(OpenFileResultContract()) { result: Intent? ->
            if (result == null) return@registerForActivityResult
            val selectedFiles = FileBrowserHelper.getSelectedFiles(
                result,
                applicationContext,
                listOf<String>("bin")
            ) ?: return@registerForActivityResult
            if (BuildUtil.isGooglePlayBuild) {
                onAmiiboSelected(selectedFiles[0])
            } else {
                val fileUri = selectedFiles[0].toUri()
                val nativePath = "!" + NativeLibrary.getNativePath(fileUri)
                onAmiiboSelected(nativePath)
            }
        }

    val openImageLauncher =
        registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { result: Uri? ->
            if (result == null) {
                return@registerForActivityResult
            }

            onFilePickerResult(result.toString())
        }

    companion object {
        private var instance: EmulationActivity? = null
        var processGame: Game? = null

        // Peak HDR headroom for the LCD shader: its bright-phase modulation tops out at ~1.33x
        // SDR white (17/16 * 5/4), so request exactly that much extended range.
        private const val LCD_PEAK_HEADROOM = 1.33f

        // Upper bound for a blocking auto-save. Writing a state can take ~2 s for larger games;
        // if this runs out while pausing, the paused emulation thread still finishes the save.
        private const val AUTO_SAVE_TIMEOUT_MS = 4500

        // Upper bound for waiting on the startup save-state load before unlocking rotation.
        private const val AUTO_LOAD_WAIT_TIMEOUT_MS = 20_000L

        fun isRunning(): Boolean = instance?.isEmulationRunning ?: false
    }
}
