package com.phoneuse.service

import android.accessibilityservice.AccessibilityService
import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ClipDescription
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.text.InputType
import android.view.accessibility.AccessibilityNodeInfo as Node
import com.phoneuse.agent.TextEntryPolicy
import com.phoneuse.service.VerifiedEdit.Attempt
import com.phoneuse.service.VerifiedEdit.Dispatch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import java.util.UUID

/** Shared by model-driven type_text and the local dictation/editing path. Never sends an Enter key. */
internal object AndroidTextEntry {
    private val editing = Mutex()

    private fun passwordType(type: Int): Boolean {
        val variation = type and InputType.TYPE_MASK_VARIATION
        return when (type and InputType.TYPE_MASK_CLASS) {
            InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
            else -> false
        }
    }

    fun protectedField(n: Node): Boolean = n.isPassword || passwordType(n.inputType) ||
        TextEntryPolicy.isProtected(listOfNotNull(n.hintText, n.contentDescription, n.viewIdResourceName).joinToString(" "))

    /** A rich editor may own the IME without exposing ACTION_SET_TEXT. Never promote an arbitrary focused view. */
    fun customEditor(s: AccessibilityService, n: Node): Boolean =
        Build.VERSION.SDK_INT >= 33 && !n.isEditable && n.isFocused && n.isEnabled && n.isVisibleToUser &&
            !protectedField(n) && editorMatches(s, n) && s.inputMethod?.currentInputConnection != null

    @android.annotation.TargetApi(33)
    private fun editorMatches(s: AccessibilityService, n: Node): Boolean {
        val ime = s.inputMethod ?: return false
        val info = ime.currentInputEditorInfo ?: return false
        return ime.currentInputStarted && info.packageName == n.packageName?.toString() &&
            (info.inputType and InputType.TYPE_MASK_CLASS) == InputType.TYPE_CLASS_TEXT &&
            !passwordType(info.inputType) && !TextEntryPolicy.isProtected(listOfNotNull(info.hintText, info.fieldName).joinToString(" "))
    }

