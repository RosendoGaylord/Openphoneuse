package com.phoneuse.voice

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.*
import android.graphics.*
import android.net.Uri
import android.os.*
import android.view.*
import android.view.accessibility.AccessibilityNodeInfo as Node
import com.phoneuse.service.AndroidTextEntry
import com.phoneuse.service.PhoneUseAccessibilityService
import com.phoneuse.taskmemory.stableObservation
import com.phoneuse.taskmemory.OpenCommand
import com.phoneuse.taskmemory.PhoneIndex
import com.phoneuse.taskmemory.LocalTaskMemory
import com.phoneuse.app.AppGraph
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.*

internal object Spoken {
    fun wake(text:String, name:String):Boolean {
        val key = name.lowercase().trim()
        val phrase = VoicePolicy.clean(text.replace(',', ' '))
        val names = if (key == "luimas") listOf(key, "lui mas", "লুইমাস", "लुइमास") else listOf(key)
        return key.isNotBlank() && names.any { name ->
            phrase == name || phrase in listOf("hey $name", "hello $name", "hi $name", "হেই $name", "हे $name")
        }
    }
    fun returnToChat(text: String): Boolean =
        text.lowercase().trim().trimEnd('.', '!', '?', '।').replace(Regex("\\s+"), " ") in setOf(
            "open luimas", "open lui mas", "return to luimas", "return to lui mas",
            "go back to luimas", "go back to lui mas", "back to luimas", "back to lui mas",
            "luimas chat", "lui mas chat", "luimas-এ ফিরে যাও", "লুইমাসে ফিরে যাও",
            "लुइमास पर वापस जाओ",
        )

    private val numbers = buildMap {
        val ones = "one two three four five six seven eight nine".split(" ")
        listOf(ones, "এক দুই তিন চার পাঁচ ছয় সাত আট নয়".split(" "),
            "एक दो तीन चार पाँच छह सात आठ नौ".split(" ")).forEach { row ->
            row.forEachIndexed { i, word -> put(word, i + 1) }
        }
        put("पांच", 5)
        "ten eleven twelve thirteen fourteen fifteen sixteen seventeen eighteen nineteen".split(" ")
            .forEachIndexed { i, word -> put(word, i + 10) }
        "twenty thirty forty fifty sixty".split(" ").forEachIndexed { i, tens ->
            val base = (i + 2) * 10
            put(tens, base)
            if (base < 60) ones.forEachIndexed { j, one -> put("$tens $one", base + j + 1) }
        }
    }
    fun number(s: String) = s.toIntOrNull() ?: numbers[s.replace('-', ' ')]
    val selection = Regex("""(?:(tap|click|zoom|long press) )?(?:(?:number|নম্বর|नंबर) )?([\p{Nd}]{1,2}|""" +
        numbers.keys.joinToString("|") { it.replace(" ", "[ -]") } + ")")
}

private class Labels(c:Context,val boxes:List<Rect>,val grid:Boolean):View(c) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val xy = IntArray(2)
    override fun onDraw(canvas:Canvas) {
        super.onDraw(canvas)
        getLocationOnScreen(xy)
        canvas.translate(-xy[0].toFloat(),-xy[1].toFloat())
        val d = resources.displayMetrics.density
        val scale = resources.configuration.fontScale.coerceIn(1f, 1.5f)
        val radius = 13f * d * scale
        paint.textSize = 13f * d * scale
        paint.textAlign = Paint.Align.CENTER
        val baseline = -(paint.ascent() + paint.descent()) / 2f
        boxes.forEachIndexed { i,r ->
            val x = if(grid) r.exactCenterX() else minOf(r.exactCenterX(),r.left+radius+d)
            val y = if(grid) r.exactCenterY() else minOf(r.exactCenterY(),r.top+radius+d)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.5f*d
            paint.color = Color.CYAN
            canvas.drawRect(r,paint)
            paint.style = Paint.Style.FILL
            paint.color = 0xff123569.toInt()
            canvas.drawCircle(x,y,radius,paint)
            paint.color = Color.WHITE
            canvas.drawText((i+1).toString(),x,y+baseline,paint)
        }
    }
}

internal class VoiceDesk(private val ctx:Context) {
    private val prefs = ctx.getSharedPreferences("voice_options",0)
    private var choices = emptyList<Pair<String,String>>()
    private var last:String? = null
    private var guessedKey = ""
    private var aliasTarget: Pair<String,String>? = null
    private var aliasTime = 0L
    private var fieldContext: Triple<String,Int,String>? = null
    private var seenSearch: Triple<String,Int,String>? = null
    private var observedApp: String? = null
    private var previousApp: String? = null

