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
    private var until = 0L
    private var helper = ""
    private var marks:Labels? = null
    private var windows:WindowManager? = null
    private var stamp = 0
    private var fieldId:Pair<Int,Rect>? = null
    private fun hide() {
        marks?.let { runCatching { windows?.removeViewImmediate(it) } }
        marks = null
        windows = null
    }
    fun reset() { hide(); choices = emptyList(); helper = ""; fieldId = null; last = null }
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
    private fun launch(app:Pair<String,String>):String {
        choices = emptyList()
        RobotMotion.show(RobotAction.FIND)
        open(ctx.packageManager.getLaunchIntentForPackage(app.second) ?: return "App unavailable.")
        last = app.second
        until = SystemClock.elapsedRealtime()+60000
        return "Opening "+app.first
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
        val s = when(val word = raw.lowercase().trim().trimEnd('.','!','?','।')) {
            "নম্বর দেখাও","नंबर दिखाओ" -> "show numbers"
            "গ্রিড দেখাও","ग्रिड दिखाओ" -> "show grid"
            "স্ক্রিন পড়ো","स्क्रीन पढ़ो" -> "read screen"
            "সার্চ দাও","सर्च करो" -> "search now"
            "ব্রাউজার খোলো","ब्राउज़र खोलो" -> "open browser"
            else -> word
        }
        val now = SystemClock.elapsedRealtime()
        if(now>until) { choices = emptyList(); last=null; helper="" }
        val pending = helper
        helper = ""
        val overlay = marks
        hide()
        if(s=="cancel" || s=="hide numbers" || s=="hide grid" || s=="stop dictation") { reset(); return "Stopped." }
        if(s=="voice help") return "Try open browser, show numbers, tap two, show grid, zoom five, read screen, focus search, type, search now, start dictation or standby."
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
            prefs.edit().putString("browser",pkg).apply()
            return "Browser saved."
        }
        if(s in listOf("open browser","open a browser","open the browser","open web browser","launch browser","open my browser")) {
            reset()
            RobotMotion.show(RobotAction.FIND)
            choices = browsers()
            until=now+60000
            if(choices.isEmpty()) return "No visible browsers. Try the app name."
            choices.singleOrNull()?.let { return launch(it) }
            choices.firstOrNull { it.second==prefs.getString("browser",null) }?.let { return launch(it) }
            return "Which browser? "+choices.mapIndexed { i,p -> (i+1).toString()+". "+p.first }.joinToString(", ")
        }
        if(choices.isNotEmpty()) {
            val key = OpenCommand.normalize(s.removePrefix("open "))
            val i = Spoken.number(s.removePrefix("number "))
            val choice = if(i!=null) choices.getOrNull(i-1) else choices.singleOrNull { OpenCommand.normalize(it.first)==key }
                ?: choices.singleOrNull { key.length>=3 && OpenCommand.normalize(it.first).contains(key) }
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
        if(fieldId==null && !s.startsWith("type ") && !(pick!=null && (overlay!=null || pick.groupValues[1].isNotEmpty())) &&
            s !in listOf("go home","show recents","show numbers","show grid","scroll down","scroll up","read screen","read the screen","focus search","tap search bar","can you see the search bar","start dictation","read it back","delete last word","clear field","new line","select all","copy","paste","search now","search it","submit search")) return null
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
        val controls = nodes.filter { it.isEnabled && (it.isClickable || it.isLongClickable || it.isEditable) }.take(60)
        val hash = nodes.fold(root.windowId+pkg.hashCode()) { h,n -> 31*h+rect(n).hashCode()+label(n).hashCode() }
        if(pick!=null && fieldId==null) {
            if(overlay==null || stamp!=hash) return "Show numbers or grid again."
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
                n.refresh() && !n.isPassword && rect(n)==box && n.performAction(if(long) Node.ACTION_LONG_CLICK else Node.ACTION_CLICK)
            }
            return if(ok) "Tap requested." else "Try show grid."
        }
        if(s=="show numbers") return show(service,controls.map { rect(it) },false,hash)
        if(s=="show grid") return show(service,grid(rect(root)),true,hash)
        if(s=="scroll down" || s=="scroll up") {
            RobotMotion.show(if(s=="scroll down") RobotAction.DOWN else RobotAction.UP)
            val action=if(s=="scroll down") Node.ACTION_SCROLL_FORWARD else Node.ACTION_SCROLL_BACKWARD
            return if(nodes.any { it.isScrollable && it.performAction(action) }) "Scrolling." else "Can't scroll further."
        }
        if(s=="read screen" || s=="read the screen") return nodes.map { label(it) }.filter { it.isNotBlank() }.distinct().take(14).joinToString(". ").take(580).ifBlank { "No readable text." }
        val search=nodes.firstOrNull { n -> (n.isEditable || n.isClickable) && listOf("search","url_bar","address bar","खोज","খুঁজ").any { (label(n)+" "+n.viewIdResourceName+" "+n.hintText).contains(it,true) } }
        if(s=="can you see the search bar") return if(search==null) "I can't identify one." else "Yes."
        if(s=="focus search" || s=="tap search bar") return if(search!=null && (search.performAction(Node.ACTION_CLICK) || search.performAction(Node.ACTION_FOCUS))) "Search selected." else "Try show numbers."
        val fields=nodes.filter { it.isEditable && it.isEnabled }
        val field=fields.firstOrNull { it.isFocused } ?: search?.takeIf { it.isEditable } ?: fields.singleOrNull()
        if(field==null || !field.refresh() || field.isPassword) { fieldId=null; return "Select a text field first." }
        val identity=field.windowId to rect(field)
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
                if(search!=field && !label(field).contains("search",true) && (field.inputType and 240)!=16) return "Select the search bar first."
                fieldId=null
                return if(field.performAction(Node.AccessibilityAction.ACTION_IME_ENTER.id)) "Search requested." else "Try show numbers."
            }
        }
        val value=when {
            s=="delete last word" -> old.trimEnd().replace(Regex("\\S+$"),"").trimEnd()
            s=="new line" -> old+"\n"
            s=="clear field" -> ""
            fieldId!=null -> (old+" "+raw).trimStart()
            else -> raw.substringAfter(' ')
        }
        RobotMotion.show(RobotAction.TYPE)
        val ok=field.performAction(Node.ACTION_SET_TEXT,Bundle().apply { putCharSequence(Node.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,value) })
        return if(ok) "Updated." else "Couldn't edit."
    }
}
