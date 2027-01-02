package com.phoneuse.ui.settings

import com.phoneuse.voice.SpeechReports
import com.phoneuse.voice.SpeechInfo
import com.phoneuse.voice.checkVoicePack
import com.phoneuse.voice.speechLanguageTag
import com.phoneuse.voice.speechLocale
import com.phoneuse.understand.UnderstandScheduler
import com.phoneuse.understand.UnderstandText
import com.phoneuse.i18n.tr
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.imePadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.graphics.Color
import com.phoneuse.app.ControlSpeed
import com.phoneuse.app.FontSize
import com.phoneuse.app.QuietHours
import com.phoneuse.app.ScreenContent
import com.phoneuse.app.UnfoldedLayout
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.phoneuse.BuildConfig
import com.phoneuse.agent.AnswerLength
import com.phoneuse.agent.Personalization
import com.phoneuse.app.AuthMode
import com.phoneuse.app.ReasoningEffort
import com.phoneuse.app.ModelProviders
import com.phoneuse.app.SettingsStore
import com.phoneuse.app.ThemeMode
import com.phoneuse.ui.chat.DeleteDialog
import com.phoneuse.ui.chat.EFFORT_OPTIONS
import com.phoneuse.ui.chat.FAST_MODE_LABEL
import com.phoneuse.ui.chat.REASONING_EFFORT_LABEL
import com.phoneuse.ui.chat.modelDisplayName
import com.phoneuse.ui.theme.ButtonKind
import com.phoneuse.ui.theme.IconBtn
import com.phoneuse.ui.theme.MonoStyle
import com.phoneuse.ui.theme.PlexSans
import com.phoneuse.ui.theme.PuButton
import com.phoneuse.ui.theme.PuIcons
import com.phoneuse.ui.theme.PuRadio
import com.phoneuse.ui.theme.PuSwitch
import com.phoneuse.ui.theme.Segmented
import com.phoneuse.ui.theme.pu
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient

/** Who the app talks to the model as. */
data class AccountInfo(
    val mode: AuthMode = AuthMode.CHATGPT,
    val chatGptSignedIn: Boolean = false,
    val email: String? = null,
    val hasApiKey: Boolean = false,
    /** The sign-in was granted the ChatGPT plan's scope; without it it is only an identity. */
    val planEnabled: Boolean = false,
    /** [AuthMode.COMPATIBLE]'s saved server; empty when none. */
    val compatibleBaseUrl: String = "",
    /** A model is chosen (or the server's one listed model is used); a compatible server has no default. */
    val hasModel: Boolean = true,
) {
    /** The drawer's line under 설정. */
    val summary: String
        get() = when (mode) {
            AuthMode.CHATGPT -> if (chatGptSignedIn) tr("Signed in to ChatGPT", "ChatGPT 로그인됨") + (email?.let { " · $it" } ?: "") else tr("Sign-in needed", "로그인이 필요해요")
            AuthMode.API_KEY -> if (hasApiKey) tr("Using API key", "API 키 사용 중") else tr("Enter an API key", "API 키를 넣어 주세요")
            AuthMode.CLAUDE, AuthMode.GROK, AuthMode.GEMINI -> ModelProviders.label(mode) + " · " +
                if (hasApiKey) tr("Using API key", "API 키 사용 중") else tr("Enter an API key", "API 키를 넣어 주세요")
            AuthMode.COMPATIBLE -> ModelProviders.label(mode) + " · " + when {
                compatibleBaseUrl.isBlank() -> tr("Enter the server address", "서버 주소를 넣어 주세요")
                !hasModel -> tr("Choose a model", "모델을 골라 주세요")
                else -> com.phoneuse.app.CompatibleEndpoints.displayHost(compatibleBaseUrl)
            }
        }
}

val THEME_OPTIONS get() = listOf(ThemeMode.SYSTEM to tr("Follow system", "시스템 따라"), ThemeMode.LIGHT to tr("Light", "라이트"), ThemeMode.DARK to tr("Dark", "다크"))

/**
 * The Settings board, limited to what works today: account, AI, phone permissions, phone-control locks,
 * theme, delete all conversations, version. [resumeTick] changes whenever the activity resumes, so
 * permission states are re-read after returning from system settings.
 */
