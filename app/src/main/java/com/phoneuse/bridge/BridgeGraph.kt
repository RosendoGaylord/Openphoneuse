package com.phoneuse.bridge

import android.content.Context
import com.phoneuse.bridge.shizuku.ShizukuManager

/**
 * Lazy container for the experimental ChatGPT Android Communication Bridge (Phase 1 + Phase 2).
 * Kept isolated from [com.phoneuse.app.AppGraph] so existing Luimas workflows remain untouched
 * until the user explicitly opens the Bridge screen.
 */
object BridgeGraph {
    @Volatile
    private var initialized = false

    lateinit var prefs: BridgePrefs
        private set
    lateinit var appResolver: BridgeAppResolver
        private set
    lateinit var shizukuManager: ShizukuManager
        private set
    lateinit var accessibilityExecutor: AccessibilityExecutor
        private set
    lateinit var shizukuExecutor: ShizukuExecutor
        private set
    lateinit var visionFallbackExecutor: VisionFallbackExecutor
        private set
    lateinit var securityManager: SecurityManager
        private set
    lateinit var sessionManager: TaskSessionManager
        private set
    lateinit var errorRecoveryManager: ErrorRecoveryManager
        private set
    lateinit var bridge: ChatGPTCommunicationBridge
        private set
    lateinit var nativeInfoBackend: NativeDeviceInfoBackend
        private set
    lateinit var structuredShellBackend: StructuredShellBackend
        private set
    lateinit var actionExecutor: BridgeActionExecutor
        private set
    lateinit var autonomousLoop: AutonomousBridgeLoop
        private set
    lateinit var feedbackManager: ResultFeedbackManager
        private set
    lateinit var prototypeRunner: PrototypeTaskRunner
        private set
    lateinit var freeAiPrefs: com.phoneuse.bridge.freeai.FreeAiPrefs
        private set
    lateinit var freeAiProvider: com.phoneuse.bridge.freeai.FreeAiProvider
        private set
    lateinit var aiProviderRouter: AiProviderRouter
        private set

    fun get(context: Context): BridgeGraph {
        if (!initialized) {
            synchronized(this) {
                if (!initialized) {
                    val app = context.applicationContext
                    prefs = BridgePrefs(app)
                    appResolver = BridgeAppResolver(app)
                    shizukuManager = ShizukuManager(app)
                    accessibilityExecutor = AccessibilityExecutor()
                    shizukuExecutor = ShizukuExecutor(shizukuManager)
                    visionFallbackExecutor = VisionFallbackExecutor(accessibilityExecutor, shizukuExecutor)
                    securityManager = SecurityManager()
                    sessionManager = TaskSessionManager()
                    errorRecoveryManager = ErrorRecoveryManager()
                    nativeInfoBackend = NativeDeviceInfoBackend(app, appResolver)
                    structuredShellBackend = StructuredShellBackend(shizukuManager)
                    freeAiPrefs = com.phoneuse.bridge.freeai.FreeAiPrefs(app)
                    freeAiProvider = com.phoneuse.bridge.freeai.FreeAiProvider(freeAiPrefs, securityManager = securityManager)
                    aiProviderRouter = AiProviderRouter()
                    bridge = ChatGPTCommunicationBridge(
                        context = app,
                        accessibilityExecutor = accessibilityExecutor,
                        shizukuManager = shizukuManager,
                        shizukuExecutor = shizukuExecutor,
                        visionFallbackExecutor = visionFallbackExecutor,
                        securityManager = securityManager,
                        sessionManager = sessionManager,
                        errorRecoveryManager = errorRecoveryManager,
                        prefs = prefs,
                    )
                    actionExecutor = BridgeActionExecutor(
                        context = app,
                        bridge = bridge,
                        prefs = prefs,
                        appResolver = appResolver,
                        nativeInfo = nativeInfoBackend,
                        structuredShell = structuredShellBackend,
                    )
                    autonomousLoop = AutonomousBridgeLoop(
                        context = app,
                        bridge = bridge,
                        actionExecutor = actionExecutor,
                        prefs = prefs,
                        appResolver = appResolver,
                        freeAiProvider = freeAiProvider,
                        providerRouter = aiProviderRouter,
                    )
                    feedbackManager = ResultFeedbackManager(app)
                    prototypeRunner = PrototypeTaskRunner(bridge, feedbackManager, actionExecutor, autonomousLoop, prefs)
                    initialized = true
                }
            }
        }
        return this
    }
}
