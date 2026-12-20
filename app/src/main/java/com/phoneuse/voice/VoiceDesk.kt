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
import com.phoneuse.service.PhoneUseAccessibilityService
import com.phoneuse.taskmemory.OpenCommand
import com.phoneuse.taskmemory.PhoneIndex
import com.phoneuse.taskmemory.LocalTaskMemory
import com.phoneuse.app.AppGraph
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.*

internal object Spoken {
    fun wake(text:String, name:String):Boolean {
        val key = name.lowercase().trim()
        val phrase = text.lowercase().trim().trimEnd('!', '?', '.', '।').replace(",", "").trim()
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

    fun number(s:String) = s.toIntOrNull() ?: "zero one two three four five six seven eight nine".split(" ").indexOf(s).takeIf { it > 0 }
    val selection = Regex("(?:(tap|click|zoom|long press) )?(?:number )?([0-9]{1,2}|one|two|three|four|five|six|seven|eight|nine)")
}

private class Labels(c:Context,val boxes:List<Rect>,val grid:Boolean):View(c) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val xy = IntArray(2)
    override fun onDraw(canvas:Canvas) {
        super.onDraw(canvas)
        getLocationOnScreen(xy)
        canvas.translate(-xy[0].toFloat(),-xy[1].toFloat())
        val d = resources.displayMetrics.density
        boxes.forEachIndexed { i,r ->
            val x = if(grid) r.exactCenterX() else minOf(r.exactCenterX(),r.left+14*d)
            val y = if(grid) r.exactCenterY() else minOf(r.exactCenterY(),r.top+14*d)
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = 1.5f*d
            paint.color = Color.CYAN
            canvas.drawRect(r,paint)
            paint.style = Paint.Style.FILL
            paint.color = 0xff123569.toInt()
            canvas.drawCircle(x,y,13*d,paint)
            paint.color = Color.WHITE
            paint.textAlign = Paint.Align.CENTER
            paint.textSize = 13*d
            canvas.drawText((i+1).toString(),x,y+5*d,paint)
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
        if (exact.size == 1 || PhoneIndex.customTarget(ctx, key, index) != null) return null
        val hits = if (exact.isNotEmpty()) index.packages.filter { it.pkg in exact }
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

    private suspend fun routine(s: String): String? {
        val name = when {
            s.startsWith("name last routine ") -> s.removePrefix("name last routine ")
            s.startsWith("save last routine as ") -> s.removePrefix("save last routine as ")
            else -> null
        }
        val rename = Regex("rename routine (.+?) to (.+)").matchEntire(s)
        if (rename == null && name == null && s != "list my routines" && !s.startsWith("forget routine ")) return null
        if (!AppGraph.settings.memoryEnabled.first()) return "Enable Use memory first."
        val memory = LocalTaskMemory(ctx)
        val rows = memory.rows().filter { it.id.startsWith("plan:") }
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
    private var marks:Labels? = null
    private var windows:WindowManager? = null
    private var stamp = 0
    private var fieldId:Triple<String,Int,Rect>? = null
    private var submitted: Triple<String,Int,String>? = null
    private var submittedAt = 0L
    private fun hide() {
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
        val observed = service != null && withTimeoutOrNull(1200L) {
            while (service.rootInActiveWindow?.packageName?.toString() != app.second) delay(80)
            delay(100)
            service.rootInActiveWindow?.packageName?.toString() == app.second
        } == true
        if (!observed) return "I couldn't verify that ${app.first} opened."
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
    suspend fun handle(raw:String):String? {
        var s = VoicePolicy.action(raw)
        val now = SystemClock.elapsedRealtime()
        if(now>until) { choices = emptyList(); last=null; helper=""; guessedKey=""; selectedByVoice=false }
        if (!VoicePolicy.contextualTyping(raw)) seenSearch = null
        val currentApp = if (fieldId == null) observeApp() else null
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
        hide()
        if(s=="cancel" || s=="hide numbers" || s=="hide grid" || s=="stop dictation") { reset(); return "Stopped." }
        if(s=="voice help") return "Try open browser, focus search, type there, search now, scroll down, again, show numbers, tap two, read screen, list my routines, call my helper or standby."
        if(s=="call my helper" || s=="message my helper" || s=="confirm helper") {
            val phone = prefs.getString("helper",null)
            if(phone.isNullOrBlank()) return "Set a helper number in Hands-free settings."
            if(s!="confirm helper") { helper=s; until=now+30000; return "Say confirm helper to open the dialer or message draft." }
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
            if (s != "start dictation" && s != "go to settings" && !s.startsWith("go to ")) {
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
            val key = OpenCommand.normalize(s.removePrefix("open "))
            val i = Spoken.number(s.removePrefix("number "))
            val choice = if (s == "that one" && choices.size == 1) choices.single()
                else VoicePolicy.choose(choices,i,key) { OpenCommand.normalize(it.first) }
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
        val there = fieldId == null && VoicePolicy.contextualTyping(raw)
        if (there && typed == null) return "What should I type? Say type there followed by the text."
        val repeatScroll = fieldId == null && s in setOf("again","scroll again","আরও","फिर से")
        if (repeatScroll) s = VoicePolicy.repeatDirection(s,direction,now-scrollTime)
            ?: return "What should I repeat?"
        if (s != "scroll up" && s != "scroll down") scrollContext = null
        if (fieldId == null && s == "that one") return "Which one? Say show numbers."
        if(fieldId==null && typed == null && s != "current app" && !(pick!=null && (overlay!=null || pick.groupValues[1].isNotEmpty())) &&
            s !in listOf("go home","show recents","show numbers","show grid","scroll down","scroll up","read screen","read the screen","read more","keep reading","focus search","tap search bar","can you see the search bar","start dictation","read it back","delete last word","clear field","new line","select all","copy","paste","search now","search it","submit search")) return null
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
        val nodes = mutableListOf<Node>()
        val queue = ArrayDeque<Node>()
        queue.add(root)
        var budget=300
        while(queue.isNotEmpty() && budget-- > 0) {
            val n=queue.removeFirst()
            if(n.isPassword || n.packageName!=root.packageName) continue
            if(n.isVisibleToUser && !rect(n).isEmpty) nodes.add(n)
            for(i in 0 until minOf(n.childCount,300-queue.size)) n.getChild(i)?.let { queue.add(it) }
        }
        val controls = if (s == "show numbers" || pick != null) nodes.asSequence()
            .filter { it.isEnabled && (it.isClickable || it.isLongClickable || it.isEditable) }
            .take(60).toList() else emptyList()
        val needsStamp = pick != null || s in setOf("show grid","show numbers","read screen","read the screen","read more","keep reading")
        val hash = if (!needsStamp) 0 else nodes.fold(root.windowId+pkg.hashCode()) { h,n -> 31*(31*h+rect(n).hashCode())+label(n).hashCode()+n.viewIdResourceName.hashCode()+n.isEnabled.hashCode() }
        if(pick!=null && fieldId==null) {
            if(overlay==null || stamp!=hash) return "Show numbers or grid again."
            val current = service.rootInActiveWindow
            if (current == null || current.packageName?.toString() != pkg || current.windowId != root.windowId)
                return "Screen changed. Show numbers or grid again."
            val i=(Spoken.number(pick.groupValues[2]) ?: 0)-1
            val box=overlay.boxes.getOrNull(i) ?: return "Invalid number. Show numbers again."
            val mode=pick.groupValues[1]
            if(mode=="zoom") return if(box.width()>30 && box.height()>30) show(service,grid(box),true,hash) else "Zoom limit."
            val long=mode=="long press"
            RobotMotion.show(RobotAction.TAP)
            val ok=if(overlay.grid) {
                val path=Path().apply { moveTo(box.exactCenterX(),box.exactCenterY()) }
                val stroke=GestureDescription.StrokeDescription(path,0L,if(long) 650L else 70L)
                service.dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(),null,null)
            } else {
                val n=controls.getOrNull(i) ?: return "Screen changed."
                val before = label(n)
                n.refresh() && n.isVisibleToUser && n.isEnabled && !n.isPassword && n.windowId == root.windowId &&
                    n.packageName?.toString() == pkg && rect(n)==box && label(n)==before && n.performAction(if(long) Node.ACTION_LONG_CLICK else Node.ACTION_CLICK)
            }
            return if(ok) "Tap requested." else "Try show grid."
        }
        if(s=="show numbers") return show(service,controls.map { rect(it) },false,hash)
        if(s=="show grid") return show(service,grid(rect(root)),true,hash)
        if(s=="scroll down" || s=="scroll up") {
            RobotMotion.show(if(s=="scroll down") RobotAction.DOWN else RobotAction.UP)
            val action=if(s=="scroll down") Node.ACTION_SCROLL_FORWARD else Node.ACTION_SCROLL_BACKWARD
            val scrolled = nodes.any { it.isScrollable && it.refresh() && it.isVisibleToUser &&
                it.packageName?.toString() == pkg && it.windowId == root.windowId && it.performAction(action) }
            scrollContext = if (scrolled) pkg to root.windowId else null
            direction = s
            scrollTime = now
            return if (scrolled) "Scroll requested." else "Couldn't scroll."
        }
        if (s in setOf("read screen","read the screen","read more","keep reading")) {
            val next = s == "read more" || s == "keep reading"
            if (next && pageStamp != hash) return "The screen changed. Say read screen."
            if (!next) pageOffset = 0
            pageStamp = hash
            val labels = nodes.map { label(it) }.filter { it.isNotBlank() }.distinct()
            val chunk = labels.drop(pageOffset).take(6)
            pageOffset += chunk.size
            return chunk.joinToString(". ").ifBlank { if (next) "End of visible text." else "No readable text." }
        }
        val searchTerms = listOf("search","url_bar","address bar","खोज","খুঁজ","সার্চ")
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
        fun identityOf(n: Node) = Triple(pkg, n.windowId, n.viewIdResourceName ?: rect(n).toShortString())
        if (s == "can you see the search bar") {
            fieldContext = null
            seenSearch = search?.let { identityOf(it) }
            fieldTime = now
            return when {
                search != null -> "Yes."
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
            if (search == null || !search.refresh() || search.isPassword || !search.isEnabled || !search.isVisibleToUser ||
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
                        it.isEnabled && !it.isPassword && it.packageName?.toString() == pkg && (it == search || searchNode(it)) }
                    if (result == null) delay(65)
                }
                result
            } ?: return "I couldn't verify the search field. Try show numbers."
            fieldContext = identityOf(focused)
            fieldTime = SystemClock.elapsedRealtime()
            if (!followSearch) return "Search selected."
            selected = focused
        }
        val fields=nodes.filter { it.isEditable && it.isEnabled }
        val field=selected ?: fields.firstOrNull { it.isFocused } ?: search?.takeIf { it.isEditable } ?: fields.singleOrNull()
        if(field==null || !field.refresh() || field.isPassword) { fieldId=null; return "Select a text field first." }
        if (field.packageName?.toString() != pkg || !field.isVisibleToUser || !field.isEnabled) return "Field changed."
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
            })) "Selected." else "Couldn't select."
            "copy","paste" -> return if(field.performAction(if(s=="copy") Node.ACTION_COPY else Node.ACTION_PASTE)) "Done." else "Couldn't edit."
            "search now","submit search","search it" -> {
                if (!field.isFocused || !searchNode(field) || old.isBlank()) return "Select a search bar with text first."
                if (submitted == identityOf(field) && now - submittedAt in 0L..5000L) return "Search already requested."
                fieldId=null
                fieldContext = null
                if (!field.performAction(Node.AccessibilityAction.ACTION_IME_ENTER.id)) return "Try show numbers."
                submitted = identityOf(field)
                submittedAt = SystemClock.elapsedRealtime()
                return "Search requested."
            }
        }
        val value=when {
            s=="delete last word" -> old.trimEnd().replace(Regex("\\S+$"),"").trimEnd()
            s=="new line" -> old+"\n"
            s=="clear field" -> ""
            fieldId!=null -> (old+" "+raw).trimStart()
            else -> typed ?: return "Say type followed by your text."
        }
        RobotMotion.show(RobotAction.TYPE)
        val ok=field.performAction(Node.ACTION_SET_TEXT,Bundle().apply { putCharSequence(Node.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,value) })
        if (!ok) return "Couldn't edit."
        repeat(4) {
            if (!field.refresh() || field.isPassword || !field.isVisibleToUser || field.packageName?.toString()!=pkg) return "Field changed."
            val actual = if (field.isShowingHintText) "" else field.text?.toString().orEmpty()
            if (actual == value) {
                submitted = null
                fieldContext = identityOf(field)
                fieldTime = SystemClock.elapsedRealtime()
                RobotMotion.show(RobotAction.DONE)
                return "Updated."
            }
            delay(55)
        }
        RobotMotion.show(RobotAction.ERROR)
        return "I couldn't verify the edit."
    }
}