@Composable
fun SettingsScreen(
    settings: SettingsStore,
    http: OkHttpClient,
    account: AccountInfo,
    model: String,
    fast: Boolean,
    effort: ReasoningEffort,
    theme: ThemeMode,
    resumeTick: Int,
    webSearch: Boolean,
    memory: MemorySettings,
    onAccountChanged: () -> Unit,
    onOpenModelSheet: () -> Unit,
    onOpenUsage: () -> Unit,
    onOpenMemory: () -> Unit,
    /** Wipes everything; returns the line to show (what failed, if anything). */
    onDeleteAll: suspend () -> String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    /** Board Connectors; [connectorsSummary] is its sub line (what is connected). */
    onOpenConnectors: () -> Unit = {},
    connectorsSummary: String = "",
    /** Board Digest (알림 요약). */
    onOpenDigest: () -> Unit = {},
    /** Board NudgeSettings (알아서 챙기기). */
    onOpenNudges: () -> Unit = {},
    /** Experimental ChatGPT Android communication bridge & Shizuku backend. */
    onOpenChatGptBridge: (() -> Unit)? = null,
    /** Full-duplex Gemini Live Audio + Cartesia + 3D companion screen (separate from turn-based voice). */
    onOpenGeminiLive: (() -> Unit)? = null,
    /** Phase D hub: On-device LiteRT-LM, keyless Knowledge Lookup, Offline Lessons & Holo HUD. */
    onOpenLocalTools: (() -> Unit)? = null,
    /** "대화 내보내기": writes the JSON to Downloads and returns the file name; throws when it could not. */
    onExport: suspend () -> String = { error("export unavailable") },
    /** How many conversations a retention of this many days would delete right now (asked before shortening). */
    countExpired: suspend (Int) -> Int = { 0 },
) {
    val c = pu
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var permissions by remember { mutableStateOf(Permissions.check(context)) }
    LaunchedEffect(resumeTick) { permissions = Permissions.check(context) }
    val taskMemory = remember(context) { com.phoneuse.taskmemory.LocalTaskMemory(context) }
    var taskRows by remember(taskMemory) { mutableStateOf(taskMemory.rows()) }
    var showTasks by remember { mutableStateOf(false) }
    androidx.compose.runtime.DisposableEffect(taskMemory) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, _ ->
            taskRows = taskMemory.rows()
        }
        taskMemory.observe(listener)
        taskRows = taskMemory.rows()
        onDispose { taskMemory.stopObserving(listener) }
    }
    val voiceOptions = remember(context) { context.getSharedPreferences("voice_options", android.content.Context.MODE_PRIVATE) }
    var rate by remember { mutableStateOf(voiceOptions.getFloat("rate", 1f)) }
    var pitch by remember { mutableStateOf(voiceOptions.getFloat("pitch", 1f)) }
    var interactive by remember { mutableStateOf(voiceOptions.getBoolean("interactive", true)) }
    var recognitionOpen by rememberSaveable { mutableStateOf(false) }
    var deviceOnly by remember { mutableStateOf(voiceOptions.getBoolean(SpeechReports.DEVICE_ONLY, false)) }
    var handsFree by rememberSaveable { mutableStateOf(false) }
    var voiceStudio by rememberSaveable { mutableStateOf(false) }
    var themeDialog by remember { mutableStateOf(false) }
    var deleteAllDialog by remember { mutableStateOf(false) }
    var styleDialog by remember { mutableStateOf(false) }
    var aboutDialog by remember { mutableStateOf(false) }
    var choice by rememberSaveable { mutableStateOf<Choice?>(null) }
    var phoneIndexOpen by rememberSaveable { mutableStateOf(false) }
    val phoneCatalog by com.phoneuse.taskmemory.PhoneIndex.catalog.collectAsState()
    val scanFailed by com.phoneuse.taskmemory.PhoneIndex.error.collectAsState()
    var permissionsOpen by rememberSaveable { mutableStateOf(false) }
    var licensesOpen by rememberSaveable { mutableStateOf(false) }
    var exporting by remember { mutableStateOf(false) }
    // A shorter retention that would delete conversations at once: (days, how many) until confirmed.
    var shorten by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    val modelAuto by settings.modelAuto.collectAsState(true)
    val retention by settings.retentionDays.collectAsState(0)
    val confirmSend by settings.confirmSend.collectAsState(true)
    val twoStepPayments by settings.twoStepPayments.collectAsState(false)
    val twoStepPasswords by settings.twoStepPasswords.collectAsState(false)
    val twoStepDelete by settings.twoStepDelete.collectAsState(false)
    val riskJudge by settings.riskJudge.collectAsState(true)
    val understand by settings.understandNotifications.collectAsState(true)
    val assistAction by settings.assistAction.collectAsState(SettingsStore.DEFAULT_ASSIST_ACTION)
    val speed by settings.controlSpeed.collectAsState(ControlSpeed.NORMAL)
    val summaryMinute by settings.summaryMinute.collectAsState(SettingsStore.DEFAULT_SUMMARY_MINUTE)
    val quiet by settings.quietHours.collectAsState(QuietHours())
    val fontSize by settings.fontSize.collectAsState(FontSize.DEFAULT)
    val unfolded by settings.unfoldedLayout.collectAsState(UnfoldedLayout.SIDE_BY_SIDE)
    val voice by settings.voiceLanguage.collectAsState(SettingsStore.DEFAULT_VOICE_LANGUAGE)
    val deviceLocale = LocalConfiguration.current.locales[0] ?: java.util.Locale.ROOT
    val selectedVoiceTag = speechLanguageTag(voice, deviceLocale)
    val dictationWait by settings.dictationWaitSeconds.collectAsState(SettingsStore.DEFAULT_DICTATION_WAIT_SECONDS)
    val readAloud by settings.readAloud.collectAsState(false)
    val screenContent by settings.screenContent.collectAsState(ScreenContent.ALL)

    if (phoneIndexOpen) PhoneIndexDialog(resumeTick) { phoneIndexOpen = false }
    if (permissionsOpen) {
        BackHandler { permissionsOpen = false }
        PermissionsPage(permissions, onBack = { permissionsOpen = false }, modifier = modifier)
        return
    }
    if (licensesOpen) {
        BackHandler { licensesOpen = false }
        LicensesPage(onBack = { licensesOpen = false }, modifier = modifier)
        return
    }

    Column(
        modifier
            .fillMaxSize()
            .background(c.pageWash)
            .windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars).only(WindowInsetsSides.Bottom)),
    ) {
        Row(
            Modifier.fillMaxWidth().height(56.dp).padding(start = 6.dp, end = 6.dp, top = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconBtn(PuIcons.Back, tr("Back", "뒤로"), onBack)
            Text(tr("Settings", "설정"), Modifier.weight(1f), fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = c.text, textAlign = TextAlign.Center)
            Spacer(Modifier.width(44.dp))
        }

        Column(
            Modifier
                .weight(1f)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 24.dp),
        ) {
            AccountCard(settings, http, account, scope = scope, onAccountChanged = onAccountChanged, onOpenUsage = onOpenUsage)

            Section("AI", PuIcons.Bolt)
            Group {
                // An OpenAI-compatible server has no default to follow: until one is picked there is nothing to show.
                val modelValue = when {
                    model.isBlank() -> tr("Choose", "골라 주세요")
                    modelAuto && account.mode != AuthMode.COMPATIBLE -> tr("Auto · ", "자동 · ") + modelDisplayName(model)
                    else -> modelDisplayName(model)
                }
                ValueRow(PuIcons.Bolt, tr("Default model", "기본 모델"), modelValue, onClick = onOpenModelSheet, first = true)
                if (ModelProviders.supportsFast(account.mode)) SwitchRow(PuIcons.Plane, FAST_MODE_LABEL, tr("Faster answers, uses your plan or credits faster", "답이 빨라지고 요금제나 크레딧을 더 빨리 써요"), fast) { v -> scope.launch { settings.setFastMode(v) } }
                ValueRow(PuIcons.Step, REASONING_EFFORT_LABEL, EFFORT_OPTIONS.first { it.first == effort }.second, onClick = onOpenModelSheet)
                SwitchRow(PuIcons.Search, tr("Web search", "웹 검색"), tr("Looks things up on the web when needed and shows sources", "필요하면 웹에서 찾아보고 출처를 보여줘요"), webSearch) { v -> scope.launch { settings.setWebSearch(v) } }
                SubRow(PuIcons.Lines, tr("Tone and name", "말투와 호칭"), styleSummary(memory.personalization), onClick = { styleDialog = true })
                SubRow(PuIcons.Card,
                    tr("Tell me about you", "나에 대해 알려주기"),
                    memory.personalization.about.trim().ifEmpty { tr("Job, where you live, interests", "직업, 사는 곳, 관심사") },
                    onClick = { aboutDialog = true },
                )
                if (onOpenGeminiLive != null) {
                    SubRow(
                        PuIcons.Mic,
                        "Gemini Live Duplex Voice (Beta)",
                        "Real-time duplex voice, Deepgram TTS & 6 companions.",
                        onClick = onOpenGeminiLive,
                    )
                }
                if (onOpenLocalTools != null) {
                    SubRow(
                        PuIcons.Bolt,
                        "Offline AI, Knowledge & Holo HUD",
                        "LiteRT-LM models, keyless search & offline flashcards.",
                        onClick = onOpenLocalTools,
                    )
                }
                if (onOpenChatGptBridge != null) {
                    SubRow(
                        PuIcons.Screen,
                        "ChatGPT Bridge (Experimental)",
                        "Official ChatGPT app bridge & Shizuku backend.",
                        onClick = onOpenChatGptBridge,
                    )
                }
            }

            Section(tr("Phone control", "폰 조작"), PuIcons.Phone)
            Group {
                SwitchRow(PuIcons.Card,
                    "Payments & transfers (AI 2-step)",
                    if (twoStepPayments) "On: AI asks Yes/No, then Final Confirm before paying." else "Off: Always asks before payments and transfers.",
                    twoStepPayments,
                    first = true,
                ) { v -> scope.launch { settings.setTwoStepPayments(v) } }
                SwitchRow(PuIcons.Lock,
                    "Passwords & PINs (AI 2-step)",
                    if (twoStepPasswords) "On: AI asks Yes/No, then Final Confirm before entering passwords." else "Off: You enter passwords yourself.",
                    twoStepPasswords,
                ) { v -> scope.launch { settings.setTwoStepPasswords(v) } }
                SwitchRow(PuIcons.Trash,
                    "Deleting items (AI 2-step)",
                    if (twoStepDelete) "On: AI asks Yes/No, then Final Confirm before deleting." else "Off: Always asks before deleting.",
                    twoStepDelete,
                ) { v -> scope.launch { settings.setTwoStepDelete(v) } }
                SwitchRow(PuIcons.Send,
                    tr("Confirm before sending messages", "메시지 보내기 전 확인"),
                    tr("Asks before sending messages or mail, calling, posting, or changing alarms and wallpaper. A call, alarm or timer you asked for yourself, or a text you dictated word for word, goes ahead without asking. Off: still confirms in tasks that read SMS or outside content", "메시지·메일·전화·게시, 알람·배경화면을 바꾸기 전에 물어봐요. 직접 요청한 전화·알람·타이머와 내용까지 그대로 불러 준 문자는 묻지 않고 진행해요. 꺼도 문자(SMS)나 외부 내용을 읽은 작업에서는 확인해요"),
                    confirmSend,
                ) { v -> scope.launch { settings.setConfirmSend(v) } }
                SwitchRow(PuIcons.Lock,
                    tr("AI safety check", "AI 안전 검사"),
                    tr("The AI judges from the screen whether a step pays, sends or deletes, and asks you then. Off: keyword checks only", "AI가 조작하면서 화면을 보고 결제·전송·삭제인지 직접 판단해 그때 확인을 받아요. 끄면 키워드 검사만 해요"),
                    riskJudge,
                ) { v -> scope.launch { settings.setRiskJudge(v) } }
                ValueRow(PuIcons.Phone, tr("Press and hold side button", "측면 버튼 길게 누르기"), label(ASSIST_LABELS, assistAction), onClick = { choice = Choice.ASSIST })
                ValueRow(PuIcons.Bolt, tr("Control speed", "조작 속도"), label(SPEED_LABELS, speed), onClick = { choice = Choice.SPEED })
                val cursorPrefs = remember(context) { com.phoneuse.livevoice.LiveVoicePrefs(context) }
                var aiCursorEnabled by remember { mutableStateOf(cursorPrefs.showAiMouseCursor) }
                SwitchRow(
                    PuIcons.Screen,
                    "AI mouse pointer",
                    "Animated cursor arrow with click ripple during taps & swipes",
                    aiCursorEnabled,
                ) { enabled ->
                    aiCursorEnabled = enabled
                    com.phoneuse.overlay.LuimasCursorManager.setEnabled(context, enabled)
                }
            }

            Section("Voice and speech", PuIcons.Mic)
            Group {
                ValueRow(PuIcons.Mic, tr("Speak by voice", "음성으로 말하기"), label(VOICE_LABELS, voice), onClick = { choice = Choice.VOICE }, first = true)
                val tinyCodes = com.phoneuse.tinyasr.TinyAsrPrefs.installedCodes(context)
                val tinyOn = com.phoneuse.tinyasr.TinyAsrPrefs.isEnabled(context) && tinyCodes.isNotEmpty()
                SubRow(PuIcons.Mic, "Speech recognition",
                    speechLocale(selectedVoiceTag) +
                        (if (deviceOnly) " · On-device only" else " · Automatic") +
                        (if (tinyOn) " · TinyASR (${tinyCodes.sorted().joinToString("/")})" else ""),
                    onClick = { recognitionOpen = true })
                ValueRow(PuIcons.Calendar, tr("Dictation wait time", "받아쓰기 대기 시간"), label(DICTATION_WAIT_LABELS, dictationWait), onClick = { choice = Choice.DICTATION_WAIT })
                ValueRow(PuIcons.Bolt, "Speech speed", rate.toString() + "×", onClick = {
                    rate = when (rate) { 1f -> 1.15f; 1.15f -> 1.3f; 1.3f -> .85f; else -> 1f }
                    voiceOptions.edit().putFloat("rate", rate).apply()
                })
                ValueRow(PuIcons.Lines, "Voice pitch", pitch.toString() + "×", onClick = {
                    pitch = when (pitch) { 1f -> 1.1f; 1.1f -> 1.2f; 1.2f -> .9f; else -> 1f }
                    voiceOptions.edit().putFloat("pitch", pitch).apply()
                })
                SubRow(PuIcons.Mic, "Voice Studio", "System voice or optional offline natural voices", onClick = { voiceStudio = true })
                val homeLivePrefs = remember(context) { com.phoneuse.livevoice.LiveVoicePrefs(context) }
                var homeGeminiLive by remember { mutableStateOf(homeLivePrefs.useGeminiLiveForHomeVoice) }
                SwitchRow(
                    PuIcons.Mic,
                    "Use Gemini Live for Start voice",
                    "Launches gemini-3.8-live & Deepgram hybrid from Home (OFF = Classic voice)",
                    homeGeminiLive,
                ) { enabled ->
                    homeGeminiLive = enabled
                    homeLivePrefs.useGeminiLiveForHomeVoice = enabled
                }
                SubRow(PuIcons.Mic, "Hands-free", "Wake name, voice controls and helper", onClick = { handsFree = true })
                com.phoneuse.voice.AlarmVoiceSetting { enabled, change ->
                    SwitchRow(PuIcons.Check, tr("Voice approval for alarms", "알람 음성 승인"),
                        tr("Say “approve alarm” or “cancel” offline on speaker.",
                            "알람을 읽고 5초간 ‘알람 승인’ 또는 ‘취소’를 들어요."), enabled, onChange = change)
                }
                com.phoneuse.voice.AlarmVoiceSetting(key = "workflow") { enabled, change ->
                    SwitchRow(PuIcons.Mic, "Voice approval for email and AI help",
                        "Say confirm email, approve help, or cancel offline.",
                        enabled, onChange = change)
                }
                SwitchRow(PuIcons.Mic, tr("Read answers aloud", "답 소리 내어 읽기"), tr("Reads the answer when a task finishes", "작업이 끝나면 답을 읽어 줘요"), readAloud) { v -> scope.launch { settings.setReadAloud(v) } }
            }

            Section("Display", PuIcons.Screen)
            Group {
                ValueRow(PuIcons.Screen, tr("Theme", "테마"), THEME_OPTIONS.first { it.first == theme }.second, onClick = { themeDialog = true }, first = true)
                ValueRow(PuIcons.Lines, tr("Text size", "글자 크기"), label(FONT_LABELS, fontSize), onClick = { choice = Choice.FONT })
                ValueRow(PuIcons.Expand, tr("On the unfolded screen", "펼친 화면에서"), label(UNFOLDED_LABELS, unfolded), onClick = { choice = Choice.UNFOLDED })
                val displayLivePrefs = remember(context) { com.phoneuse.livevoice.LiveVoicePrefs(context) }
                LaunchedEffect(context) { com.phoneuse.livevoice.LiveVoicePrefs.syncCoreConfig(context) }
                val coreCfg by com.phoneuse.livevoice.LiveVoicePrefs.coreConfigFlow.collectAsState()
                ValueRow(
                    PuIcons.Screen,
                    "Voice core style",
                    if (coreCfg.model == "ember") "Aether Ember" else "Aether Prism",
                    onClick = {
                        val next = if (coreCfg.model == "ember") "prism" else "ember"
                        displayLivePrefs.aetherCoreModel = next
                        displayLivePrefs.companionId = "aether_$next"
                    },
                )
                var floatingCompanion by remember { mutableStateOf(displayLivePrefs.floatingCompanionEnabled) }
                SwitchRow(
                    PuIcons.Screen,
                    "Floating 3D companion bubble",
                    "Floating Aether Core energy orb over other apps (hold to hide)",
                    floatingCompanion,
                ) { enabled ->
                    floatingCompanion = enabled
                    com.phoneuse.overlay.FloatingCompanionManager.setEnabled(context, enabled)
                }
                SwitchRow(
                    PuIcons.Screen,
                    "Interactive voice robot",
                    "Tap to return, drag to move, hold to end voice. Applies when the robot next appears.",
                    interactive,
                ) { enabled ->
                    interactive = enabled
                    voiceOptions.edit().putBoolean("interactive", enabled).apply()
                }
                CoreControlsCard(
                    cfg = coreCfg,
                    onSpeed = { displayLivePrefs.coreRotationSpeed = it },
                    onBloom = { displayLivePrefs.coreBloomIntensity = it },
                    onParticle = { displayLivePrefs.coreParticleIntensity = it },
                    onSensitivity = { displayLivePrefs.coreMicSensitivity = it },
                    onPreset = { displayLivePrefs.coreSpectralPreset = it },
                    onReset = { displayLivePrefs.resetCoreDefaults() },
                )
            }

            Section(tr("Memory and history", "기억과 기록"), PuIcons.Folder)
            Group {
                SubRow(PuIcons.Folder,
                    tr("Manage memory", "메모리 관리"),
                    if (memory.enabled) tr("${memory.count} things remembered", "기억하고 있는 것 ${memory.count}개") else tr("Off · ${memory.count} things remembered", "꺼짐 · 기억하고 있는 것 ${memory.count}개"),
                    onClick = onOpenMemory,
                    first = true,
                )
                SubRow(PuIcons.Copy,
                    tr("Local task memory", "기기 작업 기억"),
                    tr("${taskRows.size} saved commands", "저장된 명령 ${taskRows.size}개"),
                    onClick = { showTasks = true },
                )
                SubRow(PuIcons.Lines, "Forget app suggestions", "Clear learned app choices for multi-step tasks.", onClick = {
                    context.getSharedPreferences("workflow_apps", android.content.Context.MODE_PRIVATE).edit().clear().apply()
                    Toast.makeText(context, "App suggestions cleared", Toast.LENGTH_SHORT).show()
                })
                SwitchRow(PuIcons.Folder, tr("Use memory", "기억 사용"), tr("Uses what it remembered when answering", "답할 때 기억해 둔 것을 참고해요"), memory.enabled) { v -> scope.launch { settings.setMemoryEnabled(v) } }
                SwitchRow(PuIcons.Check,
                    tr("Remember from chats automatically", "대화에서 자동으로 기억"),
                    tr("Saves new things you share, like family, places and tastes", "가족, 장소, 취향처럼 새로 알려준 것을 저장해요"),
                    memory.autoRemember,
                    enabled = memory.enabled,
                ) { v -> scope.launch { settings.setAutoRemember(v) } }
                ValueRow(PuIcons.Calendar, tr("Keep chat history", "대화 기록 보관"), label(RETENTION_LABELS, retention), onClick = { choice = Choice.RETENTION })
            }

            Section(tr("Connections", "연결"), PuIcons.Route)
            Group {
                SubRow(PuIcons.Route, tr("Connectors", "커넥터"), connectorsSummary.ifEmpty { tr("Google, Notion, MCP servers", "Google, Notion, MCP 서버") }, onClick = onOpenConnectors, first = true)
                val mcpStatus by com.phoneuse.mcpserver.McpServerState.status.collectAsState()
                SwitchRow(
                    PuIcons.Bolt,
                    "Local MCP Server (Loopback)",
                    if (mcpStatus.running) "Running on 127.0.0.1:${mcpStatus.port}" else "Expose phone, OCR & knowledge tools locally (8789–8799)",
                    mcpStatus.running,
                ) { enable ->
                    if (enable) com.phoneuse.mcpserver.McpService.start(context)
                    else com.phoneuse.mcpserver.McpService.stop(context)
                }
                SubRow(
                    PuIcons.Copy,
                    "Copy MCP Bearer token",
                    if (mcpStatus.running) "http://127.0.0.1:${mcpStatus.port}/mcp" else "Tap to copy token for AntiGem / Claude Code",
                    onClick = {
                        val token = com.phoneuse.mcpserver.McpService.getOrCreateBearerToken(context)
                        val cm = context.getSystemService(android.content.ClipboardManager::class.java)
                        val clip = android.content.ClipData.newPlainText("Luimas MCP Token", token)
                        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                            clip.description.extras = android.os.PersistableBundle().apply {
                                putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true)
                            }
                        }
                        cm?.setPrimaryClip(clip)
                        Toast.makeText(
                            context,
                            if (mcpStatus.running) "MCP token copied (127.0.0.1:${mcpStatus.port})" else "MCP token copied",
                            Toast.LENGTH_SHORT,
                        ).show()
                    },
                )
                SubRow(PuIcons.Phone, "Phone & apps",
                    if (scanFailed) "Tap to retry scan" else phoneCatalog?.let { "${it.packages.size} apps · Voice names and device features" } ?: "Scanning…",
                    onClick = { phoneIndexOpen = true })
                val missing = permissions.count { !it.granted }
                ValueRow(PuIcons.Shield,
                    tr("Phone permissions", "폰 권한"),
                    if (missing == 0) tr("All allowed", "모두 허용") else tr("$missing needed", "${missing}개 필요"),
                    onClick = { permissionsOpen = true },
                    sub = tr("Accessibility, files, notifications, location", "접근성, 파일, 알림, 위치"),
                    dot = if (missing == 0) c.success else c.accentText,
                )
            }

            Section(tr("Notifications and routines", "알림과 루틴"), PuIcons.Calendar)
            Group {
                SubRow(PuIcons.Lines, tr("Notification summary", "알림 요약"), tr("Sorts incoming notifications into replies, money and parcels", "받은 알림을 답장 필요 · 돈 · 택배로 묶어 봐요"), onClick = onOpenDigest, first = true)
                SubRow(PuIcons.Question, tr("Proactive help", "알아서 챙기기"), tr("Tells you before you ask · briefing, leaving, replies, anniversaries", "물어보기 전에 먼저 알려줘요 · 브리핑, 출발, 답장, 기념일"), onClick = onOpenNudges)
                ValueRow(PuIcons.Calendar, tr("Daily summary", "오늘 요약 받기"), summaryLabel(summaryMinute), onClick = { choice = Choice.SUMMARY }, mono = summaryMinute >= 0)
                ValueRow(PuIcons.Alert, tr("Quiet hours", "방해하지 않는 시간"), quietLabel(quiet), onClick = { choice = Choice.QUIET }, mono = quiet.on)
            }

            Section(tr("Privacy", "개인정보"), PuIcons.Shield)
            Group {
                ValueRow(PuIcons.Screen, tr("Screen content sent to the model", "모델에 보내는 화면 내용"), label(SCREEN_LABELS, screenContent), onClick = { choice = Choice.SCREEN }, first = true)
                SwitchRow(PuIcons.Shield, UnderstandText.TITLE, UnderstandText.subtitle(account.mode), understand) { v ->
                    scope.launch { UnderstandScheduler.setEnabled(context, v) }
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 58.dp)
                        .clickable(role = Role.Button, enabled = !exporting) {
                            exporting = true
                            scope.launch {
                                val message = try {
                                    tr("Saved to Downloads · ${onExport()}", "다운로드 폴더에 저장했어요 · ${onExport()}")
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    tr("Couldn't export", "내보내지 못했어요")
                                } finally {
                                    exporting = false
                                }
                                Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                            }
                        }
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(tr("Export chats", "대화 내보내기"), Modifier.weight(1f), fontSize = 15.sp, color = c.text)
                    Text(if (exporting) tr("Saving…", "저장 중…") else "JSON ›", fontSize = 13.5.sp, color = c.textSub)
                }
                RowDivider(false)
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 58.dp)
                        .clickable(role = Role.Button) { deleteAllDialog = true }
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(tr("Delete all chats and memory", "모든 대화와 기억 삭제"), fontSize = 15.sp, color = c.danger)
                }
            }

            Section(tr("About", "정보"), PuIcons.Question)
            Group {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 58.dp).padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(tr("Version", "버전"), Modifier.weight(1f), fontSize = 15.sp, color = c.text)
                    Text(BuildConfig.VERSION_NAME, style = MonoStyle, fontSize = 13.5.sp, color = c.textSub)
                }
                SubRow(PuIcons.Bolt, "Check for updates", "Check GitHub Releases for a newer Luimas APK", onClick = {
                    scope.launch {
                        val update = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            com.phoneuse.updater.AppUpdateChecker.checkForUpdate(context, force = true)
                        }
                        if (update != null) {
                            Toast.makeText(context, "Update available: ${update.versionTag}", Toast.LENGTH_LONG).show()
                            com.phoneuse.updater.AppUpdateChecker.openDownload(context, update)
                        } else {
                            Toast.makeText(context, "You're on the latest version (${BuildConfig.VERSION_NAME})", Toast.LENGTH_SHORT).show()
                        }
                    }
                })
                SubRow(PuIcons.File, tr("Open-source licenses", "오픈소스 라이선스"), tr("Libraries bundled in this app", "이 앱에 들어 있는 라이브러리"), onClick = { licensesOpen = true })
            }
        }
    }

    if (showTasks) {
        var editing by remember { mutableStateOf<com.phoneuse.taskmemory.LocalTaskMemory.Row?>(null) }
        var alias by remember { mutableStateOf("") }
        var invalid by remember { mutableStateOf(false) }
        var deleting by remember { mutableStateOf(false) }
        val selected = editing
        AlertDialog(
            onDismissRequest = { if (selected == null) showTasks = false else editing = null },
            containerColor = c.surface,
            title = { Text(if (deleting && selected != null) "Forget task?" else "Local task memory", color = c.text) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    if (selected != null) {
                        Text(selected.title, color = c.text)
                        if (!deleting) {
                            androidx.compose.material3.OutlinedTextField(
                                value = alias, onValueChange = { alias = it; invalid = false },
                                label = { Text("Shortcut name") }, singleLine = true, isError = invalid,
                            )
                            Text(if (invalid) "Use a unique name with 2–36 letters, spaces or digits."
                                else "Say “Run " + alias.ifBlank { "night mode" } + "”. Clear the name to remove the shortcut.", color = c.text)
                        }
                    } else {
                        if (taskRows.isEmpty()) Text("No verified commands saved yet.", color = c.text)
                        for (row in taskRows) {
                            val plan = row.id.startsWith("plan:")
                            Text(row.alias?.let { "Run $it" } ?: row.title, color = c.text, fontSize = 16.sp)
                            if (row.alias != null) Text(row.title, color = c.text, fontSize = 13.sp)
                            Text("Verified ×${row.count}" + when {
                                plan -> " · Stopped ×${row.failures}"
                                row.failures > 0 -> " · Unverified ×${row.failures}"
                                else -> ""
                            }, color = c.text, fontSize = 13.sp)
                            Row {
                                if (plan) TextButton(onClick = {
                                    editing = row; deleting = false; alias = row.alias.orEmpty(); invalid = false
                                }) { Text("Name shortcut", color = c.accentText) }
                                TextButton(onClick = { editing = row; deleting = true }) { Text("Forget", color = c.danger) }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    when {
                        selected == null -> showTasks = false
                        deleting -> { taskMemory.remove(selected); editing = null }
                        taskMemory.rename(selected, alias) -> editing = null
                        else -> invalid = true
                    }
                }) { Text(if (selected == null) "Close" else if (deleting) "Forget" else "Save", color = c.text) }
            },
            dismissButton = {
                if (selected != null) TextButton(onClick = { editing = null }) { Text("Cancel", color = c.text) }
            },
        )
    }
    if (recognitionOpen) RecognitionDialog(
        selected = selectedVoiceTag, deviceOnly = deviceOnly,
        onMode = {
            deviceOnly = it
            voiceOptions.edit().putBoolean(SpeechReports.DEVICE_ONLY, it).apply()
        },
        changeLanguage = { recognitionOpen = false; choice = Choice.VOICE },
        close = { recognitionOpen = false },
    )
    if (handsFree) HandsFreeDialog { handsFree = false }
    if (voiceStudio) com.phoneuse.voice.VoiceStudioDialog { voiceStudio = false }
    if (themeDialog) {
        AlertDialog(
            onDismissRequest = { themeDialog = false },
            containerColor = c.surface,
            shape = RoundedCornerShape(22.dp),
            title = { Text(tr("Theme", "테마"), fontSize = 18.sp, fontWeight = FontWeight.Bold, color = c.text) },
            text = {
                Column {
                    for ((mode, label) in THEME_OPTIONS) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .selectable(selected = mode == theme, role = Role.RadioButton) {
                                    scope.launch { settings.setThemeMode(mode) }
                                    themeDialog = false
                                }
                                .padding(horizontal = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            PuRadio(mode == theme)
                            Spacer(Modifier.width(12.dp))
                            Text(label, fontSize = 15.sp, color = c.text)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { themeDialog = false }) { Text(tr("Close", "닫기"), color = c.text) }
            },
        )
    }
    choice?.let { open ->
        val close = { choice = null }
        when (open) {
            Choice.RETENTION -> ChoiceDialog(
                tr("Keep chat history", "대화 기록 보관"), RETENTION_LABELS, retention, close,
                note = tr("Chats older than this, counted from the last message, are cleared every day. Deleted chats can't be restored.", "마지막 대화 뒤로 이 기간이 지난 대화는 매일 정리돼요. 지운 대화는 되돌릴 수 없어요."),
            ) { v ->
                scope.launch {
                    val shorter = v > 0 && (retention <= 0 || v < retention)
                    val count = if (shorter) countExpired(v) else 0
                    if (count > 0) shorten = v to count else settings.setRetentionDays(v)
                }
            }
            Choice.ASSIST -> ChoiceDialog(
                tr("Press and hold side button", "측면 버튼 길게 누르기"), ASSIST_LABELS, assistAction, close,
                note = tr("‘Ideas for this screen’ sends the text on screen to a light model, which suggests things to do. Nothing happens before you press.", "‘이 화면으로 할 일’은 지금 화면의 글자를 가벼운 모델에 보내 할 만한 일을 골라 줘요. 누르기 전에는 아무것도 하지 않아요."),
            ) { v -> scope.launch { settings.setAssistAction(v) } }
            Choice.SPEED -> ChoiceDialog(
                tr("Control speed", "조작 속도"), SPEED_LABELS, speed, close,
                note = tr("How long it waits for the screen to change. If it keeps mis-tapping on a slow phone or app, try ‘Slow’.", "화면이 바뀌기를 기다리는 시간이에요. 느린 폰이나 앱에서 자꾸 헛누르면 ‘천천히’로 바꿔 보세요."),
            ) { v -> scope.launch { settings.setControlSpeed(v) } }
            Choice.SUMMARY -> ChoiceDialog(
                tr("Daily summary", "오늘 요약 받기"), SUMMARY_OPTIONS.map { it to summaryLabel(it) }, summaryMinute, close,
                note = tr("Counts the day's notifications as replies, money and parcels.", "하루 동안 온 알림을 답장 필요 · 돈 · 택배로 세어 알려줘요."),
            ) { v -> scope.launch { settings.setSummaryMinute(v) } }
            Choice.QUIET -> ChoiceDialog(
                tr("Quiet hours", "방해하지 않는 시간"), QUIET_OPTIONS.map { it to quietLabel(it) }, if (quiet.on) quiet else QUIET_OPTIONS.first(), close,
                note = tr("During this time, Luimas notifications arrive without sound or vibration.", "이 시간에는 Luimas 알림이 소리와 진동 없이 와요."),
            ) { v -> scope.launch { settings.setQuietHours(v) } }
            Choice.FONT -> ChoiceDialog(tr("Text size", "글자 크기"), FONT_LABELS, fontSize, close) { v -> scope.launch { settings.setFontSize(v) } }
            Choice.UNFOLDED -> ChoiceDialog(tr("On the unfolded screen", "펼친 화면에서"), UNFOLDED_LABELS, unfolded, close) { v -> scope.launch { settings.setUnfoldedLayout(v) } }
            Choice.VOICE -> ChoiceDialog(
                tr("Speak by voice", "음성으로 말하기"), VOICE_LABELS, voice, close,
                note = "Applies to the next voice command. For a fixed language, turn off Automatic speech language in Hands-free.",
            ) { v -> scope.launch { settings.setVoiceLanguage(v) } }
            Choice.DICTATION_WAIT -> ChoiceDialog(
                tr("Dictation wait time", "받아쓰기 대기 시간"), DICTATION_WAIT_LABELS, dictationWait, close,
                note = tr("Sets the pause between phrases for dictation, Talk right away and live voice. Quick commands like flashlight on finish sooner. Unfinished phrases can wait longer.", "받아쓰기, 바로 말하기와 음성 대화에서 말 사이의 대기 시간이에요. 짧은 명령은 더 빨리 끝나고 미완성 문장은 더 기다릴 수 있어요."),
            ) { seconds -> scope.launch { settings.setDictationWaitSeconds(seconds) } }
            Choice.SCREEN -> ChoiceDialog(
                tr("Screen content sent to the model", "모델에 보내는 화면 내용"), SCREEN_LABELS, screenContent, close,
                note = tr("With ‘Text only’, no screenshots are sent, just the text and structure of the screen. Screens made only of images get harder to handle.", "‘글자만’이면 화면 캡처는 보내지 않고 화면의 글자와 구조만 보내요. 그림으로만 된 화면은 다루기 어려워져요."),
            ) { v -> scope.launch { settings.setScreenContent(v) } }
        }
    }
    shorten?.let { (days, count) ->
        AlertDialog(
            onDismissRequest = { shorten = null },
            containerColor = c.surface,
            shape = RoundedCornerShape(22.dp),
            title = { Text(tr("Delete $count chats?", "대화 ${count}개를 지울까요?"), fontSize = 18.sp, fontWeight = FontWeight.Bold, color = c.text) },
            text = {
                Text(
                    tr("Shortening the retention to ‘${label(RETENTION_LABELS, days)}’ deletes $count older chats right away. This can't be undone.", "보관 기간을 ‘${label(RETENTION_LABELS, days)}’로 줄이면 그보다 오래된 대화 ${count}개가 바로 지워져요. 되돌릴 수 없어요."),
                    fontSize = 14.sp, lineHeight = 20.sp, color = c.textSub,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    shorten = null
                    scope.launch { settings.setRetentionDays(days) }
                }) { Text(tr("Delete and change", "지우고 바꾸기"), color = c.danger, fontWeight = FontWeight.SemiBold, fontSize = 15.sp) }
            },
            dismissButton = {
                TextButton(onClick = { shorten = null }) { Text(tr("Cancel", "취소"), color = c.text, fontSize = 15.sp) }
            },
        )
    }
    if (deleteAllDialog) {
        DeleteDialog(
            title = tr("Delete all chats and memory?", "모든 대화와 기억을 지울까요?"),
            body = tr("Saved chats and messages, memories, app tips, 'About me', notification history, routines and usage will all be deleted. ", "저장된 대화와 메시지, 기억, 앱 조작 요령, '나에 대해', 알림 기록, 루틴과 사용량이 전부 지워져요. ") +
                tr("This can't be undone. Sign-ins for connected services stay (you can disconnect them on the Connections screen).", "되돌릴 수 없어요. 연결한 서비스의 로그인은 남아요(연결 화면에서 끊을 수 있어요)."),
            confirm = tr("Delete all", "모두 삭제"),
            onConfirm = {
                deleteAllDialog = false
                scope.launch {
                    val line = onDeleteAll()
                    taskMemory.clear()
                    Toast.makeText(context, line, Toast.LENGTH_SHORT).show()
                }
            },
            onDismiss = { deleteAllDialog = false },
        )
    }
    if (styleDialog) {
        StyleDialog(memory.personalization, onSave = { p -> scope.launch { settings.setPersonalization(p) } }, onDismiss = { styleDialog = false })
    }
    if (aboutDialog) {
        AboutDialog(memory.personalization.about, onSave = { text ->
            scope.launch { settings.setPersonalization(memory.personalization.copy(about = text)) }
        }, onDismiss = { aboutDialog = false })
    }
}

