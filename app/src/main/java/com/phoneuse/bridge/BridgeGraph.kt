package com.phoneuse.bridge

import android.content.Context
import com.phoneuse.bridge.shizuku.ShizukuManager

/**
 * Lazy container for the experimental ChatGPT Android Communication Bridge.
 * Kept isolated from [com.phoneuse.app.AppGraph] so existing Luimas workflows remain untouched
 * until the user explicitly opens the Bridge diagnostics screen.
 */
object BridgeGraph {
    @Volatile
    private var initialized = false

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
    lateinit var feedbackManager: ResultFeedbackManager
        private set
    lateinit var prototypeRunner: PrototypeTaskRunner
        private set

    fun get(context: Context): BridgeGraph {
        if (!initialized) {
            synchronized(this) {
                if (!initialized) {
                    val app = context.applicationContext
                    shizukuManager = ShizukuManager(app)
                    accessibilityExecutor = AccessibilityExecutor()
                    shizukuExecutor = ShizukuExecutor(shizukuManager)
                    visionFallbackExecutor = VisionFallbackExecutor(accessibilityExecutor, shizukuExecutor)
                    securityManager = SecurityManager()
                    sessionManager = TaskSessionManager()
                    errorRecoveryManager = ErrorRecoveryManager()
                    bridge = ChatGPTCommunicationBridge(
                        context = app,
                        accessibilityExecutor = accessibilityExecutor,
                        shizukuManager = shizukuManager,
                        shizukuExecutor = shizukuExecutor,
                        visionFallbackExecutor = visionFallbackExecutor,
                        securityManager = securityManager,
                        sessionManager = sessionManager,
                        errorRecoveryManager = errorRecoveryManager,
                    )
                    feedbackManager = ResultFeedbackManager(app)
                    prototypeRunner = PrototypeTaskRunner(bridge, feedbackManager)
                    initialized = true
                }
            }
        }
        return this
    }
}