    // Session-only history of launchable apps observed at command boundaries.
    private fun observeApp(): String? {
        val service = PhoneUseAccessibilityService.instance ?: return null
        if (service.getSystemService(KeyguardManager::class.java)?.isDeviceLocked != false) return null
        val pkg = service.rootInActiveWindow?.packageName?.toString() ?: return null
        if (pkg == ctx.packageName || PhoneIndex.catalog.value?.packages?.none { it.pkg == pkg } != false) return null
        if (pkg != observedApp) {
            previousApp = observedApp
            observedApp = pkg
        }
        return pkg
    }
    private var fieldTime = 0L
    private var scrollContext: Pair<String,Int>? = null
    private var scrollTime = 0L
    private var direction = ""
    private var pageStamp: Int? = null
    private var pageOffset = 0
    private var selectedByVoice = false

    private suspend fun appChoice(raw: String, now: Long): String? {
        if (choices.isNotEmpty() || fieldId != null) return null
        val key = OpenCommand.parse(raw) ?: return null
        if (key == "settings" || key.length > 32) return null
        val index = withContext(Dispatchers.IO) { PhoneIndex.scan(ctx) } ?: return null
        val exact = index.matches(key)
        if (exact.isEmpty() && AppGraph.settings.memoryEnabled.first() &&
            ctx.getSharedPreferences("local_task_memory_v1",0).contains("open:$key")) return null
        if (exact.size == 1 || (exact.isEmpty() && PhoneIndex.customTarget(ctx, key, index) != null)) return null
        val translated = if (exact.isEmpty() && VoicePolicy.chromeName(key) != key)
            index.matches(VoicePolicy.chromeName(key)) else emptyList()
        val hits = if (exact.isNotEmpty()) index.packages.filter { it.pkg in exact }
        else if (translated.isNotEmpty()) index.packages.filter { it.pkg in translated }
        else withContext(Dispatchers.Default) {
            index.packages.map { it to VoicePolicy.distance(key, it.key) }
                .filter { it.second < 99 }.sortedBy { it.second }.take(4).map { it.first }
        }
        if (hits.isEmpty()) return null
        RobotMotion.show(RobotAction.FIND)
        choices = hits.map { it.label to it.pkg }
        guessedKey = if (exact.isEmpty()) key else ""
        selectedByVoice = true
        until = now + 45000
        return if (choices.size == 1) "Did you mean " + choices.first().first + "? Say yes or cancel."
        else "Which app? " + choices.mapIndexed { i, p -> "${i+1}. ${p.first} (${p.second})" }.joinToString(", ")
    }