/** What the settings screen shows and changes about memory and personalization. */
data class MemorySettings(
    val enabled: Boolean = true,
    val autoRemember: Boolean = true,
    val count: Int = 0,
    val personalization: Personalization = Personalization(),
)

/** Board Settings' sub line, e.g. "‘지민님’ · 존댓말 · 짧게". */
fun styleSummary(p: Personalization): String =
    listOfNotNull(
        p.callName.trim().takeIf { it.isNotEmpty() }?.let { "‘$it’" },
        if (p.polite) tr("Formal", "존댓말") else tr("Casual", "반말"),
        p.length.label,
    ).joinToString(" · ")

@Composable
private fun SubRow(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, sub: String, onClick: () -> Unit, first: Boolean = false) {
    val c = pu
    RowDivider(first)
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 58.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, Modifier.size(18.dp), tint = c.accentText)
        Spacer(Modifier.width(11.dp))
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = c.text)
            Text(sub, fontSize = 13.sp, lineHeight = 18.sp, color = c.textSub)
        }
        Spacer(Modifier.width(8.dp))
        Icon(PuIcons.ChevronRight, null, Modifier.size(16.dp), tint = c.textSub)
    }
}

@Composable
private fun DialogField(value: String, onChange: (String) -> Unit, placeholder: String, minHeight: Dp, singleLine: Boolean, label: String) {
    val c = pu
    val shape = RoundedCornerShape(14.dp)
    Box(
        Modifier
            .fillMaxWidth()
            .heightIn(min = minHeight)
            .clip(shape)
            .border(1.dp, c.inputBorder, shape)
            .padding(horizontal = 14.dp, vertical = 12.dp),
    ) {
        if (value.isEmpty()) Text(placeholder, fontSize = 15.sp, color = c.textSub)
        BasicTextField(
            value,
            onChange,
            singleLine = singleLine,
            textStyle = TextStyle(fontFamily = PlexSans, fontSize = 15.sp, lineHeight = 22.sp, color = c.text),
            cursorBrush = SolidColor(c.accent),
            modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
        )
    }
}

