package com.phoneuse.voice

import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.os.SystemClock
import kotlin.math.*

/** Only the kind of interaction reaches the renderer. No app names, coordinates or typed text. */
internal enum class RobotAction { FIND, TYPE, UP, DOWN, TAP, DONE, ERROR, REST }

internal object RobotMotion {
    private data class Cue(val action: RobotAction, val time: Long)
    @Volatile private var cue = Cue(RobotAction.REST, 0L)
    val taskVisible = kotlinx.coroutines.flow.MutableStateFlow(false)
    fun show(action: RobotAction) {
        if (taskVisible.value || LiveVoiceService.phase.value.isNotEmpty()) cue = Cue(action, SystemClock.uptimeMillis())
    }
    fun reset() { cue = Cue(RobotAction.REST, 0L) }
    fun current(): RobotAction {
        val last = cue
        return if (SystemClock.uptimeMillis() - last.time < 1600L) last.action else RobotAction.REST
    }
}

internal class VoiceRobot(mint: Boolean = false) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
    private val shell = LinearGradient(30f,9f,54f,50f,0xfffcffff.toInt(),if (mint) 0xff41ceb2.toInt() else 0xff9793ff.toInt(), Shader.TileMode.CLAMP)
    private val ink = 0xff151839.toInt()
    private val snow = 0xffedf5ff.toInt()
    private val aqua = 0xff62fff4.toInt()
    private val violet = if (mint) 0xff23c6ac.toInt() else 0xff9c8cff.toInt()
    private fun Canvas.box(x:Float,y:Float,w:Float,h:Float,r:Float,color:Int) {
        p.color=color
        drawRoundRect(x,y,x+w,y+h,r,r,p)
    }
    private fun Canvas.dot(x:Float,y:Float,r:Float,color:Int) {
        p.color=color
        drawCircle(x,y,r,p)
    }
    private fun Canvas.line(x:Float,y:Float,u:Float,v:Float,w:Float,color:Int) {
        p.strokeWidth=w
        p.color=color
        drawLine(x,y,u,v,p)
    }
    private fun Canvas.hand(side:Float,x:Float,y:Float,point:Boolean=false) {
        val start=44f+side*10f
        line(start,49f,x,y,7f,ink)
        line(start,49f,x,y,3.5f,violet)
        if(point) {
            line(x,y,x,y-9f,6f,ink)
            line(x,y,x,y-9f,3f,snow)
        }
        dot(x,y,6.4f,ink)
        dot(x,y,4.9f,snow)
        dot(x-side*3.6f,y-1.5f,2.1f,snow)
        line(x-1.6f,y+1.4f,x+1.6f,y+1.4f,1.4f,violet)
    }

    fun draw(c:Canvas,w:Int,h:Int,t:Float,level:Float,quiet:Boolean,speech:Boolean,working:Boolean,pressed:Boolean,lowBattery:Boolean) = with(c) {
        val action = if (quiet) RobotAction.REST else RobotMotion.current()
        val find = action == RobotAction.FIND
        val typing = action == RobotAction.TYPE
        val scroll = action == RobotAction.DOWN || action == RobotAction.UP
        val tap = action == RobotAction.TAP
        val light = when {
            quiet -> 0xffbdc9e1.toInt()
            action == RobotAction.DONE -> 0xff83ffac.toInt()
            action == RobotAction.ERROR -> 0xffff969e.toInt()
            speech -> 0xffd2acff.toInt()
            working -> 0xffffc574.toInt()
            else -> aqua
        }
        val unit = min(w/88f,h/68f)
        save()
        translate(w/2f,h/2f)
        scale(unit,unit)
        translate(-44f,-34f + sin(t*3.2f)*1.2f)
        box(30f,39f,28f,22f,10f,ink)
        box(32f,41f,24f,18f,8f,violet)
        box(38f,49f,12f,5f,2.5f,ink)
        box(40f,50f,if(lowBattery) 3f else 8f,3f,1.5f,if(lowBattery) 0xffff736e.toInt() else light)
        if (working && action == RobotAction.REST) {
            for (i in 0..2) dot(65f+i*6f,9f+sin(t*6f+i)*2f,2.2f,light)
        }
        if (quiet) {
            line(68f,7f,75f,7f,2f,snow)
            line(75f,7f,68f,14f,2f,snow)
            line(68f,14f,75f,14f,2f,snow)
        }
        save()
        rotate(if (pressed) -10f else if (find) 5f*sin(t*6f) else if (typing) 3f else 0f,44f,29f)
        line(44f,14f,44f,7f,4f,ink)
        dot(44f,7f,4.6f,ink)
        dot(44f,7f,2.6f+level,light)
        val listen = if (!quiet && !working && !speech) level.coerceIn(0f, 1f) else 0f
        val lift = 4f * listen
        box(15f-lift,22f-lift,58f+2f*lift,15f+lift,6f,ink)
        box(17f-lift,24f-lift,54f+2f*lift,11f+lift,4f,light)
        box(19f,10f,50f,37f,15f,ink)
        p.shader=shell
        drawRoundRect(21f,12f,67f,45f,13f,13f,p)
        p.shader=null
        box(25f,16f,38f,25f,10f,ink)
        // Close and reopen smoothly even at the reduced frame rate.
        val openness = when {
            quiet -> 0f
            t == 0f -> 1f
            else -> (abs(t % 3.8f - .2f) / .13f).coerceIn(0f, 1f)
        }
        val gaze = if(find) 3f*sin(t*6f) else if(scroll || tap) 2f else 0f
        for (i in 0..1) {
            val x = 35.5f + 17f*i + gaze
            val y = if(typing) 29f else 26.5f
            if (openness < .25f || (pressed && i==1)) line(x-2.6f,y,x+2.6f,y,2.4f,light)
            else {
                val half = (4.4f + listen) * openness
                box(x-3f,y-half,6f,2f*half,3f,light)
                dot(x-1f,y-2f*openness,1.2f*openness,snow)
            }
            dot(30f+28f*i,33f,1.7f,0xffff97bc.toInt())
        }
        if (speech) dot(44f,34f,1.2f+level*2.5f,light)
        else {
            p.style=Paint.Style.STROKE
            p.strokeWidth=1.8f
            p.color=snow
            drawArc(40.5f,29f,47.5f,35f,if(action==RobotAction.ERROR) 203f else 23f,134f,false,p)
            p.style=Paint.Style.FILL
        }
        restore()
        if (typing) {
            box(19f,53f,50f,13f,5f,ink)
            for (i in 0..6) box(23f+i*6.3f,56f,4f,3f,1f,if(i==(t*9).toInt()%7) aqua else violet)
            box(35f,61f,18f,2f,1f,snow)
            hand(-1f,31f,51f+4f*sin(t*15f))
            hand(1f,57f,51f-4f*sin(t*15f))
        } else {
            hand(-1f,23f+sin(t*5f)*2f,if(pressed || speech) 37f+sin(t*9f)*4f else 51f)
            when {
                find -> {
                    val x=68f+sin(t*6f)*4f
                    line(x+5f,36f,x+11f,46f,5f,ink)
                    dot(x,29f,11f,ink)
                    dot(x,29f,9f,aqua)
                    dot(x,29f,6.5f,0xff31558e.toInt())
                    dot(x-2f,27f,2.4f,snow)
                    hand(1f,x+9f,45f)
                }
                scroll -> {
                    val sweep = (t * 1.55f) % 1f
                    val progress = if (sweep < .75f) sweep / .75f else (1f - sweep) * 4f
                    val dy = cos(progress * PI.toFloat()) * (if (action == RobotAction.DOWN) 13f else -13f)
                    line(78f,18f,78f,51f,4f,ink)
                    line(78f,30f+dy,78f,37f+dy,3f,aqua)
                    hand(1f,68f,40f+dy,true)
                }
                action == RobotAction.DONE -> {
                    hand(1f,70f,39f,true)
                    line(66f,17f,70f,22f,3f,light)
                    line(70f,22f,79f,11f,3f,light)
                }
                action == RobotAction.ERROR -> {
                    line(77f,14f,77f,23f,3f,light)
                    dot(77f,29f,1.8f,light)
                    hand(1f,65f,55f)
                }
                tap -> hand(1f,70f,39f+5f*sin(t*11f),true)
                else -> hand(1f,65f,50f-level*6f)
            }
        }
        restore()
    }
}