    suspend fun replace(
        s: AccessibilityService,
        field: Node,
        original: String,
        requested: String,
        stillCurrent: () -> Boolean,
    ): Boolean {
        if (!editing.tryLock()) return false
        try {
            return withContext(Dispatchers.IO) { edit(s, field, original, requested, stillCurrent) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: RuntimeException) {
            // A stale connection, clipboard denial or detached node is never evidence of success.
            return false
        } finally {
            editing.unlock()
        }
    }

    private suspend fun edit(
        s: AccessibilityService,
        field: Node,
        original: String,
        requested: String,
        stillCurrent: () -> Boolean,
    ): Boolean {
        val pkg = field.packageName?.toString() ?: return false
        if (pkg == s.packageName || pkg == "com.android.systemui" || pkg.endsWith("permissioncontroller")) return false
        val window = field.windowId
        val viewId = field.viewIdResourceName
        val cls = field.className?.toString()
        val bounds = Rect().also(field::getBoundsInScreen)
        val custom = !field.isEditable
        val lock = s.getSystemService(KeyguardManager::class.java) ?: return false
        val initiallyFocused = field.isFocused
        var requireFocus = initiallyFocused || custom
        var useConnection = custom

        fun current(): Boolean {
            if (lock.isDeviceLocked || !field.refresh() || !stillCurrent() || !field.isVisibleToUser ||
                !field.isEnabled || field.windowId != window || field.packageName?.toString() != pkg ||
                field.className?.toString() != cls || field.viewIdResourceName != viewId ||
                protectedField(field) || (!field.isEditable && !custom)) return false
            val root = s.rootInActiveWindow ?: return false
            if (root.windowId != window || root.packageName?.toString() != pkg ||
                !Rect.intersects(bounds, Rect().also(field::getBoundsInScreen))) return false
            if (requireFocus && (!field.isFocused || root.findFocus(Node.FOCUS_INPUT) != field)) return false
            if (Build.VERSION.SDK_INT >= 33 && field.isFocused) {
                val info = s.inputMethod?.currentInputEditorInfo
                if (info != null && (info.packageName != pkg || passwordType(info.inputType) ||
                        TextEntryPolicy.isProtected(listOfNotNull(info.hintText, info.fieldName).joinToString(" ")))) return false
            }
            return true
        }

        fun read(): String? {
            if (!current()) return null
            if (!useConnection) return if (field.isShowingHintText) "" else field.text?.toString().orEmpty()
            if (Build.VERSION.SDK_INT < 33 || !editorMatches(s, field)) return null
            val connection = s.inputMethod?.currentInputConnection ?: return null
            val limit = maxOf(original.length, requested.length) + 1
            val around = connection.getSurroundingText(limit, limit, 0) ?: return null
            if (around.offset > 0 || !current()) return null
            return around.text.toString()
        }

        // A custom view's contents may be only a fragment of a document. Never replace an existing draft there.
        if (custom && (original.isNotEmpty() || requested.isEmpty())) return false
        fun unchanged() = read() == original
        return VerifiedEdit.run(original, requested, ::read) { attempt ->
            if (attempt == Attempt.SET || attempt == Attempt.FOCUSED_SET) {
                if (custom || (attempt == Attempt.FOCUSED_SET && initiallyFocused)) return@run Dispatch.SKIPPED
                if (attempt == Attempt.FOCUSED_SET) {
                    if (!field.isFocused) {
                        field.performAction(Node.ACTION_FOCUS)
                        delay(120)
                    }
                    requireFocus = true
                    if (!unchanged()) return@run Dispatch.SKIPPED
                }
                val args = Bundle().apply { putCharSequence(Node.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, requested) }
                return@run dispatched(field.performAction(Node.ACTION_SET_TEXT, args))
            }
            if (requested.isEmpty()) return@run Dispatch.SKIPPED
            if (!unchanged()) return@run Dispatch.SKIPPED
            if (!VerifiedEdit.canInsert(original, field.textSelectionStart, field.textSelectionEnd)) {
                if (custom || !field.performAction(Node.ACTION_SET_SELECTION, Bundle().apply {
                        putInt(Node.ACTION_ARGUMENT_SELECTION_START_INT, 0)
                        putInt(Node.ACTION_ARGUMENT_SELECTION_END_INT, original.length)
                    })) return@run Dispatch.SKIPPED
                delay(60)
            }
            fun ready() = unchanged() && VerifiedEdit.canInsert(original, field.textSelectionStart, field.textSelectionEnd)
            if (!ready()) return@run Dispatch.SKIPPED
            if (attempt == Attempt.PASTE) return@run paste(s, field, requested, ::ready)
            if (Build.VERSION.SDK_INT < 33 || !editorMatches(s, field)) return@run Dispatch.SKIPPED
            val ime = s.inputMethod ?: return@run Dispatch.SKIPPED
            val info = ime.currentInputEditorInfo ?: return@run Dispatch.SKIPPED
            val connection = ime.currentInputConnection ?: return@run Dispatch.SKIPPED
            val around = connection.getSurroundingText(original.length + 1, original.length + 1, 0)
                ?: return@run Dispatch.SKIPPED
            if (around.offset > 0 || around.text.toString() != original ||
                !VerifiedEdit.canInsert(original, around.selectionStart, around.selectionEnd) ||
                !ready() || ime.currentInputEditorInfo !== info) return@run Dispatch.SKIPPED
            useConnection = true
            connection.commitText(requested, 1, null)
            Dispatch.ACCEPTED
        }
    }

    private fun dispatched(ok: Boolean) = if (ok) Dispatch.ACCEPTED else Dispatch.REJECTED

    /** No blind clipboard overwrite when Android denies background reads. Never restore over a newer copy. */
    private fun paste(s: AccessibilityService, field: Node, text: String, ready: () -> Boolean): Dispatch {
        if (Node.AccessibilityAction.ACTION_PASTE !in field.actionList) return Dispatch.SKIPPED
        val clipboard = s.getSystemService(ClipboardManager::class.java) ?: return Dispatch.SKIPPED
        val previous = try { clipboard.primaryClip } catch (_: SecurityException) { null } ?: return Dispatch.SKIPPED
        if (previous.itemCount != 1 || previous.description.mimeTypeCount != 1 ||
            previous.description.getMimeType(0) != ClipDescription.MIMETYPE_TEXT_PLAIN ||
            previous.description.extras?.getBoolean("android.content.extra.IS_SENSITIVE") == true) return Dispatch.SKIPPED
        val item = previous.getItemAt(0)
        if (item.text == null || item.uri != null || item.intent != null || item.htmlText != null) return Dispatch.SKIPPED
        val tag = UUID.randomUUID().toString()
        val clip = ClipData.newPlainText(tag, text)
        clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
        fun owned() = clipboard.primaryClipDescription?.label?.toString() == tag
        try {
            if (!ready() || clipboard.primaryClipDescription?.timestamp != previous.description.timestamp) return Dispatch.SKIPPED
            clipboard.setPrimaryClip(clip)
            if (!owned() || !ready() || !owned()) return Dispatch.SKIPPED
            return dispatched(field.performAction(Node.ACTION_PASTE))
        } finally {
            if (owned()) clipboard.setPrimaryClip(previous)
        }
    }
}