@Composable
private fun StyleDialog(initial: Personalization, onSave: (Personalization) -> Unit, onDismiss: () -> Unit) {
    val c = pu
    var name by rememberSaveable { mutableStateOf(initial.callName) }
    var polite by rememberSaveable { mutableStateOf(initial.polite) }
    var length by rememberSaveable { mutableStateOf(initial.length) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = c.surface,
        shape = RoundedCornerShape(22.dp),
        title = { Text(tr("Tone and name", "말투와 호칭"), fontSize = 18.sp, fontWeight = FontWeight.Bold, color = c.text) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(tr("Name to call you", "부를 이름"), fontSize = 12.5.sp, fontWeight = FontWeight.Bold, color = c.textSub)
                DialogField(name, { name = it.take(30) }, tr("e.g. Alex", "예: 지민님"), 48.dp, singleLine = true, label = tr("Name to call you", "부를 이름"))
                Text(tr("Tone", "말투"), fontSize = 12.5.sp, fontWeight = FontWeight.Bold, color = c.textSub)
                Segmented(listOf(true to tr("Formal", "존댓말"), false to tr("Casual", "반말")), polite, { polite = it })
                Text(tr("Answer length", "답 길이"), fontSize = 12.5.sp, fontWeight = FontWeight.Bold, color = c.textSub)
                Segmented(AnswerLength.entries.map { it to it.label }, length, { length = it })
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onSave(initial.copy(callName = name.trim(), polite = polite, length = length))
                onDismiss()
            }) { Text(tr("Save", "저장"), color = c.text, fontWeight = FontWeight.SemiBold, fontSize = 15.sp) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(tr("Cancel", "취소"), color = c.text, fontSize = 15.sp) }
        },
    )
}