    private val renameRoutine = Regex("rename routine (.+?) to (.+)")
    private val replaceRoutine = Regex("replace routine (.+?) with (?:the )?last sequence")
    private suspend fun routine(s: String): String? {
        val name = when {
            s.startsWith("name last routine ") -> s.removePrefix("name last routine ")
            s.startsWith("save last routine as ") -> s.removePrefix("save last routine as ")
            else -> null
        }
        val rename = renameRoutine.matchEntire(s)
        val replace = replaceRoutine.matchEntire(s)?.groupValues?.get(1)
        val review = s.takeIf { it.startsWith("review routine ") }?.removePrefix("review routine ")
        if (replace == null && review == null && rename == null && name == null && s != "list my routines" && !s.startsWith("forget routine ")) return null
        if (!AppGraph.settings.memoryEnabled.first()) return "Enable Use memory first."
        val memory = LocalTaskMemory(ctx)
        val rows = memory.rows().filter { it.id.startsWith("plan:") }
        if (review != null || replace != null) {
            val row = rows.singleOrNull { it.alias == (review ?: replace) } ?: return "No matching name."
            if (review != null) return row.title
            return if (memory.useLastPlanInstead(row)) "Updated $replace. Say review routine $replace to hear the steps."
            else "Complete a different, unnamed local sequence first."
        }
        if (rename != null) {
            val (old, new) = rename.destructured
            val row = rows.singleOrNull { it.alias == old } ?: return "No matching name."
            return if (memory.rename(row,new)) "Renamed. Say run $new." else "Choose another name."
        }
        if (name != null) {
            val plan = ctx.getSharedPreferences("local_task_memory_v1",0).getString("lastPlan",null)
            val row = rows.firstOrNull { it.title == plan } ?: return "Complete a local sequence first."
            if (name.isBlank()) return "Choose a name."
            return if (memory.rename(row,name)) "Saved. Say run $name." else "Choose another name."
        }
        if (s == "list my routines") return rows.mapNotNull { it.alias }.take(10).joinToString(", ").ifBlank { "No named local routines." }
        val row = rows.singleOrNull { it.alias == s.removePrefix("forget routine ") } ?: return "No matching name."
        return if (memory.rename(row,"")) "Removed the shortcut name." else "Could not remove the name."
    }
    private var until = 0L
    private var helper = ""
    private data class PendingTap(val request: String, val at: Long, val view: Labels)
    private var pendingTap: PendingTap? = null
    private var marks:Labels? = null
    private var windows:WindowManager? = null
    private var stamp = 0
    private var fieldId:Triple<String,Int,Rect>? = null
    private var submitted: Triple<String,Int,String>? = null
    private var submittedAt = 0L
    private fun hide() {
        pendingTap = null
        marks?.let { runCatching { windows?.removeViewImmediate(it) } }
        marks = null
        windows = null
    }
    fun reset(clearHistory: Boolean = true) {
        if (clearHistory) {
            previousApp = null
            observedApp = null
        }
        seenSearch = null
        submitted = null
        guessedKey = ""
        selectedByVoice = false
        aliasTarget = null
        fieldContext = null
        scrollContext = null
        pageStamp = null
        pageOffset = 0
        hide(); choices = emptyList(); helper = ""; fieldId = null; last = null }
    private fun rect(n:Node) = Rect().also { n.getBoundsInScreen(it) }
    private fun label(n:Node) = (n.contentDescription ?: n.text ?: n.hintText)?.toString().orEmpty().take(90)
    private fun open(intent:Intent) {
        (PhoneUseAccessibilityService.instance ?: ctx).startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
    private suspend fun browsers():List<Pair<String,String>> = withContext(Dispatchers.IO) {
        val i = Intent(Intent.ACTION_VIEW,Uri.parse("https://example.org/")).addCategory(Intent.CATEGORY_BROWSABLE)
        val pkgs = ctx.packageManager.queryIntentActivities(i,0).map { it.activityInfo.packageName }.toSet()
        PhoneIndex.scan(ctx)?.packages.orEmpty().filter { it.pkg in pkgs }.map { it.label to it.pkg }
    }
    private suspend fun launch(app:Pair<String,String>):String {
        choices = emptyList()
        RobotMotion.show(RobotAction.FIND)
        open(ctx.packageManager.getLaunchIntentForPackage(app.second) ?: return "App unavailable.")
        val fromCatalog = selectedByVoice
        selectedByVoice = false
        val candidate = guessedKey
        guessedKey = ""
        val service = PhoneUseAccessibilityService.instance
        val observed = service != null && stableObservation(1800) {
            service.rootInActiveWindow?.packageName?.toString()?.takeIf { it == app.second }
        } != null
        RobotMotion.show(if (observed) RobotAction.DONE else RobotAction.ERROR)
        if (!observed) return "I couldn't verify that ${app.first} opened."
        observeApp()
        last = if (fromCatalog) null else app.second
        until = SystemClock.elapsedRealtime()+60000
        if (candidate.isNotBlank()) {
            aliasTarget = candidate to app.second
            aliasTime = SystemClock.elapsedRealtime()
            return "${app.first} opened. Say remember this name to save the shortcut."
        }
        return app.first + " opened."
    }
    private fun grid(r:Rect) = (0..8).map {
        val x = it%3
        val y = it/3
        Rect(r.left+x*r.width()/3,r.top+y*r.height()/3,r.left+(x+1)*r.width()/3,r.top+(y+1)*r.height()/3)
    }
    private fun show(service:AccessibilityService,boxes:List<Rect>,grid:Boolean,hash:Int):String {
        if(boxes.isEmpty()) return "No controls. Try show grid."
        val wm = service.getSystemService(WindowManager::class.java) ?: return "Overlay unavailable."
        val view = Labels(service,boxes,grid)
        view.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        wm.addView(view,WindowManager.LayoutParams(-1,-1,WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,PixelFormat.TRANSLUCENT))
        marks = view
        windows = wm
        stamp = hash
        view.postDelayed({ if(marks === view) hide() },30000)
        return if(grid) "Say zoom or tap and a number." else "Showing "+boxes.size+" controls."
    }
    suspend fun handle(raw: String, language: String = "en"): String? {
        fun say(en: String, bn: String, hi: String) = when (language.substringBefore('-')) {
            "bn" -> bn
            "hi" -> hi
            else -> en
        }
        var s = VoicePolicy.action(raw)
        val now = SystemClock.elapsedRealtime()
        if(now>until) { choices = emptyList(); last=null; helper=""; guessedKey=""; selectedByVoice=false }
        if (!VoicePolicy.contextualTyping(raw)) seenSearch = null
        val currentApp = if (fieldId == null) observeApp() else null
        if (s !in setOf("again", "scroll again", "আরও", "फिर से")) scrollContext = null
        if (currentApp != null && currentApp == last && choices.isEmpty() && marks == null && helper.isEmpty()) {
            val label = PhoneIndex.catalog.value?.packages?.singleOrNull { it.pkg == currentApp }?.label
            if (label != null && OpenCommand.normalize(label) == OpenCommand.normalize(s)) {
                return say("$label is open.", "$label খোলা আছে।", "$label खुला है।")
            }
        }
        val previousAlias = aliasTarget
        aliasTarget = null
        if (fieldId == null && s == "remember this name") {
            if (previousAlias == null || !VoicePolicy.fresh(now-aliasTime) ||
                PhoneUseAccessibilityService.instance?.rootInActiveWindow?.packageName?.toString() != previousAlias.second)
                return "Choose the app again first."
            if (!AppGraph.settings.memoryEnabled.first()) return "Enable Use memory first."
            return if (PhoneIndex.assign(ctx, previousAlias.second, previousAlias.first)) "Name saved." else "That name is unavailable."
        }
        val pending = helper
        helper = ""
        val overlay = marks
        val approval = pendingTap
        val confirmingTap = s == "confirm tap"
        if (confirmingTap) {
            if (approval == null || overlay !== approval.view || now - approval.at !in 0L..15000L) {
                hide()
                return "No recent tap to confirm."
            }
            s = approval.request
        }
        hide()
        if(s=="cancel" || s=="hide numbers" || s=="hide grid" || s=="stop dictation") { reset(); return "Stopped." }
        if (fieldId == null && choices.isEmpty() && overlay == null) {
            PageSpeech.note(raw)?.let { body ->
                val lock = ctx.getSystemService(KeyguardManager::class.java)
                if (lock?.isDeviceLocked != false || lock.isKeyguardLocked) return "Unlock the phone first."
                val filename = saveTextNote(ctx, body)
                    ?: return "I could not verify the new note. Check Downloads before repeating."
                return say("Saved in Downloads, $filename", "ডাউনলোডসে নোট রেখেছি, $filename", "डाउनलोड में नोट सेव किया, $filename")
            }
        }
        if(s=="voice help") return "Try describe screen, read buttons, scroll down and read, show numbers, tap two, save text note followed by your words, search Google, or ask for an email draft."
        if(s=="call my helper" || s=="message my helper" || s=="confirm helper") {
            val phone = prefs.getString("helper",null)
            if(phone.isNullOrBlank()) return "Set a helper number in Hands-free settings."
            if (s != "confirm helper") {
                reset(clearHistory = false)
                helper = s
                until = now + 30000
                return if (s.startsWith("call")) say("Say confirm helper to open the dialer.", "ডায়ালার খুলতে বলো নিশ্চিত করো।", "डायलर खोलने के लिए बोलें हेल्पर कन्फर्म करो।")
                else say("Say confirm helper to prepare a message.", "মেসেজ তৈরি করতে বলো নিশ্চিত করো।", "मैसेज तैयार करने के लिए बोलें हेल्पर कन्फर्म करो।")
            }
            if(pending.isEmpty()) return "Nothing pending."
            if(pending.startsWith("call")) {
                open(Intent(Intent.ACTION_DIAL,Uri.fromParts("tel",phone,null)))
                return "Dialer requested. Call not placed."
            }
            open(Intent(Intent.ACTION_SENDTO,Uri.fromParts("smsto",phone,null)).putExtra("sms_body","I need help. Please contact me."))
            return "Draft requested. Message not sent."
        }
        if(s=="forget browser choice") { prefs.edit().remove("browser").apply(); return "Choice removed." }
        if(s=="remember this choice" || s=="always use this browser") {
            val pkg = last ?: return "Choose a browser first."
            if (currentApp != pkg) return "Choose a browser again first."
            prefs.edit().putString("browser",pkg).apply()
            return "Browser saved."
        }
        if(s in listOf("open browser","open a browser","open the browser","open web browser","launch browser","open my browser")) {
            reset(clearHistory = false)
            RobotMotion.show(RobotAction.FIND)
            choices = browsers()
            until=now+60000
            if(choices.isEmpty()) return "No visible browsers. Try the app name."
            choices.singleOrNull()?.let { return launch(it) }
            choices.firstOrNull { it.second==prefs.getString("browser",null) }?.let { return launch(it) }
            return "Which browser? "+choices.mapIndexed { i,p -> (i+1).toString()+". "+p.first }.joinToString(", ")
        }
        if (fieldId == null && choices.isEmpty()) {
            if (s == "the previous app") {
                val app = PhoneIndex.catalog.value?.packages?.singleOrNull { it.pkg == previousApp }
                if (currentApp == null || app == null) return "Which app should I open?"
                choices = listOf(app.label to app.pkg)
                selectedByVoice = true
                guessedKey = ""
                until = now + 45000
                return "Open ${app.label}? Say yes or cancel."
            }
            routine(s)?.let { return it }
            if (s in setOf("friendly voice","professional voice","funny voice","caring voice","default voice")) {
                prefs.edit().putString("style",s.substringBefore(' ')).apply()
                return "Reply style updated."
            }
            if (s != "start dictation" && s != "focus search" && !s.startsWith("go to ")) {
                appChoice(raw, now)?.let { return it }
            }
        }
        if(choices.isNotEmpty()) {
            if (VoicePolicy.no(s)) { reset(); return "Cancelled." }
            if (selectedByVoice && choices.size == 1 && VoicePolicy.yes(s)) return launch(choices.first())
            if (selectedByVoice && OpenCommand.spelling(s) != null) {
                val exact = PhoneIndex.catalog.value?.packages?.singleOrNull { it.key == OpenCommand.spelling(s) }
                if (exact != null) return launch(exact.label to exact.pkg)
            }
            val key = OpenCommand.parse(s) ?: OpenCommand.normalize(s.removePrefix("open "))
            val i = Spoken.number(s.removePrefix("number ").removePrefix("নম্বর ").removePrefix("नंबर "))
            val choiceKey = if (choices.any { OpenCommand.normalize(it.first) == key }) key else VoicePolicy.chromeName(key)
            val choice = if (s == "that one" && choices.size == 1) choices.single()
                else VoicePolicy.choose(choices,i,choiceKey) { OpenCommand.normalize(it.first) }
            return if(choice!=null) launch(choice) else "Say a name, number or cancel."
        }
        when(s) {
            "low vision mode","normal text" -> {
                com.phoneuse.app.AppGraph.settings.setFontSize(if(s=="normal text") com.phoneuse.app.FontSize.DEFAULT else com.phoneuse.app.FontSize.LARGEST)
                return "Text size updated."
            }
            "speak slower","speak faster","normal speed" -> {
                prefs.edit().putFloat("rate",if(s=="speak slower") .8f else if(s=="speak faster") 1.25f else 1f).apply()
                return "Speed updated."
            }
        }
        val pick = Spoken.selection.matchEntire(s)
        val typed = VoicePolicy.typed(raw)
        val correction = if (fieldId == null) VoicePolicy.correction(raw) else null
        val there = fieldId == null && VoicePolicy.contextualTyping(raw)
        if (there && typed == null) return "What should I type? Say type there followed by the text."
        val repeatScroll = fieldId == null && s in setOf("again","scroll again","আরও","फिर से")
        if (repeatScroll) s = VoicePolicy.repeatDirection(s,direction,now-scrollTime)
            ?: return "What should I repeat?"
        if (fieldId == null && s == "that one") return "Which one? Say show numbers."
        if(fieldId==null && typed == null && correction == null && s != "current app" && !(pick!=null && (overlay!=null || pick.groupValues[1].isNotEmpty())) &&
            s !in listOf("go home","show recents","show numbers","show grid","screen overview","read controls","scroll and read","scroll back and read","scroll down","scroll up","read screen","read the screen","read more","keep reading","focus search","tap search bar","can you see the search bar","start dictation","read it back","delete last word","clear field","new line","select all","copy","paste","search now","search it","submit search")) return null
        val unavailable = "Check Accessibility and unlock your phone."
        val service = PhoneUseAccessibilityService.instance ?: return unavailable
        if(service.getSystemService(KeyguardManager::class.java)?.isDeviceLocked==true) { reset(); return unavailable }
        if(s=="go home" || s=="show recents") {
            reset()
            return if(service.performGlobalAction(if(s=="go home") AccessibilityService.GLOBAL_ACTION_HOME else AccessibilityService.GLOBAL_ACTION_RECENTS)) "Opening." else unavailable
        }
        var active = service.rootInActiveWindow
        if(active==null) { delay(180); active=service.rootInActiveWindow }
        val root = active ?: return unavailable
        val pkg = root.packageName?.toString() ?: return unavailable
        if(pkg=="com.android.systemui" || pkg.endsWith("permissioncontroller") || pkg.endsWith("packageinstaller") || root.isPassword) { reset(); return "Protected screen." }
        if (s == "current app") {
            val name = PhoneIndex.catalog.value?.packages?.firstOrNull { it.pkg == pkg }?.label ?: pkg
            return "You are in $name."
        }
        if (repeatScroll && scrollContext != (pkg to root.windowId)) {
            scrollContext = null
            return "The screen changed. Say scroll up or scroll down."
        }
        fun activeWindow(): Boolean {
            val current = service.rootInActiveWindow ?: return false
            return current.packageName?.toString() == pkg && current.windowId == root.windowId &&
                service.getSystemService(KeyguardManager::class.java)?.isDeviceLocked == false
        }
        fun collectVisible(start: Node): List<Node> {
            val nodes = mutableListOf<Node>()
            val queue = ArrayDeque<Node>()
            queue.add(start)
            var budget = 300
            while (queue.isNotEmpty() && budget-- > 0) {
                val n = queue.removeFirst()
                if (n.isPassword || n.packageName?.toString() != pkg || n.windowId != root.windowId) continue
                if (n.isVisibleToUser && !rect(n).isEmpty) nodes.add(n)
                for (i in 0 until minOf(n.childCount, budget - queue.size)) n.getChild(i)?.let { queue.add(it) }
            }
            return nodes
        }
        val nodes = collectVisible(root)
        val controls = if (s == "show numbers" || (pick != null && overlay?.grid != true)) nodes.asSequence()
            .filter { it.isEnabled && (it.isClickable || it.isLongClickable || it.isEditable) }
            .take(60).toList() else emptyList()
        val needsStamp = pick != null || s in setOf("show grid","show numbers","read screen","read the screen","read more","keep reading")
        val hash = if (!needsStamp) 0 else nodes.fold(root.windowId + pkg.hashCode()) { h, n ->
            val geometry = 31 * h + rect(n).hashCode()
            val content = 31 * geometry + label(n).hashCode() + n.viewIdResourceName.hashCode()
            31 * content + n.isEnabled.hashCode() + 2 * n.isClickable.hashCode() +
                4 * n.isLongClickable.hashCode() + 8 * n.isEditable.hashCode()
        }
        if(pick!=null && fieldId==null) {
            if (!activeWindow()) return "Screen changed. Show numbers or grid again."
            if (overlay == null) {
                if (controls.isEmpty() || pick.groupValues[1] == "zoom") return "Show numbers or grid first."
                return show(service, controls.map { rect(it) }, false, hash) + " Check the number and say it again."
            }
            if (stamp != hash) return "Screen changed. Show numbers or grid again."
            val i=(Spoken.number(pick.groupValues[2]) ?: 0)-1
            val box=overlay.boxes.getOrNull(i) ?: return "Invalid number. Show numbers again."
            val mode=pick.groupValues[1]
            if(mode=="zoom") return if(box.width()>30 && box.height()>30) show(service,grid(box),true,hash) else "Zoom limit."
            val long=mode=="long press"
            // A grid gesture may land on a child label of the button. Bind approval to this
            // exact numbered view and re-run the screen and node checks before dispatch.
            if (!confirmingTap && nodes.any {
                    val bounds = rect(it)
                    (box.contains(bounds.centerX(), bounds.centerY()) || bounds.contains(box.centerX(), box.centerY())) &&
                        VoicePolicy.needsTapConfirmation(label(it))
                }) {
                show(service, overlay.boxes, overlay.grid, hash)
                val view = marks ?: return "Show numbers again."
                pendingTap = PendingTap(s, SystemClock.elapsedRealtime(), view)
                return say("Check target number ${i+1}. Say confirm tap or cancel.",
                    "${i+1} নম্বরটি দেখে বলো চাপ নিশ্চিত করো অথবা বাতিল।",
                    "नंबर ${i+1} जाँचें। टैप पक्का करो या रद्द करो बोलें।")
            }
            RobotMotion.show(RobotAction.TAP)
            if (!activeWindow()) return "Screen changed."
            val ok=if(overlay.grid) {
                val path=Path().apply { moveTo(box.exactCenterX(),box.exactCenterY()) }
                val stroke=GestureDescription.StrokeDescription(path,0L,if(long) 650L else 70L)
                service.dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(),null,null)
            } else {
                val n=controls.getOrNull(i) ?: return "Screen changed."
                val before = label(n)
                val id = n.viewIdResourceName
                n.refresh() && id == n.viewIdResourceName && n.isVisibleToUser && n.isEnabled && !n.isPassword && n.windowId == root.windowId &&
                    n.packageName?.toString() == pkg && rect(n)==box && label(n)==before &&
                    when {
                        long -> n.isLongClickable && n.performAction(Node.ACTION_LONG_CLICK)
                        n.isClickable -> n.performAction(Node.ACTION_CLICK)
                        n.isEditable -> n.performAction(Node.ACTION_FOCUS)
                        else -> false
                    }
            }
            return if(ok) "Tap requested." else "Try show grid."
        }
        if(s=="show numbers") return show(service,controls.map { rect(it) },false,hash)
        if(s=="show grid") return show(service,grid(rect(root)),true,hash)
        if (fieldId == null && s in setOf("screen overview", "read controls")) {
            if (!activeWindow() || !service.controller.canCaptureScreen()) return "I can't inspect this screen."
            val app = PhoneIndex.catalog.value?.packages?.firstOrNull { it.pkg == pkg }?.label ?: pkg
            val visible = nodes.filter { !AndroidTextEntry.protectedField(it) && !it.isEditable }
            val headings = visible.filter { it.isHeading }.map(::label)
            val buttons = visible.filter { it.isEnabled && (it.isClickable || it.isCheckable) }.map(::label)
            val words = visible.filter { !it.isClickable && it.childCount == 0 }.map(::label)
            val answer = PageSpeech.describe(app, headings + words, buttons, nodes.any { it.isScrollable },
                s == "read controls", language)
            return if (activeWindow()) answer else "The screen changed."
        }
        val readAfterScroll = fieldId == null && (s == "scroll and read" || s == "scroll back and read")
        if (readAfterScroll) s = if (s == "scroll and read") "scroll down" else "scroll up"
        if(s=="scroll down" || s=="scroll up") {
            RobotMotion.show(if(s=="scroll down") RobotAction.DOWN else RobotAction.UP)
            val action=if(s=="scroll down") Node.ACTION_SCROLL_FORWARD else Node.ACTION_SCROLL_BACKWARD
            if (readAfterScroll && !service.controller.canCaptureScreen()) return "I can't inspect this screen."
            fun visibleText(page: List<Node>) = page.filter { it.childCount == 0 && !it.isEditable && !AndroidTextEntry.protectedField(it) }
                .map(::label).filter(String::isNotBlank).distinct().take(60)
            val beforeScroll = if (readAfterScroll) visibleText(nodes) else emptyList()
            val scrolled = activeWindow() && nodes.asSequence().filter { it.isScrollable && it.isEnabled }.take(3).any {
                it.refresh() && it.isVisibleToUser && it.isScrollable && it.isEnabled &&
                it.packageName?.toString() == pkg && it.windowId == root.windowId && it.performAction(action) }
            scrollContext = if (scrolled) pkg to root.windowId else null
            direction = s
            scrollTime = now
            if (readAfterScroll && scrolled) {
                delay(460)
                if (!activeWindow()) return "Screen changed."
                val newRoot = service.rootInActiveWindow ?: return unavailable
                val after = visibleText(collectVisible(newRoot))
                if (!activeWindow() || !service.controller.canCaptureScreen()) return "Screen changed."
                val added = PageSpeech.newLabels(beforeScroll, after)
                return added.joinToString(". ").ifBlank { "I couldn't verify any new readable text." }
            }
            return if (scrolled) say("Scroll requested.", "স্ক্রল করতে বলেছি।", "स्क्रॉल का अनुरोध किया।") else "Couldn't scroll."
        }
        if (s in setOf("read screen","read the screen","read more","keep reading")) {
            val next = s == "read more" || s == "keep reading"
            if (next && pageStamp != hash) return "The screen changed. Say read screen."
            if (!next) pageOffset = 0
            pageStamp = hash
            if (!activeWindow()) return "Screen changed."
            val chunk = nodes.asSequence().filterNot { it.isEditable && !it.isShowingHintText }
                .map { label(it) }.filter { it.isNotBlank() }.distinct().drop(pageOffset).take(6).toList()
            pageOffset += chunk.size
            return chunk.joinToString(". ").ifBlank { if (next) "End of visible text." else "No readable text." }
        }
        val searchTerms = listOf("search","url_bar","address bar","खोज","सर्च","খুঁজ","সার্চ")
        fun searchNode(n: Node): Boolean {
            if (!n.isEditable && !n.isClickable) return false
            // User-entered text alone cannot turn a message composer into a search bar.
            val description = n.contentDescription ?: if (n.isEditable && !n.isShowingHintText) null else n.text
            val metadata = "$description ${n.viewIdResourceName} ${n.hintText}"
            return searchTerms.any { metadata.contains(it,true) }
        }
        val candidates = nodes.filter { it.isEnabled && searchNode(it) }
        val search = candidates.singleOrNull { it.isFocused && it.isEditable }
            ?: candidates.singleOrNull { it.viewIdResourceName?.substringAfterLast('/') in setOf("url_bar","search_box_text","search_src_text") }
            ?: candidates.singleOrNull { it.isEditable } ?: candidates.singleOrNull()
        fun identityOf(n: Node) = Triple(pkg, n.windowId, "${n.viewIdResourceName}:${n.className}:${rect(n).toShortString()}")
        if (s == "can you see the search bar") {
            fieldContext = null
            seenSearch = search?.takeIf { activeWindow() }?.let { identityOf(it) }
            fieldTime = now
            return when {
                seenSearch != null -> say("Yes.", "হ্যাঁ, সার্চ বার দেখতে পাচ্ছি।", "हाँ, सर्च बार दिख रहा है।")
                candidates.isEmpty() -> "I can't identify one."
                else -> "Several possible fields. Say show numbers."
            }
        }
        val observed = seenSearch
        seenSearch = null
        val followSearch = there && observed != null
        if (followSearch && (!VoicePolicy.fresh(SystemClock.elapsedRealtime()-fieldTime) || search == null || observed != identityOf(search)))
            return "The field changed. Check the search bar again."
        var selected: Node? = null
        if(s=="focus search" || s=="tap search bar" || followSearch) {
            fieldContext = null
            if (search == null || !activeWindow() || !search.refresh() ||
                (followSearch && observed != identityOf(search)) || search.isPassword || !search.isEnabled || !search.isVisibleToUser ||
                search.packageName?.toString() != pkg || search.windowId != root.windowId || !searchNode(search)) return "Try show numbers."
            RobotMotion.show(RobotAction.TAP)
            if (!search.isFocused && !search.performAction(Node.ACTION_CLICK) && !search.performAction(Node.ACTION_FOCUS))
                return "Try show numbers."
            val focused = withTimeoutOrNull(800L) {
                var result: Node? = null
                while (result == null) {
                    val current = service.rootInActiveWindow ?: break
                    if (current.packageName?.toString() != pkg || current.windowId != root.windowId) break
                    result = current.findFocus(Node.FOCUS_INPUT)?.takeIf { it.isEditable && it.isVisibleToUser &&
                        it.isEnabled && !it.isPassword && it.packageName?.toString() == pkg && it.windowId == root.windowId &&
                        (it == search || (!search.isEditable && searchNode(it))) }
                    if (result == null) delay(65)
                }
                result
            } ?: return "I couldn't verify the search field. Try show numbers."
            fieldContext = identityOf(focused)
            fieldTime = SystemClock.elapsedRealtime()
            if (!followSearch) return say("Search selected.", "সার্চ বার বেছে নিয়েছি।", "सर्च बार चुना।")
            selected = focused
        }
        val fields = nodes.filter { it.isEnabled && (it.isEditable ||
            (typed != null && AndroidTextEntry.customEditor(service, it))) }
        val field = selected ?: fields.singleOrNull { it.isFocused } ?: fields.singleOrNull()
        if(field==null || !field.refresh() || AndroidTextEntry.protectedField(field)) { fieldId=null; return "Select a text field first." }
        if (!activeWindow() || field.packageName?.toString() != pkg || field.windowId != root.windowId ||
            !field.isVisibleToUser || (!field.isEditable && !AndroidTextEntry.customEditor(service, field)) || !field.isEnabled ||
            (!field.isFocused && (fieldId != null || correction != null || typed == null))) {
            fieldId = null
            fieldContext = null
            return "Select the field again."
        }
        val contextual = fieldId == null && (VoicePolicy.contextualTyping(raw) || s in setOf("search it","search now","submit search"))
        if (contextual && (fieldContext != null || VoicePolicy.contextualTyping(raw)) &&
            (!VoicePolicy.fresh(SystemClock.elapsedRealtime()-fieldTime) || fieldContext != identityOf(field) || !field.isFocused)) {
            fieldContext = null
            return "Select the search field again."
        }
        val identity=Triple(pkg,field.windowId,rect(field))
        if(fieldId!=null && fieldId!=identity) { fieldId=null; return "Field changed. Dictation stopped." }
        val old=if(field.isShowingHintText) "" else field.text?.toString().orEmpty()
        when(s) {
            "start dictation" -> { fieldId=identity; return "Dictation on." }
            "read it back" -> return old.take(550).ifBlank { "Empty." }
            "select all" -> return if(field.performAction(Node.ACTION_SET_SELECTION,Bundle().apply {
                putInt(Node.ACTION_ARGUMENT_SELECTION_START_INT,0)
                putInt(Node.ACTION_ARGUMENT_SELECTION_END_INT,old.length)
            })) "Selection requested." else "Couldn't select."
            "copy","paste" -> return if(field.performAction(if(s=="copy") Node.ACTION_COPY else Node.ACTION_PASTE)) "Edit requested." else "Couldn't edit."
            "search now","submit search","search it" -> {
                if (!field.isFocused || !searchNode(field) || old.isBlank()) return "Select a search bar with text first."
                if (submitted == identityOf(field) && now - submittedAt in 0L..5000L) return "Search already requested."
                fieldId=null
                fieldContext = null
                if (!field.performAction(Node.AccessibilityAction.ACTION_IME_ENTER.id)) return "Try show numbers."
                submitted = identityOf(field)
                submittedAt = SystemClock.elapsedRealtime()
                return say("Search requested.", "সার্চ করতে বলেছি।", "खोज का अनुरोध किया।")
            }
        }
        val value=when {
            correction != null -> VoicePolicy.correct(old, correction) ?: return "No word to replace."
            s=="delete last word" -> old.trimEnd().replace(Regex("\\S+$"),"").trimEnd()
            s=="new line" -> old+"\n"
            s=="clear field" -> ""
            fieldId!=null -> (old+" "+raw).trimStart()
            else -> typed ?: return "Say type followed by your text."
        }
        RobotMotion.show(RobotAction.TYPE)
        val target = identityOf(field)
        if (value == old) return "No change needed."
        val verified = AndroidTextEntry.replace(service, field, old, value) {
            PhoneUseAccessibilityService.instance === service && identityOf(field) == target
        }
        if (verified && activeWindow() && field.refresh() && identityOf(field) == target) {
            submitted = null
            fieldContext = target
            fieldTime = SystemClock.elapsedRealtime()
            RobotMotion.show(RobotAction.DONE)
            return say("Updated.", "লেখা বদলেছি।", "लिख दिया।")
        }
        fieldId = null
        fieldContext = null
        RobotMotion.show(RobotAction.ERROR)
        return "I couldn't verify the edit."
    }
}
