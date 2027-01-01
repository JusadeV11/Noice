package com.click.agent

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class ScreenAgentService : AccessibilityService() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var currentJob: Job? = null
    private var pillView: View? = null
    private var windowManager: WindowManager? = null
    private var speechRecognizer: SpeechRecognizer? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Screen hierarchy is read on-demand during active tasks
    }

    override fun onInterrupt() {
        stopTaskAndHidePill()
    }

    override fun onDestroy() {
        super.onDestroy()
        stopTaskAndHidePill()
        instance = null
    }

    fun startVoiceListening() {
        val apiKey = SecureKeyStore(this).getApiKey()
        if (apiKey == null) {
            showPill("Save Gemini API key in Click first")
            serviceScope.launch {
                delay(2200)
                hidePill()
            }
            return
        }

        showPill("Listening...")
        stopSpeech()

        speechRecognizer = SpeechRecognizer.createSpeechRecognizer(this).apply {
            setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {
                    updatePill("Listening...")
                }
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {
                    updatePill("Thinking...")
                }
                override fun onError(error: Int) {
                    updatePill("Didn't catch that")
                    serviceScope.launch {
                        delay(1500)
                        hidePill()
                    }
                }
                override fun onResults(results: Bundle?) {
                    val spoken = results
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                        ?.trim()
                    if (spoken.isNullOrEmpty()) {
                        hidePill()
                    } else {
                        startTask(spoken, apiKey)
                    }
                }
                override fun onPartialResults(partialResults: Bundle?) {
                    val partial = partialResults
                        ?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                        ?.firstOrNull()
                    if (!partial.isNullOrBlank()) updatePill(partial)
                }
                override fun onEvent(eventType: Int, params: Bundle?) {}
            })
        }

        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        }
        speechRecognizer?.startListening(intent)
    }

    fun startTask(goal: String, apiKey: String) {
        currentJob?.cancel()
        showPill(goal)
        val client = GeminiClient(apiKey)
        val history = mutableListOf<String>()

        currentJob = serviceScope.launch {
            for (step in 1..MAX_STEPS) {
                val snapshot = captureScreenNodes()
                val action = client.decideNextAction(goal, snapshot, history)
                history.add("${action.action}: ${action.reason}")
                updatePill(action.reason.ifBlank { action.action })

                when (action.action) {
                    "open_app" -> {
                        if (!openAppByName(action.appName ?: action.targetText.orEmpty())) {
                            updatePill("App not found")
                        }
                    }
                    "web_search" -> {
                        performWebSearch(action.query ?: action.inputText ?: goal)
                    }
                    "open_settings" -> {
                        openSettingsScreen(action.targetText ?: "settings")
                    }
                    "tap" -> performTap(action)
                    "type" -> {
                        if (action.x != null && action.y != null && action.x > 0 && action.y > 0) {
                            performTap(action)
                            delay(300)
                        }
                        performType(action.inputText.orEmpty())
                    }
                    "scroll" -> performScroll(action.direction ?: "down")
                    "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
                    "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
                    "wait" -> delay(1000)
                    "done" -> {
                        updatePill("Done")
                        delay(1100)
                        hidePill()
                        return@launch
                    }
                }
                delay(1150)
            }
            hidePill()
        }
    }

    fun stopTaskAndHidePill() {
        currentJob?.cancel()
        currentJob = null
        stopSpeech()
        hidePill()
    }

    private fun stopSpeech() {
        try {
            speechRecognizer?.stopListening()
            speechRecognizer?.destroy()
        } catch (_: Exception) {}
        speechRecognizer = null
    }

    private fun showPill(text: String) {
        if (pillView == null) {
            val inflater = LayoutInflater.from(this)
            val view = inflater.inflate(R.layout.overlay_voice_pill, null)
            view.findViewById<View>(R.id.btnPillStop).setOnClickListener {
                stopTaskAndHidePill()
            }
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                y = 64
            }
            try {
                windowManager?.addView(view, params)
                pillView = view
            } catch (_: Exception) {}
        }
        updatePill(text)
    }

    private fun updatePill(text: String) {
        pillView?.findViewById<TextView>(R.id.tvPillStatus)?.text = text
    }

    private fun hidePill() {
        pillView?.let {
            try {
                windowManager?.removeView(it)
            } catch (_: Exception) {}
        }
        pillView = null
    }

    private fun openAppByName(name: String): Boolean {
        if (name.isBlank()) return false
        val pm = packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val apps = pm.queryIntentActivities(intent, 0)
        val match = apps.firstOrNull {
            it.loadLabel(pm).toString().contains(name, ignoreCase = true)
        } ?: return false
        val launch = pm.getLaunchIntentForPackage(match.activityInfo.packageName) ?: return false
        launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(launch)
        return true
    }

    private fun performWebSearch(query: String) {
        val uri = Uri.parse("https://www.google.com/search?q=" + Uri.encode(query))
        val intent = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        startActivity(intent)
    }

    private fun openSettingsScreen(target: String) {
        val action = when {
            target.contains("wifi", true) || target.contains("wi-fi", true) -> Settings.ACTION_WIFI_SETTINGS
            target.contains("bluetooth", true) -> Settings.ACTION_BLUETOOTH_SETTINGS
            target.contains("display", true) || target.contains("dark", true) -> Settings.ACTION_DISPLAY_SETTINGS
            target.contains("sound", true) -> Settings.ACTION_SOUND_SETTINGS
            else -> Settings.ACTION_SETTINGS
        }
        startActivity(Intent(action).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun captureScreenNodes(): List<UiNodeSnapshot> {
        val root = rootInActiveWindow ?: return emptyList()
        val nodes = mutableListOf<UiNodeSnapshot>()
        traverse(root, nodes)
        return nodes
    }

    private fun traverse(node: AccessibilityNodeInfo?, out: MutableList<UiNodeSnapshot>) {
        if (node == null || !node.isVisibleToUser) return
        val rect = Rect()
        node.getBoundsInScreen(rect)
        val text = node.text?.toString()?.trim().orEmpty()
        val desc = node.contentDescription?.toString()?.trim().orEmpty()
        val id = node.viewIdResourceName?.substringAfterLast("/")?.trim().orEmpty()

        if (text.isNotEmpty() || desc.isNotEmpty() || node.isClickable || node.isEditable) {
            out.add(
                UiNodeSnapshot(
                    text = text,
                    contentDescription = desc,
                    viewId = id,
                    className = node.className?.toString()?.substringAfterLast(".").orEmpty(),
                    clickable = node.isClickable,
                    editable = node.isEditable,
                    centerX = rect.centerX(),
                    centerY = rect.centerY()
                )
            )
        }
        for (i in 0 until node.childCount) {
            traverse(node.getChild(i), out)
        }
    }

    private fun performTap(action: AgentAction): Boolean {
        val root = rootInActiveWindow
        if (root != null && !action.targetText.isNullOrBlank()) {
            val matches = root.findAccessibilityNodeInfosByText(action.targetText)
            val clickable = matches.firstOrNull { it.isClickable } ?: matches.firstOrNull()
            if (clickable != null && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                return true
            }
        }
        val x = action.x ?: return false
        val y = action.y ?: return false
        if (x <= 0 || y <= 0) return false
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 80))
            .build()
        return dispatchGesture(gesture, null, null)
    }

    private fun performType(text: String) {
        val root = rootInActiveWindow ?: return
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
            ?: findFirstEditable(root)
            ?: return
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
        }
        focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
    }

    private fun findFirstEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null || !node.isVisibleToUser) return null
        if (node.isEditable) return node
        for (i in 0 until node.childCount) {
            val found = findFirstEditable(node.getChild(i))
            if (found != null) return found
        }
        return null
    }

    private fun performScroll(direction: String) {
        val display = resources.displayMetrics
        val cx = display.widthPixels / 2f
        val startY = if (direction == "up") display.heightPixels * 0.30f else display.heightPixels * 0.75f
        val endY = if (direction == "up") display.heightPixels * 0.75f else display.heightPixels * 0.30f
        val path = Path().apply {
            moveTo(cx, startY)
            lineTo(cx, endY)
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 320))
            .build()
        dispatchGesture(gesture, null, null)
    }

    companion object {
        private const val MAX_STEPS = 15
        @Volatile
        var instance: ScreenAgentService? = null
    }
}