@Composable
private fun AboutDialog(initial: String, onSave: (String) -> Unit, onDismiss: () -> Unit) {
    val c = pu
    var text by rememberSaveable { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = c.surface,
        shape = RoundedCornerShape(22.dp),
        title = { Text(tr("Tell me about you", "나에 대해 알려주기"), fontSize = 18.sp, fontWeight = FontWeight.Bold, color = c.text) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(tr("Always used when answering. Write only what you want me to know, like your job, where you live or your interests.", "답할 때 늘 참고해요. 직업, 사는 곳, 관심사처럼 알려주고 싶은 것만 써 주세요."), fontSize = 12.5.sp, lineHeight = 18.sp, color = c.textSub)
                DialogField(
                    text,
                    { text = it.take(Personalization.ABOUT_MAX) },
                    tr("e.g. I work as a developer in Seattle. I hike on weekends.", "예: 판교에서 개발자로 일해요. 주말엔 등산을 다녀요."),
                    140.dp,
                    singleLine = false,
                    label = tr("About you", "나에 대해"),
                )
                Text(
                    "${text.length} / ${Personalization.ABOUT_MAX}",
                    Modifier.fillMaxWidth(),
                    style = MonoStyle,
                    fontSize = 12.sp,
                    color = c.textSub,
                    textAlign = TextAlign.End,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                onSave(text.trim())
                onDismiss()
            }) { Text(tr("Save", "저장"), color = c.text, fontWeight = FontWeight.SemiBold, fontSize = 15.sp) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(tr("Cancel", "취소"), color = c.text, fontSize = 15.sp) }
        },
    )
}


@Composable
private fun AccountCard(
    settings: SettingsStore,
    http: OkHttpClient,
    account: AccountInfo,
    scope: CoroutineScope,
    onAccountChanged: () -> Unit,
    onOpenUsage: () -> Unit,
) {
    val c = pu
    val context = LocalContext.current
    var loginJob by remember { mutableStateOf<Job?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var keyText by remember(account.mode) { mutableStateOf("") }
    var keySaved by remember(account.mode) { mutableStateOf(false) }
    var signingOut by remember { mutableStateOf(false) }
    var planWelcome by rememberSaveable { mutableStateOf(false) }
    val planStore = remember(settings) { com.phoneuse.auth.SettingsPlanStore(settings) }
    val savedAccounts by androidx.compose.runtime.produceState(emptyList<com.phoneuse.auth.PlanRegistration>(), account, loginJob) {
        // Off the main thread: reading them decrypts with the Keystore.
        value = runCatching { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { planStore.registrations() } }.getOrDefault(value)
    }
    LaunchedEffect(account.mode) {
        keyText = settings.providerKey(account.mode).first()
        keySaved = false
    }
    val openUsage = {
        runCatching { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(com.phoneuse.auth.PlanConfig.MANAGE_USAGE_URL))) }
        Unit
    }
    // [chosen] null registers a new account; [consent] asks the signed-in account for the plan permission again.
    val startSignIn: (com.phoneuse.auth.PlanRegistration?, Boolean) -> Unit = { chosen, consent ->
        error = null
        loginJob = scope.launch {
            try {
                val current = if (consent) planStore.load() else null
                val selected = current?.let { com.phoneuse.auth.PlanRegistration(it.clientId, it.subject, it.email) } ?: chosen
                val signed = com.phoneuse.auth.PlanLogin(http, planStore).login(selected, consent, current?.idToken) { url ->
                    try {
                        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    } catch (e: ActivityNotFoundException) {
                        // Ends the sign-in now; otherwise it waits for a callback that can't come until the loopback times out.
                        throw com.phoneuse.auth.AuthException(tr("Couldn't open the browser", "브라우저를 열 수 없어요"))
                    }
                }
                // A run that started while the browser was up (a routine) doesn't go on under the new sign-in.
                if (account.chatGptSignedIn) com.phoneuse.app.AppGraph.runner.stop()
                onAccountChanged()
                if (signed.canUsePlan && settings.claimPlanWelcome()) planWelcome = true
                Toast.makeText(context, tr("Signed in", "로그인했어요"), Toast.LENGTH_SHORT).show()
            } catch (e: CancellationException) {
                throw e
            } catch (e: com.phoneuse.auth.AuthException) {
                error = e.message ?: tr("Couldn't sign in. Please try again.", "로그인하지 못했어요. 다시 시도해 주세요.")
            } catch (e: Exception) {
                error = tr("Couldn't sign in. Please try again.", "로그인하지 못했어요. 다시 시도해 주세요.")
            } finally {
                loginJob = null
            }
        }
    }

    if (planWelcome) {
        AlertDialog(
            onDismissRequest = { planWelcome = false },
            containerColor = c.surface,
            shape = RoundedCornerShape(22.dp),
            title = { Text(tr("You're using your ChatGPT plan", "ChatGPT 요금제를 사용하고 있어요"), fontSize = 18.sp, fontWeight = FontWeight.Bold, color = c.text) },
            text = {
                Text(
                    tr("Eligible AI requests in this app use your ChatGPT plan. You can manage usage in ChatGPT settings. ", "이 앱의 AI 요청은 ChatGPT 요금제를 사용해요. 사용량은 ChatGPT 설정에서 관리할 수 있어요. ") + backgroundUseNote(),
                    fontSize = 14.sp, lineHeight = 20.sp, color = c.text2,
                )
            },
            confirmButton = { TextButton(onClick = { planWelcome = false }) { Text(tr("Got it", "확인"), color = c.text, fontSize = 15.sp) } },
            dismissButton = { TextButton(onClick = openUsage) { Text(tr("Manage usage", "사용량 관리"), color = c.textSub, fontSize = 15.sp) } },
        )
    }

    val shape = RoundedCornerShape(21.dp)
    val configured = account.chatGptSignedIn || account.hasApiKey ||
        (account.mode == AuthMode.COMPATIBLE && account.compatibleBaseUrl.isNotBlank())
    var userExpanded by rememberSaveable { mutableStateOf<Boolean?>(null) }
    val cardExpanded = userExpanded ?: !configured
    val providerTitle = when (account.mode) {
        AuthMode.CHATGPT -> tr("ChatGPT subscription", "ChatGPT 구독")
        AuthMode.API_KEY -> tr("OpenAI API key", "OpenAI API 키")
        AuthMode.COMPATIBLE -> tr("Custom server", "직접 연결 서버")
        else -> ModelProviders.label(account.mode) + tr(" API key", " API 키")
    }
    val providerSub = when {
        account.mode == AuthMode.CHATGPT && account.chatGptSignedIn -> account.email ?: tr("Signed in", "로그인됨")
        account.mode == AuthMode.COMPATIBLE && account.compatibleBaseUrl.isNotBlank() -> account.compatibleBaseUrl
        account.hasApiKey -> tr("Encrypted on this device · Tap to edit", "기기에 암호화 저장됨 · 눌러서 수정")
        else -> tr("Tap to configure provider or API key", "눌러서 서비스 또는 API 키 설정")
    }
    Column(
        Modifier
            .fillMaxWidth()
            .padding(top = 10.dp)
            .clip(shape)
            .background(c.panelFill)
            .border(1.dp, c.accentBorder.copy(alpha = if (c.dark) 0.36f else 0.42f), shape)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(if (cardExpanded) 12.dp else 0.dp),
    ) {
        // Compact collapsible header (closed by default once a provider/key is configured).
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .clickable(role = Role.Button) { userExpanded = !cardExpanded }
                .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(11.dp))
                    .background(c.accentSoft)
                    .border(1.dp, c.accentBorder.copy(alpha = 0.55f), RoundedCornerShape(11.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(PuIcons.Card, null, Modifier.size(18.dp), tint = c.accentText)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(providerTitle, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = c.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(providerSub, fontSize = 12.sp, color = c.textSub, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (configured) {
                Box(
                    Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(c.accentSoft)
                        .border(1.dp, c.accentBorder.copy(alpha = 0.55f), RoundedCornerShape(10.dp))
                        .padding(horizontal = 7.dp, vertical = 2.dp),
                ) {
                    Text("ACTIVE", style = MonoStyle, color = c.accentText, fontSize = 8.5.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.7.sp)
                }
            }
            Icon(
                if (cardExpanded) PuIcons.ChevronUp else PuIcons.ChevronDown,
                tr("Toggle provider settings", "서비스 설정 펼치기/접기"),
                Modifier.size(18.dp),
                tint = c.accentText,
            )
        }

        androidx.compose.animation.AnimatedVisibility(
            visible = cardExpanded,
            enter = androidx.compose.animation.expandVertically() + androidx.compose.animation.fadeIn(),
            exit = androidx.compose.animation.shrinkVertically() + androidx.compose.animation.fadeOut(),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Box(Modifier.fillMaxWidth().height(1.dp).background(c.lineSoft))
                val choose: (AuthMode) -> Unit = { mode ->
                    scope.launch {
                        settings.setAuthMode(mode)
                        onAccountChanged()
                    }
                }
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    // OpenAI on the first row, the other providers (each with its own API key) on the second.
                    Segmented(
                        listOf(AuthMode.CHATGPT to tr("ChatGPT subscription", "ChatGPT 구독"), AuthMode.API_KEY to tr("OpenAI API key", "OpenAI API 키")),
                        account.mode,
                        choose,
                    )
                    Segmented(
                        listOf(AuthMode.CLAUDE, AuthMode.GROK, AuthMode.GEMINI).map { it to ModelProviders.label(it) } +
                            (AuthMode.COMPATIBLE to tr("Other", "기타")),
                        account.mode,
                        choose,
                    )
                }
        when (account.mode) {
            AuthMode.CHATGPT -> {
                if (loginJob != null) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(18.dp), color = c.text, strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                        Text(tr("Approve in the browser on this phone, then return here. If access is denied, check the account and workspace.", "이 기기의 브라우저에서 승인 후 앱으로 돌아오세요. 접근이 거부되면 계정과 워크스페이스를 확인해 주세요."), Modifier.weight(1f), fontSize = 14.sp, color = c.text2)
                        PuButton(tr("Cancel", "취소"), { loginJob?.cancel() }, kind = ButtonKind.OUTLINE, height = 40.dp, radius = 12.dp, fontSize = 14)
                    }
                } else if (account.chatGptSignedIn) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(tr("ChatGPT account", "ChatGPT 계정"), fontSize = 16.sp, fontWeight = FontWeight.Bold, color = c.text)
                            Text(account.email ?: tr("Signed in", "로그인됨"), fontSize = 12.5.sp, color = c.textSub)
                            if (account.planEnabled) {
                                Text(
                                    tr("Using ChatGPT plan · Manage usage", "ChatGPT 요금제 사용 중 · 사용량 관리"),
                                    Modifier.clickable { openUsage() },
                                    fontSize = 12.5.sp, color = c.accentText, textDecoration = androidx.compose.ui.text.style.TextDecoration.Underline,
                                )
                            }
                            Text(
                                tr("Use a different account", "다른 계정 사용"),
                                Modifier
                                    .clickable(enabled = !signingOut, role = Role.Button) {
                                        // Like Sign out, a run holding this sign-in stops. The sign-in itself stays
                                        // until the new one is done, and if that fails or is cancelled (PlanLogin).
                                        com.phoneuse.app.AppGraph.runner.stop()
                                        startSignIn(null, false)
                                    }
                                    .padding(vertical = 6.dp),
                                fontSize = 12.5.sp, color = c.accentText, textDecoration = androidx.compose.ui.text.style.TextDecoration.Underline,
                            )
                        }
                        PuButton(tr("Sign out", "로그아웃"), {
                            signingOut = true
                            // Not tied to this screen: the revocation ends in bounded time and its outcome must reach the user.
                            scope.launch(NonCancellable) {
                                // A run still holding the old sign-in stops; its refresh no longer saves back
                                // over an emptied store either (PlanAuth).
                                com.phoneuse.app.AppGraph.runner.stop()
                                // The account's registration stays, so signing in again does not register it again.
                                val confirmed = com.phoneuse.auth.PlanAuth(planStore, com.phoneuse.auth.PlanTokenClient(http)).signOut()
                                signingOut = false
                                onAccountChanged()
                                if (!confirmed) {
                                    val notice = tr(
                                        "Signed out on this phone, but OpenAI didn't confirm it ended the session. You can disconnect the app in ChatGPT Settings.",
                                        "이 폰에서는 로그아웃했지만 OpenAI에서 세션 종료를 확인하지 못했어요. ChatGPT 설정에서 앱 연결을 해제할 수 있어요.",
                                    )
                                    error = notice
                                    Toast.makeText(context, notice, Toast.LENGTH_LONG).show()
                                }
                            }
                        }, kind = ButtonKind.OUTLINE, height = 40.dp, radius = 12.dp, enabled = !signingOut, loading = signingOut, fontSize = 14)
                    }
                    if (!account.planEnabled) {
                        // Declined or not granted: the sign-in stays, and the choice is this or an API key above.
                        Text(
                            tr("ChatGPT plan use isn't allowed for this sign-in. Allow it, or choose an API key above.", "이 로그인은 ChatGPT 요금제 사용이 허용되지 않았어요. 허용하거나 위에서 API 키를 선택해 주세요."),
                            fontSize = 12.5.sp, lineHeight = 18.sp, color = c.textSub,
                        )
                        PuButton(tr("Allow ChatGPT plan use", "ChatGPT 요금제 사용 허용"), { startSignIn(null, true) }, Modifier.fillMaxWidth(), enabled = !signingOut)
                    }
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(tr("ChatGPT account", "ChatGPT 계정"), fontSize = 16.sp, fontWeight = FontWeight.Bold, color = c.text)
                        Text(tr("Use your ChatGPT plan: the AI requests of this app use the usage included in your ChatGPT plan, managed in ChatGPT settings. You sign in in the browser.", "ChatGPT 요금제 사용: 이 앱의 AI 요청은 ChatGPT 요금제에 포함된 사용량을 쓰고, ChatGPT 설정에서 관리해요. 브라우저에서 로그인해요.") + " " + backgroundUseNote(), fontSize = 12.5.sp, lineHeight = 18.sp, color = c.textSub)
                    }
                    // A saved account signs in under its own registration; any other account registers its own.
                    for (saved in savedAccounts) {
                        PuButton(tr("Continue with ChatGPT", "ChatGPT로 계속하기") + " · " + saved.label(savedAccounts), { startSignIn(saved, false) }, Modifier.fillMaxWidth())
                    }
                    if (savedAccounts.isEmpty()) {
                        PuButton(tr("Continue with ChatGPT", "ChatGPT로 계속하기"), { startSignIn(null, false) }, Modifier.fillMaxWidth())
                    } else {
                        PuButton(tr("Use a different ChatGPT account", "다른 ChatGPT 계정 사용"), { startSignIn(null, false) }, Modifier.fillMaxWidth(), kind = ButtonKind.OUTLINE)
                    }
                    // The consent page says this for every app registered through the open-source flow.
                    Text(
                        tr("This app registers itself with OpenAI the first time you sign in, so OpenAI's consent page may say it hasn't verified this app. Continue only if you trust it.", "이 앱은 처음 로그인할 때 OpenAI에 직접 등록해서, OpenAI 동의 화면에 이 앱이 검증되지 않았다고 나올 수 있어요. 믿을 수 있는 경우에만 계속해 주세요."),
                        fontSize = 12.5.sp, lineHeight = 18.sp, color = c.textSub,
                    )
                }
                error?.let { Text(it, fontSize = 12.5.sp, color = c.danger) }
            }
            AuthMode.COMPATIBLE -> CompatibleServerFields(settings, account, scope, onAccountChanged)
            AuthMode.API_KEY, AuthMode.CLAUDE, AuthMode.GROK, AuthMode.GEMINI -> {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    val title = if (account.mode == AuthMode.API_KEY) tr("OpenAI API key", "OpenAI API 키") else ModelProviders.label(account.mode) + tr(" API key", " API 키")
                    Text(title, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = c.text)
                    Text(tr("The key is stored encrypted on this device.", "키는 기기 안에 암호화해서 저장해요."), fontSize = 12.5.sp, color = c.textSub)
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val fieldShape = RoundedCornerShape(14.dp)
                    Box(
                        Modifier
                            .weight(1f)
                            .height(44.dp)
                            .clip(fieldShape)
                            .border(1.dp, c.inputBorder, fieldShape)
                            .padding(horizontal = 14.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        if (keyText.isEmpty()) Text(ModelProviders.keyHint(account.mode), fontSize = 15.sp, color = c.textSub)
                        BasicTextField(
                            keyText,
                            { keyText = it; keySaved = false },
                            singleLine = true,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
                            textStyle = TextStyle(fontFamily = PlexSans, fontSize = 15.sp, color = c.text),
                            cursorBrush = SolidColor(c.accent),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    PuButton(if (keySaved) tr("Saved", "저장됨") else tr("Save", "저장"), {
                        scope.launch {
                            val entered = keyText.trim()
                            settings.setProviderKey(account.mode, entered)
                            keySaved = settings.providerKey(account.mode).first() == entered && keyText.trim() == entered
                            if (!keySaved) android.widget.Toast.makeText(context,
                                tr("Could not verify the saved key", "저장한 키를 확인하지 못했어요"), android.widget.Toast.LENGTH_SHORT).show()
                            onAccountChanged()
                        }
                    }, height = 44.dp, radius = 12.dp, fontSize = 14)
                }
            }
        }
                // Board Settings: the way to the Usage screen.
                UsageSummary(onOpenUsage)
            }
        }
    }
}

/** Settings for [AuthMode.COMPATIBLE]: a known server or any address, and its key (none for a local server). */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun CompatibleServerFields(settings: SettingsStore, account: AccountInfo, scope: CoroutineScope, onAccountChanged: () -> Unit) {
    val c = pu
    var urlText by remember { mutableStateOf(account.compatibleBaseUrl) }
    var keyText by remember(account.mode) { mutableStateOf("") }
    var saved by remember { mutableStateOf(false) }
    var urlError by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(Unit) {
        urlText = settings.compatibleBaseUrl.first()
        keyText = settings.providerKey(AuthMode.COMPATIBLE).first()
    }
    val preset = com.phoneuse.app.CompatibleEndpoints.PRESETS.firstOrNull { it.baseUrl == urlText.trim() }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(tr("OpenAI-compatible API", "OpenAI 호환 API"), fontSize = 16.sp, fontWeight = FontWeight.Bold, color = c.text)
        Text(
            tr(
                "Any server with an OpenAI-style API: pick one below or enter its address. The model must support tool calling. If it can't read images, set what is sent to the model to text only.",
                "OpenAI 방식 API를 쓰는 곳이면 연결할 수 있어요. 아래에서 고르거나 주소를 넣어 주세요. 모델이 도구 호출을 지원해야 해요. 이미지를 못 읽는 모델이면 '모델에 보내는 화면 내용'을 텍스트만으로 바꿔 주세요.",
            ),
            fontSize = 12.5.sp, lineHeight = 18.sp, color = c.textSub,
        )
    }
    val (hosted, onPhone) = com.phoneuse.app.CompatibleEndpoints.PRESETS.partition { it.needsKey }
    for ((title, group) in listOf(tr("Online services", "온라인 서비스") to hosted, tr("On this phone", "이 폰에서 실행") to onPhone)) {
        Text(title, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = c.textSub)
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (p in group) {
                val on = p == preset
                val chipShape = RoundedCornerShape(10.dp)
                Text(
                    p.name,
                    Modifier
                        .clip(chipShape)
                        .background(if (on) c.accentSoft else androidx.compose.ui.graphics.Color.Transparent)
                        .border(1.dp, if (on) c.accentBorder else c.inputBorder, chipShape)
                        .clickable(role = Role.Button) {
                            if (urlText != p.baseUrl) keyText = ""
                            urlText = p.baseUrl
                            saved = false
                            urlError = null
                        }
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    fontSize = 13.5.sp, color = if (on) c.accentText else c.text2,
                )
            }
        }
    }
    CompatibleField(urlText, { if (urlText != it) keyText = ""; urlText = it; saved = false; urlError = null }, "https://…/v1", secret = false)
    CompatibleField(
        keyText, { keyText = it; saved = false },
        if (preset?.needsKey == false) tr("API key (leave empty for a local server)", "API 키 (로컬 서버는 비워 두세요)") else tr("API key", "API 키"),
        secret = true,
    )
    urlError?.let { Text(it, fontSize = 12.5.sp, color = c.danger) }
    PuButton(if (saved) tr("Saved", "저장됨") else tr("Save", "저장"), {
        when (val parsed = com.phoneuse.app.CompatibleEndpoints.parse(urlText)) {
            is com.phoneuse.app.CompatibleEndpoints.Parsed.Ok -> scope.launch {
                val entered = keyText.trim()
                settings.saveCompatibleServer(parsed.baseUrl, entered)
                if (settings.compatibleCredentials() != (parsed.baseUrl to entered)) {
                    urlError = tr("Could not read back the saved server and key. Save again.", "저장한 서버와 키를 다시 읽지 못했어요. 다시 저장해 주세요.")
                    return@launch
                }
                urlText = parsed.baseUrl
                saved = true
                onAccountChanged()
            }
            com.phoneuse.app.CompatibleEndpoints.Parsed.NeedsHttps -> urlError = tr(
                "Plain http works only for a server on this phone (localhost). Use https for other servers.",
                "http 주소는 이 폰 안의 서버(localhost)만 쓸 수 있어요. 다른 서버는 https 주소를 넣어 주세요.",
            )
            com.phoneuse.app.CompatibleEndpoints.Parsed.Invalid -> urlError =
                tr("Enter the server address, e.g. https://openrouter.ai/api/v1", "서버 주소를 넣어 주세요. 예: https://openrouter.ai/api/v1")
        }
    }, Modifier.fillMaxWidth(), height = 44.dp, radius = 12.dp, fontSize = 14)
    if (account.compatibleBaseUrl.isNotBlank() && !account.hasModel) {
        Text(
            tr("Next, choose a model from the model menu on the chat screen.", "이제 대화 화면의 모델 메뉴에서 모델을 골라 주세요."),
            fontSize = 12.5.sp, lineHeight = 18.sp, color = c.textSub,
        )
    }
}

@Composable
private fun CompatibleField(value: String, onChange: (String) -> Unit, placeholder: String, secret: Boolean) {
    val c = pu
    val fieldShape = RoundedCornerShape(14.dp)
    Box(
        Modifier
            .fillMaxWidth()
            .height(44.dp)
            .clip(fieldShape)
            .border(1.dp, c.inputBorder, fieldShape)
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (value.isEmpty()) Text(placeholder, fontSize = 15.sp, color = c.textSub, maxLines = 1)
        BasicTextField(
            value,
            onChange,
            singleLine = true,
            visualTransformation = if (secret) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
            keyboardOptions = KeyboardOptions(keyboardType = if (secret) KeyboardType.Password else KeyboardType.Uri, autoCorrectEnabled = false),
            textStyle = TextStyle(fontFamily = PlexSans, fontSize = 15.sp, color = c.text),
            cursorBrush = SolidColor(c.accent),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

@Composable
private fun UsageSummary(onOpenUsage: () -> Unit) {
    val c = pu
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable(role = Role.Button, onClickLabel = tr("View usage", "사용량 보기"), onClick = onOpenUsage)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(tr("Usage", "사용량"), Modifier.weight(1f), fontSize = 14.sp, color = c.text)
        Text("›", fontSize = 13.5.sp, color = c.textSub)
    }
}

@Composable
private fun Section(title: String, icon: androidx.compose.ui.graphics.vector.ImageVector) {
    Row(Modifier.padding(start = 4.dp, top = 22.dp, bottom = 9.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier
                .size(28.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(pu.accentSoft)
                .border(1.dp, pu.accentBorder.copy(alpha = 0.42f), RoundedCornerShape(10.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = null, tint = pu.accentText, modifier = Modifier.size(17.dp))
        }
        Text(title, Modifier.padding(start = 9.dp), fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold, color = pu.text)
    }
}

@Composable
private fun Group(content: @Composable ColumnScope.() -> Unit) {
    val shape = RoundedCornerShape(21.dp)
    Column(
        Modifier.fillMaxWidth().clip(shape).background(pu.panelFill)
            .border(1.dp, pu.accentBorder.copy(alpha = if (pu.dark) 0.28f else 0.24f), shape),
        content = content,
    )
}

@Composable
private fun RowDivider(first: Boolean) {
    if (!first) Box(Modifier.fillMaxWidth().padding(horizontal = 16.dp).height(1.dp).background(pu.lineSoft))
}

/** A row with its current value on the right; [sub] goes under the title, [dot] before the value, [mono] for times. */
@Composable
private fun ValueRow(icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    value: String,
    onClick: () -> Unit,
    first: Boolean = false,
    sub: String? = null,
    dot: Color? = null,
    mono: Boolean = false,
) {
    val c = pu
    RowDivider(first)
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 58.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, Modifier.size(18.dp), tint = c.accentText)
        Spacer(Modifier.width(11.dp))
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = c.text)
            if (sub != null) Text(sub, fontSize = 12.5.sp, color = c.textSub, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.width(8.dp))
        if (dot != null) {
            Box(Modifier.size(8.dp).clip(RoundedCornerShape(4.dp)).background(dot))
            Spacer(Modifier.width(6.dp))
        }
        Text(value, modifier = Modifier.widthIn(max = 134.dp), textAlign = TextAlign.End, style = if (mono) MonoStyle else TextStyle.Default, fontSize = 13.5.sp, color = c.accentText)
        Icon(PuIcons.ChevronRight, null, Modifier.padding(start = 5.dp).size(16.dp), tint = c.textSub)
    }
}

/** Said wherever the ChatGPT plan is offered: a routine runs on its own schedule, with nobody tapping. */
private fun backgroundUseNote(): String =
    tr("Routines can also run in the background and use your plan without you tapping anything.", "루틴은 백그라운드에서도 실행되어 직접 누르지 않아도 요금제를 사용할 수 있어요.")

/** "폰 권한" (board Settings → 연결): each permission with what it is for and the way to grant it. */
@Composable
private fun PermissionsPage(permissions: List<PermissionStatus>, onBack: () -> Unit, modifier: Modifier) {
    val c = pu
    val context = LocalContext.current
    Column(modifier.fillMaxSize().background(c.bg)) {
        Row(
            Modifier.fillMaxWidth().height(56.dp).padding(start = 6.dp, end = 6.dp, top = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconBtn(PuIcons.Back, tr("Back", "뒤로"), onBack)
            Text(tr("Phone permissions", "폰 권한"), Modifier.weight(1f), fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = c.text, textAlign = TextAlign.Center)
            Spacer(Modifier.width(44.dp))
        }
        Column(
            Modifier
                .weight(1f)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 24.dp),
        ) {
            Group {
                permissions.forEachIndexed { i, p ->
                    PermissionRow(p, first = i == 0) { Permissions.open(context, p.key) }
                }
            }
        }
    }
}

/** A choice list in a dialog: picking one saves it and closes; [note] explains the setting under the title. */
@Composable
private fun <T> ChoiceDialog(
    title: String,
    options: List<Pair<T, String>>,
    selected: T,
    onDismiss: () -> Unit,
    note: String? = null,
    onSelect: (T) -> Unit,
) {
    val c = pu
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = c.surface,
        shape = RoundedCornerShape(22.dp),
        title = { Text(title, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = c.text) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (note != null) {
                    Text(note, Modifier.padding(bottom = 8.dp), fontSize = 12.5.sp, lineHeight = 18.sp, color = c.textSub)
                }
                for ((value, label) in options) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .selectable(selected = value == selected, role = Role.RadioButton) {
                                onSelect(value)
                                onDismiss()
                            }
                            .padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        PuRadio(value == selected)
                        Spacer(Modifier.width(12.dp))
                        Text(label, fontSize = 15.sp, color = c.text)
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(tr("Close", "닫기"), color = c.text) }
        },
    )
}

@Composable
private fun SwitchRow(icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    sub: String,
    checked: Boolean,
    first: Boolean = false,
    enabled: Boolean = true,
    onChange: (Boolean) -> Unit,
) {
    val c = pu
    RowDivider(first)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 58.dp).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, Modifier.size(18.dp), tint = c.accentText)
        Spacer(Modifier.width(11.dp))
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = c.text)
            Text(sub, fontSize = 13.sp, lineHeight = 18.sp, color = c.textSub)
        }
        Spacer(Modifier.width(12.dp))
        PuSwitch(checked, onChange, title, enabled = enabled)
    }
}

@Composable
private fun PermissionRow(p: PermissionStatus, first: Boolean, onOpen: () -> Unit) {
    val c = pu
    RowDivider(first)
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                if (p.granted) PuIcons.Check else PuIcons.Alert,
                contentDescription = if (p.granted) tr("Allowed", "허용됨") else tr("Needed", "필요"),
                tint = if (p.granted) c.success else c.accentText,
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(p.title, fontSize = 15.sp, color = c.text)
                Text(
                    if (p.granted) tr("Allowed · ${p.purpose}", "허용됨 · ${p.purpose}") else p.purpose,
                    fontSize = 12.5.sp,
                    lineHeight = 17.sp,
                    color = c.textSub,
                )
            }
            Spacer(Modifier.width(8.dp))
            PuButton(tr("Open", "열기"), onOpen, kind = if (p.granted) ButtonKind.OUTLINE else ButtonKind.PRIMARY, height = 36.dp, radius = 12.dp, fontSize = 13)
        }
        val hint = p.hint
        if (hint != null && (!p.granted || p.key == PermissionKey.ASSISTANT)) {
            Text(
                hint,
                Modifier
                    .padding(start = 28.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(c.sunken)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                fontSize = 12.5.sp,
                lineHeight = 18.sp,
                color = c.text2,
            )
        }
    }
}

@Composable
private fun RecognitionDialog(
    selected: String,
    deviceOnly: Boolean,
    onMode: (Boolean) -> Unit,
    changeLanguage: () -> Unit,
    close: () -> Unit,
) {
    val c = pu
    val context = LocalContext.current
    val report by SpeechReports.shared.snapshot.collectAsState()
    val phase by com.phoneuse.voice.LiveVoiceService.phase.collectAsState()
    val idle = report.active == null && phase.isEmpty()
    var pack by remember(selected) { mutableStateOf<String?>(null) }
    LaunchedEffect(selected, idle) {
        if (idle) pack = checkVoicePack(context, selected)
    }
    var sttTab by remember { mutableStateOf(0) } // 0 = System / On-device, 1 = TinyASR Offline
    val dismissAll = {
        com.phoneuse.tinyasr.TinyAsrEngine.cancel()
        close()
    }
    AlertDialog(
        onDismissRequest = dismissAll, containerColor = c.surface,
        title = { Text("Speech recognition", color = c.text) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(0 to "On-device", 1 to "TinyASR Offline").forEach { (idx, label) ->
                        val selectedTab = sttTab == idx
                        Box(
                            Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (selectedTab) c.accentSoft else c.bg)
                                .border(1.dp, if (selectedTab) c.accentText else c.line, RoundedCornerShape(10.dp))
                                .clickable { sttTab = idx }
                                .padding(vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                label,
                                color = if (selectedTab) c.accentText else c.textSub,
                                fontSize = 12.sp,
                                fontWeight = if (selectedTab) FontWeight.SemiBold else FontWeight.Medium,
                                maxLines = 1,
                            )
                        }
                    }
                }
                if (sttTab == 0) {
                    Text("Selected language", color = c.textSub, fontSize = 13.sp)
                    Text(speechLocale(selected), color = c.accentText, fontWeight = FontWeight.SemiBold)
                    SwitchRow(PuIcons.Mic, "On-device only",
                        "Use the phone’s speech pack for live voice and in-app dictation. No online speech fallback. AI commands may still use the internet.",
                        deviceOnly, first = true, enabled = android.os.Build.VERSION.SDK_INT >= 31, onChange = onMode)
                    Text("Offline pack · " + (pack ?: if (idle) "Checking…" else "End voice to check availability."),
                        color = c.textSub, fontSize = 13.sp)
                    report.active?.let { RecognitionDetails("Current request", it) }
                    report.last?.let { RecognitionDetails("Last recognition", it) }
                    if (report.active == null && report.last == null) {
                        Text("Use the microphone for a command to see the recognizer and its results here.", color = c.text)
                    }
                    Text("Online describes phone connectivity when listening started. The provider may process speech locally. Detection and confidence depend on the provider.",
                        color = c.textSub, fontSize = 12.sp, lineHeight = 17.sp)
                } else {
                    com.phoneuse.tinyasr.TinyAsrTab()
                }
            }
        },
        confirmButton = {
            if (sttTab == 0) TextButton(onClick = changeLanguage) { Text("Change language", color = c.accentText) }
        },
        dismissButton = { TextButton(onClick = dismissAll) { Text("Close", color = c.text) } },
    )
}

@Composable
private fun RecognitionDetails(title: String, info: SpeechInfo) {
    val c = pu
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(title, fontSize = 14.sp, color = c.accentText, fontWeight = FontWeight.SemiBold)
        Text(info.provider + " · " + info.mode, color = c.text, fontSize = 14.sp)
        Text("Requested · " + speechLocale(info.requested), color = c.text, fontSize = 14.sp)
        Text("Detected · " + (info.detected?.let(::speechLocale) ?: "Not reported"), color = c.text, fontSize = 14.sp)
        Text("Last phrase confidence · " + (info.confidence?.let { "$it%" } ?: "Not reported"),
            color = c.text, fontSize = 14.sp)
        Text("Auto-switch · " + if (info.switching) "Requested" else "Off", color = c.textSub, fontSize = 13.sp)
        info.error?.let { Text(it.message, color = c.text, fontSize = 13.sp) }
    }
}

@Composable
private fun HandsFreeDialog(close: () -> Unit) {
    val c = pu
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("voice_options",0) }
    var wake by remember { mutableStateOf(prefs.getString("wake","Luimas").orEmpty()) }
    var helper by remember { mutableStateOf(prefs.getString("helper","").orEmpty()) }
    var standby by remember { mutableStateOf(prefs.getBoolean("standby",false)) }
    var interrupt by remember { mutableStateOf(prefs.getBoolean("interrupt",false)) }
    var slow by remember { mutableStateOf(prefs.getBoolean("slow",false)) }
    var autoLanguage by remember { mutableStateOf(prefs.getBoolean("autoLanguage",false)) }
    var powerLive by remember { mutableStateOf(prefs.getBoolean("powerLive",true)) }
    var lightweight by remember { mutableStateOf(prefs.getBoolean("lightweight",false)) }
    var mint by remember { mutableStateOf(prefs.getBoolean("mintRobot",false)) }
    var large by remember { mutableStateOf(prefs.getBoolean("largeRobot",false)) }
    var matchSpeech by remember { mutableStateOf(prefs.getBoolean("matchSpeech",true)) }
    val phone = helper.filterNot { it.isWhitespace() || it=='-' }
    val valid = phone.isEmpty() || Regex("\\+?[0-9]{6,15}").matches(phone)
    AlertDialog(onDismissRequest = close, containerColor = c.surface,
        title = { Text("Hands-free",color=c.text) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                androidx.compose.material3.OutlinedTextField(value=wake,onValueChange={wake=it.take(28)},label={Text("Wake name")},singleLine=true)
                Text("Start voice, say Standby, then Hey $wake. The mic stays on until you end voice. Requires on-device speech.",color=c.text,fontSize=14.sp)
                Group {
                    SwitchRow(PuIcons.Mic, "Auto standby","Wait for your name after three missed turns.",standby,first=true) { standby=it }
                    SwitchRow(PuIcons.Close, "Voice interruption","On-device speech listens for Stop speaking during replies or Stop task during work. Nearby voices may trigger it.",interrupt) { interrupt=it }
                    SwitchRow(PuIcons.Calendar, "Extra speaking time","Allow longer pauses.",slow) { slow=it }
                    SwitchRow(PuIcons.Mic, "Continuous side button","Talk right away starts a live microphone session. Say End voice to finish. Turn off for one command.",powerLive) { powerLive=it }
                    if (android.os.Build.VERSION.SDK_INT >= 34) {
                        SwitchRow(PuIcons.Mic, "Automatic speech language","Ask compatible online recognizers to switch between English, Hindi and Bengali. May need downloaded languages.",autoLanguage) { autoLanguage=it }
                    }
                    SwitchRow(PuIcons.Mic, "Match spoken replies","Choose the voice language for local replies from Bengali, Hindi or English text.",matchSpeech) { matchSpeech=it }
                    SwitchRow(PuIcons.Screen, "Larger voice robot","Enlarge the floating robot next time it appears.",large) { large=it }
                    SwitchRow(PuIcons.Screen, "Mint robot","Use mint instead of violet on the next robot.",mint) { mint=it }
                    SwitchRow(PuIcons.Bolt, "Lightweight mode","Reduce robot animation to 10 frames per second. Automatic at low battery.",lightweight) { lightweight=it }
                }
                androidx.compose.material3.OutlinedTextField(value=helper,onValueChange={helper=it.take(22)},label={Text("Helper phone (optional)")},singleLine=true,isError=!valid)
                Text("Call my helper or Message my helper, then Confirm helper. Opens a dialer or draft only. Not an emergency service.",color=c.text,fontSize=14.sp)
                Text("Try Voice help, Open browser, Show numbers, Tap two, Focus search, Type there, Search now, Scroll down or Again. Say Read more for the next part. After a successful local sequence, say Name last routine morning, then Run morning. To set the reply style, say Friendly voice, Professional voice, Funny voice, Caring voice or Default voice.",color=c.text,fontSize=14.sp)
            }
        },
        confirmButton = { TextButton(enabled=valid && wake.trim().length>=2,onClick={
            prefs.edit().putString("wake",wake.trim()).putString("helper",phone).putBoolean("standby",standby)
                .putBoolean("interrupt",interrupt).putBoolean("slow",slow)
                .putBoolean("autoLanguage",autoLanguage).putBoolean("powerLive",powerLive).putBoolean("lightweight",lightweight)
                .putBoolean("largeRobot",large).putBoolean("mintRobot",mint).putBoolean("matchSpeech",matchSpeech).apply()
            close()
        }) { Text("Save",color=c.accentText) } },
        dismissButton = { TextButton(onClick=close) { Text("Cancel",color=c.text) } })
}

@Composable
private fun CoreControlsCard(
    cfg: com.phoneuse.livevoice.AetherCoreConfig,
    onSpeed: (Float) -> Unit,
    onBloom: (Float) -> Unit,
    onParticle: (Float) -> Unit,
    onSensitivity: (Float) -> Unit,
    onPreset: (Int) -> Unit,
    onReset: () -> Unit,
) {
    val c = pu
    val accent = Color(cfg.accentHex)
    var expanded by rememberSaveable { mutableStateOf(false) }
    val presetName = when (cfg.spectralPreset) {
        0 -> "Amber"
        2 -> "Crimson"
        else -> "Cyan"
    }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 12.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(c.sunken)
            .border(1.dp, accent.copy(alpha = 0.36f), RoundedCornerShape(16.dp))
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(if (expanded) 8.dp else 0.dp),
    ) {
        // Compact collapsible header (closed by default like other Settings rows).
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .clickable(role = Role.Button) { expanded = !expanded }
                .padding(vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                "CORE CONTROLS",
                color = c.text,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.4.sp,
                modifier = Modifier.weight(1f),
            )
            Row(
                Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .background(accent.copy(alpha = 0.14f))
                    .border(1.dp, accent.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                    .padding(horizontal = 8.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Box(Modifier.size(6.dp).clip(RoundedCornerShape(3.dp)).background(accent))
                Text(presetName, color = accent, fontSize = 9.5.sp, fontWeight = FontWeight.Bold, letterSpacing = 0.5.sp)
            }
            if (expanded) {
                Text(
                    "↺",
                    color = c.textSub,
                    fontSize = 16.sp,
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .clickable(onClick = onReset)
                        .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
            Icon(
                if (expanded) PuIcons.ChevronUp else PuIcons.ChevronDown,
                "Toggle core controls",
                Modifier.size(18.dp),
                tint = accent,
            )
        }

        androidx.compose.animation.AnimatedVisibility(
            visible = expanded,
            enter = androidx.compose.animation.expandVertically() + androidx.compose.animation.fadeIn(),
            exit = androidx.compose.animation.shrinkVertically() + androidx.compose.animation.fadeOut(),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(Modifier.fillMaxWidth().padding(top = 4.dp).height(1.dp).background(c.lineSoft))
                CoreSliderRow(
                    label = "Rotation Speed",
                    valueText = String.format(java.util.Locale.US, "%.2fx", cfg.rotationSpeed),
                    value = cfg.rotationSpeed,
                    range = 0f..2f,
                    accent = accent,
                    onValueChange = onSpeed,
                )
                CoreSliderRow(
                    label = "Bloom Intensity",
                    valueText = String.format(java.util.Locale.US, "%.2f", cfg.bloomIntensity),
                    value = cfg.bloomIntensity,
                    range = 0f..1.8f,
                    accent = accent,
                    onValueChange = onBloom,
                )
                CoreSliderRow(
                    label = "Particle Intensity",
                    valueText = String.format(java.util.Locale.US, "%.2fx", cfg.particleIntensity),
                    value = cfg.particleIntensity,
                    range = 0f..1.6f,
                    accent = accent,
                    onValueChange = onParticle,
                )
                CoreSliderRow(
                    label = "Mic Sensitivity",
                    valueText = String.format(java.util.Locale.US, "%.1fx", cfg.micSensitivity),
                    value = cfg.micSensitivity,
                    range = 0.2f..3f,
                    accent = accent,
                    onValueChange = onSensitivity,
                )

                Text("Spectral Preset", color = c.textSub, fontSize = 11.sp)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(
                        Triple(0, "Amber", Color(0xFFFFBF2C)),
                        Triple(1, "Cyan", Color(0xFF19D9ED)),
                        Triple(2, "Crimson", Color(0xFFFA3359)),
                    ).forEach { (idx, name, dot) ->
                        val selected = cfg.spectralPreset == idx
                        Row(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (selected) dot.copy(alpha = 0.22f) else c.chip)
                                .border(
                                    1.dp,
                                    if (selected) dot.copy(alpha = 0.85f) else c.line,
                                    RoundedCornerShape(12.dp),
                                )
                                .clickable { onPreset(idx) }
                                .padding(vertical = 8.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(Modifier.size(7.dp).clip(RoundedCornerShape(4.dp)).background(dot))
                            Spacer(Modifier.width(5.dp))
                            Text(
                                name,
                                color = if (selected) c.text else c.textSub,
                                fontSize = 11.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CoreSliderRow(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    accent: Color,
    onValueChange: (Float) -> Unit,
) {
    val c = pu
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(label, color = c.text, fontSize = 12.sp, modifier = Modifier.weight(1f))
            Text(valueText, color = c.textSub, style = MonoStyle, fontSize = 11.sp)
        }
        androidx.compose.material3.Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = range,
            colors = androidx.compose.material3.SliderDefaults.colors(
                thumbColor = accent,
                activeTrackColor = accent,
                inactiveTrackColor = c.line.copy(alpha = 0.7f),
            ),
            modifier = Modifier.fillMaxWidth().height(28.dp),
        )
    }
}
