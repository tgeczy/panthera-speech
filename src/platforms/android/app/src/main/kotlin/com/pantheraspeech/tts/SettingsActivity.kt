package com.pantheraspeech.tts

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.StatFs
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import android.text.method.ScrollingMovementMethod
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast

class SettingsActivity : Activity() {

    private lateinit var status: TextView
    private lateinit var importStatus: TextView
    private lateinit var removeStatus: TextView
    private lateinit var removeButton: Button
    @Volatile private var removing = false
    private var engineHolder: LinearLayout? = null
    private var importDialog: android.app.AlertDialog? = null
    private var checkingDialog: android.app.AlertDialog? = null
    private var confirmDialog: android.app.AlertDialog? = null
    private var importBar: android.widget.ProgressBar? = null
    private var importMessage: TextView? = null
    private var importAnnounced = -1
    private lateinit var voicesView: TextView
    private lateinit var testButton: Button
    private lateinit var sampleText: EditText
    private lateinit var setupTab: Button
    private lateinit var engineTab: Button
    private var voiceHolder: LinearLayout? = null
    private var pageHolders: List<View> = emptyList()
    private var pad = 0
    private var rateSlider: ValueSlider? = null
    private var rateBoostCheck: android.widget.CheckBox? = null
    private var volumeSlider: ValueSlider? = null
    private var inflectionSlider: ValueSlider? = null
    private var volumeLevels = PantheraEngine.volumeLevels(PantheraEngine.VOLUME_SYSTEM_DEFAULT)
    private var numberChoice: Choice? = null
    private var overrideVoice: android.widget.CheckBox? = null
    private var commandCheck: android.widget.CheckBox? = null
    private var abbreviationCheck: android.widget.CheckBox? = null
    private var phrasingChoice: Choice? = null
    private var phrasingHelp: TextView? = null
    private var voiceLabel: TextView? = null
    private var voiceSignature = ""
    private var voiceButton: Button? = null
    private var filterButton: Button? = null
    private var voiceFilter = FILTER_ALL
    private var listedVoices: List<PantheraEngine.VoiceInfo> = emptyList()
    private var currentPage = 0
    private var moveStatus: TextView? = null
    private var moveAnnounced = -1
    private var updateStatus: TextView? = null
    private val preferenceListener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key != "sample_text" && key != "settings_page" && key != PREF_VOICE_FILTER)
            refreshSettings(key == PantheraEngine.PREF_GEN || key?.startsWith("default_voice") == true)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pad = (16 * resources.displayMetrics.density).toInt()

        val setupPage = column().also { buildSetup(it) }
        val enginePage = column().also { buildEngine(it) }

        // The tab strip is two ordinary buttons rather than a TabHost.
        //
        // A TabHost is more idiomatic, but this app also runs on a round watch
        // screen where a tab bar is nearly untappable -- and TalkBack reads a
        // selected/unselected button pair perfectly well, which is the audience
        // that matters most here.
        setupTab = Button(this).apply { text = "Setup"; setOnClickListener { show(0) } }
        engineTab = Button(this).apply {
            text = "Engine settings"; setOnClickListener { show(1) }
        }
        val wide = resources.configuration.screenWidthDp >= 340
        val tabs = LinearLayout(this).apply {
            orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            addView(setupTab, tabParams(wide))
            addView(engineTab, tabParams(wide))
        }

        val pages = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(ScrollView(this@SettingsActivity).apply { addView(setupPage) })
            addView(ScrollView(this@SettingsActivity).apply { addView(enginePage) })
        }
        pageHolders = listOf(pages.getChildAt(0), pages.getChildAt(1))

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(tabs)
            addView(pages)
        }

        // Android 15 draws every activity edge to edge whether it asked to or
        // not.  Without this the tab strip is laid out at y=0 -- underneath
        // the status bar, invisible and untappable -- and the last button on
        // the setup page disappears under the navigation bar.
        //
        // The instrumentation did not catch it and could not: it finds a view
        // by its text and clicks it through the accessibility API, which works
        // perfectly on a view behind the status bar.  The tabs were present,
        // correct and reachable by every measure a test has.  Found by eye.
        root.setOnApplyWindowInsetsListener { view, insets ->
            val bars = systemBarInsets(insets)
            view.setPadding(bars[0], bars[1], bars[2], bars[3])
            insets
        }

        setContentView(root)
        show(savedInstanceState?.getInt("page") ?: PantheraEngine.prefs(this).getInt("settings_page", 0))
        PantheraEngine.prefs(this).registerOnSharedPreferenceChangeListener(preferenceListener)
        refresh()

        // What this exported screen takes from the intent that started it:
        // see TestHooks (panthera-speech#40).  A rebuild has saved state, and
        // a screen reopened from Recents gets its old intent again.
        val debuggable = applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        val fresh = TestHooks.fresh(rebuilt = savedInstanceState != null,
            fromHistory = (intent?.flags ?: 0) and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0)

        // Test hook: `am start ... --ez autospeak true` checks the engine and
        // speaks a sample, so a render can be triggered without navigating to
        // the button.  A debug build's, on a fresh start only.
        if (TestHooks.on(debuggable, fresh) && intent?.getBooleanExtra("autospeak", false) == true) {
            Thread {
                PantheraEngine.checkEngine(this)
                runOnUiThread { refresh(); testSpeak() }
            }.start()
        }

        // An import already running -- this screen was rebuilt underneath it
        // -- shows its progress again. Otherwise, the adb route: `am start
        // ... --es import /path/to/lion.zip` (or a content: URI), on a fresh
        // start only, so a rebuild never runs it twice.  In a debug build
        // typing the command is the consent; in a release build, where any
        // installed app could have sent it, the confirm dialog comes first.
        // A check in flight is shown by onResume, the screen in front's; only
        // the intent's import is held back for it here.
        importJob?.let { attachImport(it) } ?: importCheck?.let { Unit }
            ?: intent?.getStringExtra("import")?.takeIf { TestHooks.route(fresh) }?.let { arg ->
            val source = if (arg.startsWith("content:") || arg.startsWith("file:"))
                ZipImport.source(applicationContext, Uri.parse(arg)) else ZipImport.source(File(arg))
            importZip(source, confirm = TestHooks.confirm(debuggable))
        }
    }

    override fun onResume() {
        super.onResume(); refresh(); refreshSettings(true); moveDataIn()
        importCheck?.let { attachCheck(it) }    // the screen in front shows the check
    }
    override fun onPause() { detachCheck(); super.onPause() }
    override fun onDestroy() {
        PantheraEngine.prefs(this).unregisterOnSharedPreferenceChangeListener(preferenceListener)
        importJob?.listener = null
        importDialog?.dismiss(); importDialog = null
        // The check goes on without this screen; a rebuilt one attaches (#38).
        detachCheck()
        super.onDestroy()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_ZIP) return
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) { importStatus.text = "No zip chosen."; return }
        importZip(ZipImport.source(applicationContext, uri), confirm = true)
    }

    // ---- importing a zip ----------------------------------------------------

    /** Open the system's file picker on a zip. A watch answers the intent
     * with a stub that does nothing but say so; better to say so here. */
    private fun pickZip() {
        if (importJob != null || importCheck != null) { toast("An import is already running."); return }
        if (removing) { toast("Engine data is being removed; wait for it to finish."); return }
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/zip",
                "application/x-zip-compressed", "application/octet-stream"))
        }
        // The manifest's <queries> lets this app see who answers; without it,
        // Android 11's package visibility hides the picker from the question
        // and a phone with a perfectly good one is told it has none. A null
        // here is therefore "could not tell", and the picker is tried anyway;
        // only the Wear stub is refused up front.
        val handler = packageManager.resolveActivity(intent, 0)
        if (handler?.activityInfo?.packageName == WEAR_STUB) { noPicker(); return }
        try { startActivityForResult(intent, REQUEST_ZIP) }
        catch (e: ActivityNotFoundException) { noPicker() }
    }

    private fun noPicker() {
        android.app.AlertDialog.Builder(this)
            .setTitle("No file picker on this device")
            .setMessage("This device has no file picker, so there is no way to choose a " +
                "zip on it. A phone or tablet has one; a watch does not.")
            .setPositiveButton("Close", null).show()
    }

    /** Read what the zip holds, say what will happen, and -- with `confirm`,
     * once OK is pressed -- do it. */
    private fun importZip(source: ZipImport.Source, confirm: Boolean) {
        if (importJob != null || importCheck != null) { toast("An import is already running."); return }
        if (removing) { toast("Engine data is being removed; wait for it to finish."); return }
        val check = ImportCheck(source, confirm)
        importCheck = check
        attachCheck(check)
        check.start()
    }

    /** Show a zip being checked on this screen, whichever screen instance
     * this is; its outcome comes here.  Held outside the screen, as a running
     * import is (panthera-speech#38): the check reads the whole zip -- seconds,
     * or minutes for Alex from a cloud source -- and the screen turned, dark
     * mode, font size or a keyboard rebuilt it meanwhile.  The worker then
     * dismissed the destroyed screen's dialog, whose window was gone: an
     * IllegalArgumentException on the main thread, the process down, the TTS
     * service with it, and the plan lost.  ssi263-speech's design for the
     * same class (e3d43be, #49). */
    private fun attachCheck(check: ImportCheck) {
        if (check.listener === checkListener &&
            (checkingDialog?.isShowing == true || confirmDialog?.isShowing == true)) return
        // Another screen of this app had it -- two can be resumed at once in
        // split screen -- and its dialogs go: a "Checking zip" left behind
        // there could cancel the check this screen is now showing.
        check.release?.invoke()
        check.release = { dropCheckDialogs() }
        check.listener = checkListener
        if (check.plan != null) { checkDone(check); return }   // done while no screen was attached
        importStatus.text = "Checking ${check.source.name}…"
        // Cancel, because the check now outlives the screen: a source that
        // never ends -- a stalled cloud read -- would otherwise hold every
        // screen of the app behind this dialog until a force stop.
        checkingDialog = android.app.AlertDialog.Builder(this)
            .setTitle("Checking zip")
            .setMessage("Reading what is inside ${check.source.name}…")
            .setNegativeButton("Cancel") { _, _ -> cancelCheck(check) }
            .setCancelable(false).create().also { it.show() }
    }

    /** This screen's own listener, so that it lets go of the check only if
     * it is still the one holding it: two settings screens can be alive at
     * once -- Android's TTS settings opens one of its own -- and only the
     * one in front shows the check and takes its outcome. */
    private val checkListener: (ImportCheck) -> Unit = { c -> runOnUiThread { checkDone(c) } }

    private fun dropCheckDialogs() {
        checkingDialog?.dismiss(); checkingDialog = null
        confirmDialog?.dismiss(); confirmDialog = null
    }

    private fun detachCheck() {
        // This screen's dialogs go whatever became of the check: another
        // instance may have taken it, or it may be done.  The check itself,
        // and a plan waiting for its answer, stay for the next screen.
        dropCheckDialogs()
        val check = importCheck ?: return
        if (check.listener === checkListener) { check.listener = null; check.release = null }
    }

    /** The check is over: answered, refused or cancelled. */
    private fun endCheck(check: ImportCheck) {
        check.listener = null
        check.release = null
        if (importCheck === check) importCheck = null
    }

    private fun cancelCheck(check: ImportCheck) {
        check.cancelled = true
        endCheck(check)
        dropCheckDialogs()
        importStatus.text = "Not imported."
    }

    /** The check has a plan.  A refusal is said and the check is over; a plan
     * to import **stays until it is answered**, because the question is where
     * a person spends the time -- reading what will be replaced -- and in
     * the first fix a screen rebuilt underneath it lost the plan with the dialog: the
     * fix for #38 kept the check across a rebuild and not the question that
     * follows it.  The screen in front asks again. */
    private fun checkDone(check: ImportCheck) {
        if (isFinishing || isDestroyed || importCheck !== check) return
        // Only the screen holding the check.  The outcome is posted to the
        // main thread, and by the time it runs this screen may have paused,
        // or another may have taken the check: it would then put up a
        // second question nobody tracks, whose Cancel ends the check under
        // the real one.
        if (check.listener !== checkListener) return
        val plan = check.plan ?: return
        if (confirmDialog?.isShowing == true) return
        checkingDialog?.dismiss(); checkingDialog = null
        val source = check.source
        // One line per check, which the device test counts: the outcome
        // reached a screen, and was not found twice.
        if (!check.told) {
            check.told = true
            Log.i("PantheraImport", "plan for ${source.name}: ${plan.found.size} found, refusal ${plan.refusal != null}")
        }
        val root = PantheraEngine.dataRoot(this)
        val refusal = plan.refusal ?: run {
            root.mkdirs()
            val free = try { StatFs(root.absolutePath).availableBytes } catch (e: Exception) { -1L }
            if (free in 0 until plan.bytes + (64L shl 20))
                "Not enough room: the engine data unpacks to ${ZipImport.sizeText(plan.bytes)} " +
                "and this device has ${ZipImport.sizeText(free)} free."
            else null
        }
        if (refusal != null) {
            endCheck(check)
            importStatus.text = "Not imported."
            android.app.AlertDialog.Builder(this)
                .setTitle("Cannot import ${source.name}").setMessage(refusal)
                .setPositiveButton("Close", null).show()
            return
        }
        val lines = plan.found.map { f ->
            val label = PantheraEngine.genLabel(f.gen!!)
            "Will import into $label: MacinTalk ${f.version}, ${f.voices} voices, " +
            "${ZipImport.sizeText(f.bytes)}." +
            if (File(root, f.gen).exists()) " The $label folder already here will be replaced." else ""
        }
        val message = lines.joinToString("\n\n") +
            "\n\nInto this app's protected storage, where the voices can speak " +
            "before the phone is unlocked."
        if (!check.confirm) { endCheck(check); startImport(source, plan, root); return }
        Log.i("PantheraImport", "asking about ${source.name}")
        importStatus.text = "Waiting for your answer about ${source.name}."
        confirmDialog = android.app.AlertDialog.Builder(this)
            .setTitle("Import engine data?").setMessage(message)
            .setPositiveButton("OK") { _, _ ->
                confirmDialog = null
                if (importCheck === check) { endCheck(check); startImport(source, plan, root) }
            }
            .setNegativeButton("Cancel") { _, _ ->
                confirmDialog = null
                endCheck(check); importStatus.text = "Not imported."
            }
            // Back: an answer too.  Only a person's cancel comes here; this
            // screen putting its own dialog away is a dismiss.
            .setOnCancelListener {
                confirmDialog = null
                endCheck(check); importStatus.text = "Not imported."
            }
            .create().also { it.show() }
    }

    private fun startImport(source: ZipImport.Source, plan: ZipImport.Plan, root: File) {
        val job = ImportJob(source, plan, root)
        importJob = job
        attachImport(job)
        job.start()
    }

    /** Show a running import's progress on this screen, whichever screen
     * instance this is. */
    private fun attachImport(job: ImportJob) {
        importDialog?.dismiss()
        val names = job.plan.gens.joinToString(" and ") { PantheraEngine.genLabel(it) }
        val box = column()
        importMessage = body("Importing $names…").also { box.addView(it) }
        importBar = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
            isIndeterminate = job.total <= 0 && job.source.size <= 0
            contentDescription = "Import progress"
            box.addView(this)
        }
        box.addView(body("Keep the app open until it finishes."))
        importDialog = android.app.AlertDialog.Builder(this)
            .setTitle("Importing engine data").setView(box).setCancelable(false)
            .setNegativeButton("Cancel") { _, _ -> job.cancelled = true; importStatus.text = "Cancelling…" }
            .create().also { it.show() }
        importAnnounced = -1
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        job.listener = { j -> runOnUiThread { showImportProgress(j) } }
        showImportProgress(job)
    }

    private fun showImportProgress(job: ImportJob) {
        if (isFinishing || isDestroyed || importJob !== job) return
        if (job.result != null) { finishImport(job); return }
        val names = job.plan.gens.joinToString(" and ") { PantheraEngine.genLabel(it) }
        val total = if (job.total > 0) job.total else job.source.size
        if (total > 0) {
            val permille = (job.done * 1000 / total).toInt().coerceIn(0, 1000)
            importBar?.isIndeterminate = false
            importBar?.progress = permille
            importMessage?.text = "Importing $names… ${permille / 10}%"
            // A screen reader hears the dialog once; the percentage moving is
            // silent unless said. Every fifth of the way is enough.
            val fifth = permille / 200
            if (fifth != importAnnounced && fifth in 1..4) {
                importAnnounced = fifth
                try { importMessage?.announceForAccessibility("${fifth * 20} percent") } catch (e: Throwable) {}
            }
        } else importMessage?.text = "Importing $names… ${ZipImport.sizeText(job.done)} so far"
    }

    private fun finishImport(job: ImportJob) {
        job.listener = null
        importJob = null
        importDialog?.dismiss(); importDialog = null
        window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val result = job.result ?: return
        result.onSuccess { gens ->
            PantheraEngine.imported(this, gens)
            refresh(); rebuildVoices(); refreshVoiceButton(); rebuildEngineSwitches()
            val said = gens.joinToString(" and ") { g ->
                "${PantheraEngine.genLabel(g)} (${PantheraEngine.scanVoices(this, g).size} voices)"
            }
            importStatus.text = "Imported $said. " +
                if (PantheraEngine.verified(this)) "The engine is verified and ready."
                else "Now press Check Engine."
            try { importStatus.announceForAccessibility(importStatus.text) } catch (e: Throwable) {}
        }.onFailure { e ->
            if (e is ZipImport.Cancelled) {
                importStatus.text = "Import cancelled. Nothing was changed."
            } else {
                Log.e("Panthera", "import failed", e)
                importStatus.text = "Import failed. Nothing was changed."
                android.app.AlertDialog.Builder(this)
                    .setTitle("Import failed")
                    .setMessage(e.message ?: e.toString())
                    .setPositiveButton("Close", null).show()
            }
        }
    }

    /** An import in flight, held outside the activity so a screen rebuilt
     * underneath it -- a rotation, a watch going dark and back -- finds it
     * again and shows its progress. One at a time. */
    /** A zip being checked before an import: one per process, held outside
     * the screen as [ImportJob] is, so a rebuilt screen finds it (#38). */
    private class ImportCheck(val source: ZipImport.Source, val confirm: Boolean) {
        @Volatile var plan: ZipImport.Plan? = null
        @Volatile var listener: ((ImportCheck) -> Unit)? = null
        @Volatile var cancelled = false
        /** Main thread only: the outcome has been logged, and how the screen
         * holding the check puts its dialogs away when another takes it. */
        var told = false
        var release: (() -> Unit)? = null
        fun start() = Thread({
            // Throwable, not Exception: an OutOfMemoryError here, uncaught,
            // took the process down and the TTS service with it (#55).  The
            // import thread already catches everything; so does this.
            plan = try { ZipImport.inspect(source) { cancelled } }
                catch (e: Throwable) { ZipImport.Plan(emptyList(), "The zip could not be read: ${e.message ?: e.javaClass.simpleName}") }
            if (!cancelled) listener?.invoke(this)
        }, "panthera-zip-check").start()
    }

    private class ImportJob(val source: ZipImport.Source, val plan: ZipImport.Plan, val root: File) {
        @Volatile var done = 0L
        @Volatile var total = -1L
        @Volatile var cancelled = false
        @Volatile var result: Result<List<String>>? = null
        @Volatile var listener: ((ImportJob) -> Unit)? = null
        private var lastStep = -1L
        fun start() = Thread {
            result = runCatching {
                ZipImport.extract(source, plan, root, { d, t ->
                    done = d; total = t
                    // Every 64 KB is too often to redraw; every 0.2 percent,
                    // or every 4 MB when the size is unknown, is not.
                    val step = if (t > 0) d * 500 / t else d shr 22
                    if (step != lastStep) { lastStep = step; listener?.invoke(this) }
                }, { cancelled }) { gen, swap ->
                    // With that generation's worker stopped, and none able to
                    // start until its new folder is in place.
                    PantheraWorkers.whileStopped(gen, swap)
                }
            }
            listener?.invoke(this)
        }.start()
    }
    override fun onSaveInstanceState(out: Bundle) {
        out.putInt("page", currentPage)
        super.onSaveInstanceState(out)
    }
    private fun refreshSettings(voiceSelection: Boolean = false) {
        overrideVoice?.isChecked = PantheraEngine.prefs(this).getBoolean("override_voice", true)
        val settings = PantheraEngine.settings(this)
        commandCheck?.isChecked = settings.acceptCommands
        abbreviationCheck?.isChecked = settings.expandAbbreviations
        val phrasesSupported = PantheraEngine.supportsPhrasing(PantheraEngine.activeGen(this))
        phrasingChoice?.enableAll(phrasesSupported)
        phrasingChoice?.select(PantheraEngine.PHRASING_VALUES.indexOf(settings.phrasing))
        phrasingHelp?.text = if (phrasesSupported) "How often the engine inserts pauses within a sentence. Applies from the next request."
            else "Engine phrase breaks are available with Leopard and later. Tiger does not support this setting."
        // Boost is per generation, like the rate it raises, so switching
        // generations moves both the switch and the slider's top.
        rateBoostCheck?.isChecked = settings.rateBoost
        rateSlider?.max = rateSteps()
        rateSlider?.progress = wpmToProgress(settings.rate)
        rateSlider?.refreshValue()
        volumeLevels = PantheraEngine.volumeLevels(settings.volume)
        volumeSlider?.max = volumeLevels.lastIndex
        volumeSlider?.progress = volumeLevels.indexOf(settings.volume)
        volumeSlider?.refreshValue()
        inflectionSlider?.progress = settings.inflection
        numberChoice?.select(listOf("fix", "words", "off").indexOf(settings.numbers))
        if (voiceSelection) refreshVoiceButton()

    }

    /** Left, top, right and bottom taken by the status and navigation bars.
     *
     * `WindowInsets.Type` arrived in API 30 and this app supports 26, so the
     * older accessors stay for the watch and anything else on an early
     * release.  Both report the same rectangle.
     */
    @Suppress("DEPRECATION")
    private fun systemBarInsets(insets: WindowInsets): IntArray =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bars = insets.getInsets(WindowInsets.Type.systemBars())
            intArrayOf(bars.left, bars.top, bars.right, bars.bottom)
        } else {
            intArrayOf(insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                       insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
        }

    private fun show(page: Int) {
        currentPage = page.coerceIn(0, 1)
        PantheraEngine.prefs(this).edit().putInt("settings_page", currentPage).apply()
        pageHolders.forEachIndexed { i, v ->
            v.visibility = if (i == page) View.VISIBLE else View.GONE
        }
        setupTab.isSelected = page == 0
        engineTab.isSelected = page == 1
        // Say which page this is, and say it out loud. A sighted user sees the
        // content swap; a screen-reader user whose focus is still on the tab
        // button hears nothing at all unless it is announced.
        //
        // The selected state is the button's own (isSelected, above) and
        // TalkBack already says it. Putting the word in the description as
        // well made it say "selected" twice, which sounds like two different
        // things being true of one control.
        setupTab.contentDescription = "Setup, tab 1 of 2"
        engineTab.contentDescription = "Engine settings, tab 2 of 2"
        val name = if (page == 0) "Setup" else "Engine settings"
        try { window.decorView.announceForAccessibility("$name page") }
        catch (e: Throwable) { /* announcing is a courtesy, never a failure */ }
    }

    // ---- page 1: setup -----------------------------------------------------

    private fun buildSetup(root: LinearLayout) {
        root.addView(TextView(this).apply {
            text = "Panthera Speech"; textSize = 26f; gravity = Gravity.CENTER
        })
        root.addView(body("Macintosh speech voices, running under emulation."))

        // The positioning, said once and plainly.
        //
        // Extraction lives on the desktop, where the extractor and the disk
        // images are. Without saying so, the first thing anybody asks is how to
        // point this at a DMG on their phone -- which it will never do, and
        // which is a fair thing to expect if nobody says otherwise.
        root.addView(body(
            "\nThis app is the companion to Panthera on your desktop. Extract " +
            "the engine data there, from your own copy of Mac OS X, then copy " +
            "the finished folder here. Nothing of Apple's ships with this app, " +
            "and extraction does not happen on a phone or a watch."))

        root.addView(heading("1.  Put engine data here"))
        // The zip is the route that works everywhere a file can be chosen:
        // one file through the system picker, from Downloads or a cloud
        // drive, and the app reads which engine is inside rather than
        // trusting the zip's name.
        root.addView(body(
            "Zip the folder the desktop add-on extracted for a generation -- it " +
            "holds Speech and SpeechDictionary.framework -- get the zip onto this " +
            "device, and choose it here. Generation folders (tiger, leopard, " +
            "snowleopard or lion) can be at the top of the zip or inside panthera " +
            "or panthera-data, in any casing. A single engine's Speech and " +
            "SpeechDictionary.framework folders can also be at the top. " +
            "The app checks the engine inside before unpacking it into place."))
        root.addView(Button(this).apply {
            text = "Extract engine from zip file"
            setOnClickListener { pickZip() }
        })
        importStatus = body("")
        root.addView(importStatus)
        root.addView(body("\nOr copy the extracted folder by hand into:"))
        root.addView(TextView(this).apply {
            textSize = 13f
            setTextIsSelectable(true)
            text = PantheraEngine.inboxRoot(this@SettingsActivity)?.absolutePath
                ?: "Android/data/com.pantheraspeech.tts/files/${PantheraEngine.DATA_DIR}"
        })
        root.addView(body(
            "named tiger, leopard, snowleopard or lion, exactly as it is: Speech, " +
            "SpeechDictionary.framework and the rest. On a PC, plug the phone in " +
            "and use the file window; the folder above is under Android, then " +
            "data, then this app."))
        // Where the data really lives, said once: the folder above is an
        // inbox.  Somebody who copied 700 MB over and then finds the folder
        // empty deserves to have been told why before it happened.
        root.addView(body(
            "\nWhatever you put there is moved into this app's protected storage " +
            "the next time the app runs, so the voices can speak on the lock " +
            "screen after a restart, before the phone is unlocked. The folder " +
            "above is empty again afterwards; that is the move, not a loss."))
        moveStatus = body("").also { root.addView(it) }

        // The other direction.  Switching a generation off in Engine settings
        // hides its voices and keeps the files; this is for somebody who has
        // decided they do not want one on the phone at all.  Alex alone is
        // 670 MB, and without this the only way out is a file manager.
        root.addView(body(
            "\nTo free the space a generation takes, remove its files here. This " +
            "deletes the engine data you imported; it does not uninstall the app, " +
            "and you can import the generation again later. To keep the files but " +
            "hide a generation's voices, use the switches in Engine settings instead."))
        removeButton = Button(this).apply {
            text = "Remove engine data"
            setOnClickListener { pickRemovals() }
        }
        root.addView(removeButton)
        removeStatus = body("").also { root.addView(it) }

        root.addView(heading("2.  Check the engine"))
        root.addView(Button(this).apply {
            text = "Check Engine"
            setOnClickListener { runCheck() }
        })
        status = body("Not checked yet.")
        status.movementMethod = ScrollingMovementMethod()
        root.addView(status)

        root.addView(heading("Voices found"))
        voicesView = body("—")
        root.addView(voicesView)

        root.addView(heading("3.  Try it"))
        // An edit field rather than a fixed sentence: the point of a preview is
        // to hear the voice say the kind of thing you are about to make it say
        // for hours, and that sentence is never the one that shipped.
        val sampleLabel = body("Text to speak").also { root.addView(it) }
        sampleText = EditText(this).apply {
            id = View.generateViewId()
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            setText(PantheraEngine.prefs(this@SettingsActivity).getString("sample_text",
                "Hello there. This is Panthera Speech."))
            addTextChangedListener(object : android.text.TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                    PantheraEngine.prefs(this@SettingsActivity).edit().putString("sample_text", s.toString()).apply()
                }
                override fun afterTextChanged(s: android.text.Editable?) {}
            })
            textSize = 15f
        }
        sampleLabel.labelFor = sampleText.id
        root.addView(sampleText)
        testButton = Button(this).apply {
            text = "Speak"
            isEnabled = false
            setOnClickListener { testSpeak() }
        }
        root.addView(testButton)

        root.addView(body(
            "\nThen pick Panthera Speech as your engine in the system's " +
            "Text-to-speech settings:"))
        root.addView(Button(this).apply {
            text = "Open Text-to-speech settings"
            setOnClickListener { openTtsSettings() }
        })

        root.addView(heading("Updates"))
        // Only when pressed; the app never asks the network on its own.  And
        // the answer is a download in the browser rather than an install,
        // because installing would need the "install unknown apps" switch
        // for this app, which is exactly the permission Google leans on
        // third-party apps for asking.
        root.addView(body(
            "Looks for a newer version on the project's release page. The " +
            "download opens in your browser; once it has finished, opening it " +
            "from the download notification installs it."))
        root.addView(Button(this).apply {
            text = "Check for updates"
            setOnClickListener { checkForUpdates() }
        })
        updateStatus = body("").also { root.addView(it) }

        root.addView(Button(this).apply {
            text = "Licenses and source"
            setOnClickListener {
                val notice = assets.open("DISTRIBUTION.txt").bufferedReader().use { it.readText() }
                android.app.AlertDialog.Builder(this@SettingsActivity)
                    .setTitle("Licenses and source").setMessage(notice)
                    .setPositiveButton("Close", null)
                    .setNeutralButton("Full licenses") { _, _ ->
                        val files = assets.list("").orEmpty()
                            .filter { it.endsWith(".txt") && it != "DISTRIBUTION.txt" }.sorted()
                        android.app.AlertDialog.Builder(this@SettingsActivity)
                            .setTitle("Full licenses")
                            .setItems(files.map { it.removeSuffix(".txt").replace('-', ' ') }.toTypedArray()) { _, which ->
                                val license = assets.open(files[which]).bufferedReader().use { it.readText() }
                                android.app.AlertDialog.Builder(this@SettingsActivity)
                                    .setTitle(files[which].removeSuffix(".txt").replace('-', ' '))
                                    .setMessage(license).setPositiveButton("Close", null).show()
                            }.setNegativeButton("Close", null).show()
                    }.show()
            }
        })
    }

    // ---- page 2: engine settings -------------------------------------------

    private fun buildEngine(root: LinearLayout) {
        val p = PantheraEngine.prefs(this)

        voiceLabel = heading("Voice").also { root.addView(it) }
        root.addView(body("Choosing a voice also chooses its engine generation."))
        voiceFilter = p.getString(PREF_VOICE_FILTER, null) ?: PantheraEngine.activeGen(this)
        voiceHolder = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(voiceHolder!!)
        rebuildVoices()
        // On by default. A screen reader never names a voice of its own: it
        // asks this engine for a default once, when it connects, and sends
        // that name with every request from then on. With this off, choosing
        // a voice here changed nothing until the engine was restarted -- the
        // setting looked broken, and to the person using it, it was.
        root.addView(android.widget.CheckBox(this).apply {
            text = "Use selected voice in all apps"
            isChecked = p.getBoolean("override_voice", true)
            overrideVoice = this
            setOnCheckedChangeListener { _, checked ->
                if (checked != p.getBoolean("override_voice", true))
                    p.edit().putBoolean("override_voice", checked).apply()
            }
        })
        root.addView(body(
            "Every app hears the voice chosen above, straight away. Turn this " +
            "off only for an app that picks a voice of its own."))

        // Data that is present and cannot run. Saying so is the point: someone
        // who has copied Lion's folder across and then sees nothing would
        // reasonably conclude the copy failed.
        for (gen in PantheraEngine.presentButUnsupportedGens(this)) {
            PantheraEngine.unsupportedReason(gen)?.let { root.addView(body(it)) }
        }

        // Which of the installed generations to offer at all. Data can be
        // present and unwanted -- one generation's Fred is enough for most
        // people -- and an unwanted engine must not turn up in a voice list a
        // screen reader reads out forty entries at a time. Off hides it
        // everywhere at once and leaves its folder alone.
        // Every generation this app knows is named here, installed or not, so
        // a person sees at a glance what they have and what they could add.
        root.addView(heading("Engines"))
        root.addView(body("Switch off a generation you do not want. Its voices leave " +
            "every list at once; its data stays where it is. A generation marked " +
            "not installed has no data folder yet."))
        engineHolder = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(engineHolder!!)
        rebuildEngineSwitches()

        root.addView(heading("Rate"))
        root.addView(body(
            "By default this engine follows the rate in the system's own " +
            "text-to-speech screen. Setting a rate here overrides it — worth " +
            "doing when an app asks for a speed you did not choose."))
        val savedRate = PantheraEngine.settings(this).rate
        rateSlider = addSlider(root, "Speech rate", rateSteps(),
            wpmToProgress(savedRate), { rateText(progressToWpm(it)) }) {
            p.edit().putInt(PantheraEngine.settingKey(PantheraEngine.PREF_RATE, PantheraEngine.activeGen(this)), progressToWpm(it)).apply()
        }
        // The switch raises the top of the slider above and nothing else.  A
        // wider slider on its own would have made everyone's existing setting
        // faster the moment they updated, which is the mistake the NVDA driver
        // avoided the same way.
        root.addView(body(
            "Rate boost raises the top of the slider above from ${PantheraEngine.RATE_CEILING} to ${PantheraEngine.RATE_CEILING_BOOST} words per " +
            "minute, and raises the ceiling on the system rate this engine follows. " +
            "The voices stay steady well past anything most people want; nothing " +
            "changes until you ask for more speed."))
        rateBoostCheck = android.widget.CheckBox(this).apply {
            id = View.generateViewId()
            text = "Rate boost"
            isChecked = PantheraEngine.settings(this@SettingsActivity).rateBoost
            setOnCheckedChangeListener { _, checked ->
                val key = PantheraEngine.settingKey(PantheraEngine.PREF_RATE_BOOST,
                                                    PantheraEngine.activeGen(this@SettingsActivity))
                if (checked != p.getBoolean(key, false)) {
                    // commit, not apply: the slider below is re-ranged from the
                    // stored value on the very next line.
                    p.edit().putBoolean(key, checked).commit()
                    retuneRateSlider()
                }
            }
            root.addView(this)
        }

        root.addView(heading("Volume"))
        root.addView(body("System default uses the engine's normal volume while Android " +
            "controls app and device volume. Choose 0 to mute, or adjust in 5 percent steps. " +
            "Leopard and later balance voice loudness; above 90 may distort."))
        val savedVolume = PantheraEngine.volume(this)
        volumeLevels = PantheraEngine.volumeLevels(savedVolume)
        volumeSlider = addSlider(root, "Engine volume", volumeLevels.lastIndex,
            volumeLevels.indexOf(savedVolume), { volumeText(volumeLevels[it]) }) {
            p.edit().putInt(PantheraEngine.settingKey(PantheraEngine.PREF_VOLUME,
                PantheraEngine.activeGen(this)), volumeLevels[it]).apply()
        }

        root.addView(heading("Inflection"))
        root.addView(body("Pitch variation within speech. 50 uses the voice's own default; " +
            "some voices respond less than others. Changes apply to the next request."))
        inflectionSlider = addSlider(root, "Inflection", 100, PantheraEngine.settings(this).inflection,
            { if (it == 50) "50 percent, engine default" else "$it percent" }) {
            p.edit().putInt(PantheraEngine.settingKey(PantheraEngine.PREF_INFLECTION,
                PantheraEngine.activeGen(this)), it).apply()
        }

        val phrasingLabel = heading("Engine phrase breaks").also { root.addView(it) }
        phrasingHelp = body("").also { root.addView(it) }
        phrasingChoice = choice("Engine phrase breaks",
            listOf("Fewest pauses", "Fewer pauses", "More pauses", "Most pauses", "Engine default"),
            PantheraEngine.PHRASING_VALUES.indexOf(PantheraEngine.settings(this).phrasing)) { i ->
            val gen = PantheraEngine.activeGen(this)
            val value = PantheraEngine.PHRASING_VALUES[i]
            if (PantheraEngine.supportsPhrasing(gen) && PantheraEngine.settings(this).phrasing != value)
                p.edit().putString(PantheraEngine.settingKey(PantheraEngine.PREF_PHRASING, gen), value).apply()
        }.also {
            phrasingLabel.labelFor = it.id
            root.addView(it)
        }

        val numberLabel = heading("Numbers").also { root.addView(it) }
        root.addView(body(
            "From seven digits up, the engine reads a number one digit at a " +
            "time, and it drops the leading zero from a version like 0.7.3. " +
            "“Fix what is wrong” repairs those and leaves the rest to the " +
            "engine; “Read out in full” says every number in words."))
        val numberValues = listOf("fix", "words", "off")
        val numberNames = listOf(
            "Fix what is wrong (recommended)",
            "Read out in full",
            "Leave numbers alone")
        val current = PantheraEngine.settings(this).numbers
        numberChoice = choice("How to read numbers", numberNames,
            numberValues.indexOf(current).coerceAtLeast(0)) { i ->
            if (PantheraEngine.settings(this).numbers != numberValues[i])
                p.edit().putString(PantheraEngine.settingKey(PantheraEngine.PREF_NUMBER_STYLE,
                PantheraEngine.activeGen(this)), numberValues[i]).apply()
        }.also {
            numberLabel.labelFor = it.id
            root.addView(it)
        }

        root.addView(heading("Text handling"))
        abbreviationCheck = preferenceCheck(root, "Expand abbreviations",
            PantheraEngine.PREF_ABBREVIATIONS, true)
        root.addView(body("Read abbreviations such as Dr. and XIV as words. Turn off " +
            "to spell their letters. Applies to the selected engine generation."))
        commandCheck = preferenceCheck(root, "Accept embedded speech commands",
            PantheraEngine.PREF_COMMANDS, false)
        root.addView(body("Allow commands in text to change speech, such as [[rate 200]] " +
            "or [[slnc 500]]. Otherwise command blocks are removed. " +
            "Lion ignores input-mode commands."))

    }

    /** One switch per generation this app knows; rebuilt after an import,
     * because "not installed" stops being true the moment one lands. */
    private fun rebuildEngineSwitches() {
        val holder = engineHolder ?: return
        holder.removeAllViews()
        val installed = PantheraEngine.installedGens(this)
        for (gen in PantheraEngine.SUPPORTED_GENERATIONS) {
            holder.addView(android.widget.CheckBox(this).apply {
                if (gen !in installed) {
                    text = "${PantheraEngine.genLabel(gen)}: not installed"
                    isChecked = false
                    isEnabled = false
                    return@apply
                }
                text = PantheraEngine.genLabel(gen)
                isChecked = PantheraEngine.genOffered(this@SettingsActivity, gen)
                setOnCheckedChangeListener { box, checked ->
                    if (!PantheraEngine.setGenOffered(this@SettingsActivity, gen, checked)) {
                        box.isChecked = true
                        android.widget.Toast.makeText(this@SettingsActivity,
                            "Keep at least one engine on.", android.widget.Toast.LENGTH_SHORT).show()
                        return@setOnCheckedChangeListener
                    }
                    PantheraEngine.refreshVoiceCatalogue()
                    rebuildVoices()
                    refreshVoiceButton()
                }
            })
        }
    }

    /** The listed voice that is in use, or -1 when none of them is.
     *
     * -1 matters: with the list filtered to a generation other than the one
     * speaking, nothing is the voice in use, and a radio button that says
     * "checked" of a voice nobody is hearing is a lie the ear cannot catch. */
    private fun preferredVoiceIndex(voices: List<PantheraEngine.VoiceInfo>): Int {
        val gen = PantheraEngine.activeGen(this)
        val saved = PantheraEngine.defaultVoiceName(this, gen)
        return voices.indexOfFirst { it.gen == gen && it.name.equals(saved, true) }.takeIf { it >= 0 }
            ?: voices.indexOfFirst { it.gen == gen && it.name.equals("Fred", true) }.takeIf { it >= 0 }
            ?: voices.indexOfFirst { it.gen == gen }
    }

    /** The button says which voice is in use, so it has to be re-read whenever
     * the choice changes -- from the dialog, or from another screen. */
    private fun refreshVoiceButton() {
        val button = voiceButton ?: return
        val voices = listedVoices
        val labelled = voiceFilter == FILTER_ALL && PantheraEngine.availableGens(this).size > 1
        val at = preferredVoiceIndex(voices)
        val name = voices.getOrNull(at)?.let { if (labelled) it.label else it.name }
        button.text = "Voice: " + (name ?: "none")
    }

    private fun rebuildVoices() {
        val holder = voiceHolder ?: return
        holder.removeAllViews()
        val all = PantheraEngine.allVoices(this)
        if (all.isEmpty()) {
            listedVoices = all
            filterButton = null
            voiceButton = null
            holder.addView(body("No voices in the engine data folder."))
            return
        }
        val gens = PantheraEngine.availableGens(this)
        if (voiceFilter != FILTER_ALL && voiceFilter !in gens) voiceFilter = FILTER_ALL

        // Which generation's voices are listed. One button that opens a list,
        // not a column of radios: the engine is a filter on the choice below
        // it, and giving it the same shape as the choice itself made two
        // lists of radio buttons stacked on one screen, which is exactly as
        // confusing as it sounds. The button says what is set, so it needs no
        // separate label. With one generation present there is nothing to
        // filter and it is not shown.
        if (gens.size > 1) {
            val options = listOf(FILTER_ALL) + gens
            val names = listOf("All engines") + gens.map { PantheraEngine.genLabel(it) }
            filterButton = Button(this).apply {
                id = View.generateViewId()
                text = "Engine: ${names[options.indexOf(voiceFilter).coerceAtLeast(0)]}"
                setOnClickListener {
                    val at = options.indexOf(voiceFilter).coerceAtLeast(0)
                    android.app.AlertDialog.Builder(this@SettingsActivity)
                        .setTitle("Engine")
                        .setSingleChoiceItems(names.toTypedArray(), at) { dialog, which ->
                            dialog.dismiss()
                            if (options[which] != voiceFilter) {
                                voiceFilter = options[which]
                                PantheraEngine.prefs(this@SettingsActivity).edit()
                                    .putString(PREF_VOICE_FILTER, voiceFilter).apply()
                                rebuildVoices()
                            }
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
                holder.addView(this)
            }
        } else filterButton = null

        val voices = if (voiceFilter == FILTER_ALL) all else all.filter { it.gen == voiceFilter }
        listedVoices = voices
        // Generations are named only when more than one is in the list:
        // "Fred (Tiger)" twenty-three times is noise to read and worse to hear.
        val labelled = voiceFilter == FILTER_ALL && gens.size > 1
        val names = voices.map { if (labelled) it.label else it.name }

        // A button that opens the list, not the list itself. Tiger alone has
        // twenty-three voices, and inline they were twenty-three stops to
        // swipe past to reach the rate slider below -- with no way out but
        // through. In a dialog the whole choice is one stop, Back leaves it,
        // and the list scrolls on its own.
        voiceButton = Button(this).apply {
            id = View.generateViewId()
            val at = preferredVoiceIndex(voices)
            text = "Voice: " + (names.getOrNull(at) ?: "none")
            setOnClickListener {
                android.app.AlertDialog.Builder(this@SettingsActivity)
                    .setTitle("Voice")
                    .setSingleChoiceItems(names.toTypedArray(), preferredVoiceIndex(voices)) { dialog, which ->
                        dialog.dismiss()
                        val v = voices[which]
                        if (v.gen != PantheraEngine.activeGen(this@SettingsActivity) ||
                            v.name != PantheraEngine.defaultVoiceName(this@SettingsActivity, v.gen))
                            PantheraEngine.chooseVoice(this@SettingsActivity, v)
                        refreshVoiceButton()
                    }
                    .setNegativeButton("Cancel", null)
                    .show()
            }
            voiceLabel?.labelFor = id
            holder.addView(this)
        }
        holder.addView(body("The sample on the Setup page speaks with this one."))
    }

    // ---- small builders ----------------------------------------------------

    private fun column() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(pad, pad, pad, pad)
    }
    private fun heading(t: String) = TextView(this).apply {
        text = t; textSize = 20f; setPadding(0, pad, 0, pad / 2)
        if (android.os.Build.VERSION.SDK_INT >= 28) isAccessibilityHeading = true
    }
    private fun body(t: String) = TextView(this).apply { text = t; textSize = 15f }
    private fun tabParams(wide: Boolean) =
        if (wide) LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        else LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

    /** A set of radio buttons: one focus stop per option, and each option
     * says its own name and whether it is the one in use -- "Fred, radio
     * button, checked".
     *
     * These were Spinners. A Spinner's collapsed item is a CheckedTextView,
     * so exploring one by touch read a drop-down role and then "not checked"
     * for the very option that was chosen -- two roles for one control, and
     * the one state that matters said backwards. The stock RadioButton owns
     * its label, its focus and its checked state, and says each once. */
    private class Choice(context: android.content.Context) : RadioGroup(context) {
        private var quiet = false
        var onPick: ((Int) -> Unit)? = null

        /** The chosen option's index, or -1 when none is. */
        fun index(): Int = (0 until childCount).indexOfFirst { (getChildAt(it) as RadioButton).isChecked }

        /** Show an option as chosen without treating that as the user's doing:
         * a preference changes because somebody chose it, not because a screen
         * was built or refreshed. -1 clears the choice. */
        fun select(i: Int) {
            quiet = true
            try { if (i in 0 until childCount) check(getChildAt(i).id) else clearCheck() }
            finally { quiet = false }
        }

        /** RadioGroup.isEnabled does not reach its buttons; this does. */
        fun enableAll(enabled: Boolean) {
            isEnabled = enabled
            for (i in 0 until childCount) getChildAt(i).isEnabled = enabled
        }

        init {
            orientation = VERTICAL
            setOnCheckedChangeListener { _, checkedId ->
                if (quiet || checkedId == View.NO_ID) return@setOnCheckedChangeListener
                val i = (0 until childCount).indexOfFirst { getChildAt(it).id == checkedId }
                if (i >= 0) onPick?.invoke(i)
            }
        }
    }

    private fun choice(name: String, items: List<String>, selected: Int,
                       onPick: (Int) -> Unit) = Choice(this).apply {
        id = View.generateViewId()
        tag = name
        for (item in items) addView(RadioButton(this@SettingsActivity).apply {
            id = View.generateViewId()
            text = item
            textSize = 16f
        })
        select(selected)
        this.onPick = onPick
    }

    // View-based equivalent of TG Speechbox's AccessibleSlider: named value,
    // one-step arrows, Home/End, and the stock accessibility range actions.
    private class ValueSlider(context: android.content.Context, private val label: TextView,
                              private val name: String, private val describe: (Int) -> String) : SeekBar(context) {
        fun refreshValue() {
            label.text = describe(progress)
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                contentDescription = name
                stateDescription = describe(progress)
            } else contentDescription = "$name, ${describe(progress)}"
        }
    }

    private fun volumeText(value: Int) = if (value < 0) "System default" else "$value percent"

    private fun addSlider(root: LinearLayout, name: String, limit: Int, value: Int,
            describe: (Int) -> String, save: (Int) -> Unit): ValueSlider {
        val label = body(describe(value)).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        root.addView(label)
        val slider = ValueSlider(this, label, name, describe).apply {
            id = View.generateViewId()
            max = limit
            progress = value
            keyProgressIncrement = 1
            refreshValue()
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar, v: Int, user: Boolean) {
                    refreshValue()
                    if (user) save(v)
                }
                override fun onStartTrackingTouch(s: SeekBar) {}
                override fun onStopTrackingTouch(s: SeekBar) {}
            })
            setOnKeyListener { _, key, event ->
                val target = when (key) {
                    android.view.KeyEvent.KEYCODE_DPAD_LEFT -> (progress - 1).coerceAtLeast(0)
                    android.view.KeyEvent.KEYCODE_DPAD_RIGHT -> (progress + 1).coerceAtMost(max)
                    android.view.KeyEvent.KEYCODE_MOVE_HOME -> 0
                    android.view.KeyEvent.KEYCODE_MOVE_END -> max
                    else -> return@setOnKeyListener false
                }
                if (event.action == android.view.KeyEvent.ACTION_DOWN) {
                    progress = target
                    save(target)
                }
                true
            }
        }
        label.labelFor = slider.id
        root.addView(slider)
        return slider
    }

    private fun preferenceCheck(root: LinearLayout, title: String, key: String,
                                fallback: Boolean) = android.widget.CheckBox(this).apply {
        id = View.generateViewId()
        text = title
        val prefs = PantheraEngine.prefs(this@SettingsActivity)
        fun currentKey() = PantheraEngine.settingKey(key, PantheraEngine.activeGen(this@SettingsActivity))
        fun value() = prefs.getBoolean(currentKey(), prefs.getBoolean(key, fallback))
        isChecked = value()
        // The stock CheckBox owns its label, focus and checked state. Avoid a
        // separate clickable parent or a second accessible label for the row.
        setOnCheckedChangeListener { _, checked ->
            if (checked != value()) prefs.edit().putBoolean(currentKey(), checked).apply()
        }
        root.addView(this)
    }

    private fun rateText(wpm: Int) =
        if (wpm <= 0) "Follow the system's rate" else "$wpm words per minute"
    /** Re-range the rate slider after the boost switch moved its top.
     *
     * The stored rate is read again rather than taken from the slider's current
     * position: with the switch going off, a saved 1100 shows at the new top of
     * 500 while the preference keeps saying 1100, so turning it back on returns
     * the rate the person actually chose. */
    private fun retuneRateSlider() {
        val slider = rateSlider ?: return
        val saved = PantheraEngine.settings(this).rate
        slider.max = rateSteps()
        slider.progress = wpmToProgress(saved)
    }

    /** The top of the rate as it stands, which the boost switch moves. */
    private fun rateCeiling() = PantheraEngine.settings(this).rateCeiling

    private fun rateSteps() = rateCeiling() - RATE_MIN + 1

    /** A saved rate above the current top shows at the top rather than being
     * rewritten: turning the switch off and on again must not cost somebody the
     * 1100 they chose, and `Settings.wpm` clamps when it is read anyway. */
    private fun wpmToProgress(wpm: Int) =
        if (wpm <= 0) 0 else (wpm - RATE_MIN + 1).coerceIn(1, rateSteps())
    private fun progressToWpm(p: Int) =
        if (p == 0) 0 else (p + RATE_MIN - 1).coerceIn(RATE_MIN, rateCeiling())

    // ---- behaviour ---------------------------------------------------------

    private fun refresh() {
        // So the inbox exists for the person about to copy into it over a PC.
        try { PantheraEngine.inboxRoot(this)?.mkdirs() } catch (e: Exception) { /* shared storage absent */ }
        val signature = PantheraEngine.allVoices(this).joinToString { it.id }
        if (voiceSignature != signature) { voiceSignature = signature; rebuildVoices() }
        val verified = PantheraEngine.verified(this)
        testButton.isEnabled = verified
        val voices = PantheraEngine.allVoices(this)
        voicesView.text = if (voices.isEmpty()) "—"
            else voices.joinToString("\n") { "•  ${it.label}" }
        if (verified) status.text = "Engine verified: ${voices.size} voice(s) ready."
    }

    private fun runCheck() {
        status.text = "Checking…"
        Thread {
            val ok = PantheraEngine.checkEngine(this)
            runOnUiThread {
                status.text = if (ok)
                    "Engine found and verified. You can now select Panthera " +
                    "Speech in Text-to-speech settings."
                else
                    "No engine data found.\nUse Extract engine from zip file above, " +
                    "or copy a generation folder (tiger, leopard, snowleopard or " +
                    "lion) holding the extracted Speech and SpeechDictionary.framework " +
                    "folders into:\n" +
                    (PantheraEngine.inboxRoot(this)?.absolutePath
                        ?: "Android/data/com.pantheraspeech.tts/files/${PantheraEngine.DATA_DIR}")
                refresh()
            }
        }.start()
    }

    private fun testSpeak() {
        val gen = PantheraEngine.activeGen(this)
        val voices = PantheraEngine.scanVoices(this, gen)
        val saved = PantheraEngine.defaultVoiceName(this, gen)
        // The voice the settings chose, so the preview previews the settings
        // rather than a hard-coded Fred.
        val voice = voices.firstOrNull { it.name.equals(saved, true) }
            ?: voices.firstOrNull { it.name.equals("Fred", true) }
            ?: voices.firstOrNull()
        if (voice == null) { toast("No voice to speak."); return }
        val text = sampleText.text.toString().ifBlank { "Hello there." }
        val systemRate = Settings.Secure.getInt(contentResolver, "tts_default_rate", 100)
        val wpm = PantheraEngine.settings(this, gen).wpm(systemRate)
        testButton.isEnabled = false
        status.text = "Rendering ${voice.label}…"
        Thread {
            val pcm = PantheraEngine.render(this, voice, text, wpm)
            val n = pcm?.size ?: 0
            val peak = if (n > 0) pcm!!.maxOf { kotlin.math.abs(it.toInt()) } else 0
            Log.i("Panthera", "render ${voice.name}: $n samples, peak $peak")
            if (n > 0) try {
                writeWav(File(filesDir, "last-render.wav"), pcm!!, PantheraEngine.sampleRate())
            } catch (e: Exception) { Log.w("Panthera", "wav dump failed", e) }
            runOnUiThread {
                testButton.isEnabled = true
                status.text = when {
                    n == 0 -> "The sample could not be spoken."
                    peak == 0 -> "The sample is silent. Check the volume setting."
                    else -> "Playing the sample with ${voice.label}."
                }
            }
            if (n > 0 && peak > 0) playPcm(pcm!!, PantheraEngine.sampleRate())
        }.start()
    }

    /** Jump to the system's Text-to-speech settings; fall back if unavailable. */
    private fun openTtsSettings() {
        val tries = listOf(
            Intent("com.android.settings.TTS_SETTINGS"),
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
            Intent(Settings.ACTION_SETTINGS),
        )
        for (i in tries) {
            try { i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); startActivity(i); return }
            catch (e: Exception) { /* try the next */ }
        }
        toast("Couldn't open settings on this device.")
    }

    /** A 16-bit mono WAV, for pulling a rendered utterance off the device. */
    private fun writeWav(file: File, pcm: ShortArray, rate: Int) {
        val dataBytes = pcm.size * 2
        FileOutputStream(file).use { o ->
            fun i32(v: Int) = o.write(byteArrayOf(
                v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte()))
            fun i16(v: Int) = o.write(byteArrayOf(v.toByte(), (v shr 8).toByte()))
            o.write("RIFF".toByteArray()); i32(36 + dataBytes); o.write("WAVE".toByteArray())
            o.write("fmt ".toByteArray()); i32(16); i16(1); i16(1)
            i32(rate); i32(rate * 2); i16(2); i16(16)
            o.write("data".toByteArray()); i32(dataBytes)
            val b = ByteArray(dataBytes); var j = 0
            for (s in pcm) { b[j++] = s.toByte(); b[j++] = (s.toInt() shr 8).toByte() }
            o.write(b)
        }
    }

    private fun playPcm(pcm: ShortArray, rate: Int) {
        // MODE_STREAM, not MODE_STATIC: the streaming path (write after play,
        // blocking) is what the watch actually plays -- MODE_STATIC created a
        // track that routed to the speaker but never made a sound.  Accessibility
        // usage so it goes to the built-in speaker (media does not, on a watch).
        val minBuf = AudioTrack.getMinBufferSize(
            rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(maxOf(minBuf, rate))   // ~0.5 s of headroom
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        Log.i("Panthera", "AudioTrack state=${track.state} min=$minBuf")
        track.play()
        var off = 0
        while (off < pcm.size) {
            val w = track.write(pcm, off, pcm.size - off)   // blocks, pacing playback
            if (w <= 0) { Log.e("Panthera", "AudioTrack.write -> $w"); break }
            off += w
        }
        Log.i("Panthera", "wrote $off/${pcm.size} samples, playState=${track.playState}")
        // A successful write only queues audio. Wait for the playback head,
        // with a deadline, before releasing the remaining buffered speech.
        val deadline = android.os.SystemClock.elapsedRealtime() + off * 1000L / rate + 2000
        while (track.playbackHeadPosition.toLong() < off &&
            android.os.SystemClock.elapsedRealtime() < deadline) {
            try { Thread.sleep(20) } catch (e: InterruptedException) { break }
        }
        Log.i("Panthera", "playback head=${track.playbackHeadPosition}/$off routed=${track.routedDevice?.type}")
        try { track.stop() } finally { track.release() }
    }

    /** Anything in the inbox or the old internal folder goes into protected
     * storage now, with the progress on the Setup page.  The service does
     * the same on its own when it starts, so this is for the person who has
     * just copied a folder over and is looking at the screen. */
    private fun moveDataIn() {
        if (PantheraEngine.migrating) return
        moveStatus?.text = PantheraEngine.migrationNote ?: ""
        val pending = try { PantheraEngine.pendingMoves(this) } catch (e: Exception) { emptyList() }
        if (pending.isEmpty()) return
        val names = pending.joinToString(" and ") { PantheraEngine.genLabel(it.second) }
        moveStatus?.text = "Moving $names into protected storage…"
        moveAnnounced = -1
        Thread({
            PantheraEngine.migrate(this) { gen, done, total ->
                val permille = if (total > 0) (done * 1000 / total).toInt().coerceIn(0, 1000) else 0
                val fifth = permille / 200
                if (fifth != moveAnnounced) {
                    moveAnnounced = fifth
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        val line = "Moving ${PantheraEngine.genLabel(gen)} into protected storage… ${permille / 10}%"
                        moveStatus?.text = line
                        // A screen reader hears the line change only if told.
                        if (fifth in 1..4) try { moveStatus?.announceForAccessibility("${fifth * 20} percent") } catch (e: Throwable) {}
                    }
                }
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                moveStatus?.text = PantheraEngine.migrationNote ?: ""
                try { moveStatus?.announceForAccessibility(moveStatus?.text) } catch (e: Throwable) {}
                refresh(); rebuildVoices(); refreshVoiceButton(); rebuildEngineSwitches()
            }
        }, "panthera-move").start()
    }

    private fun installedVersion(): String =
        try { packageManager.getPackageInfo(packageName, 0).versionName ?: "?" } catch (e: Exception) { "?" }

    private fun checkForUpdates() {
        val installed = installedVersion()
        updateStatus?.text = "Checking…"
        Thread {
            val answer = Updates.check(installed)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                when (answer) {
                    is Updates.Answer.UpToDate ->
                        updateStatus?.text = "You have the newest version, $installed."
                    is Updates.Answer.Failed ->
                        updateStatus?.text = "Could not check: ${answer.reason}."
                    is Updates.Answer.Available -> offerUpdate(answer.release, installed)
                }
                try { updateStatus?.announceForAccessibility(updateStatus?.text) } catch (e: Throwable) {}
            }
        }.start()
    }

    private fun offerUpdate(release: Updates.Release, installed: String) {
        val watch = packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_WATCH)
        updateStatus?.text = "Version ${release.number} is available; you have $installed."
        if (watch) {
            // A watch has no browser to hand the download to, and no file
            // manager to install from.  Say where it is instead.
            android.app.AlertDialog.Builder(this)
                .setTitle("Version ${release.number} is available")
                .setMessage("You have $installed. A watch cannot download and install it " +
                    "on its own; get the APK from ${Updates.RELEASES_PAGE} on a phone or " +
                    "computer and install it from there.")
                .setPositiveButton("Close", null).show()
            return
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("Version ${release.number} is available")
            .setMessage("You have $installed.\n\nDownload opens the new version in your " +
                "browser. When the download finishes, open it from the notification and " +
                "Android installs it; the first time, it asks you to allow the browser to " +
                "install apps.")
            .setPositiveButton("Download") { _, _ -> openUrl(release.apk) }
            .setNeutralButton("Release notes") { _, _ -> openUrl(release.page) }
            .setNegativeButton("Later", null)
            .show()
    }

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            updateStatus?.text = "No browser could open $url."
        }
    }

    // ---- removing engine data ----------------------------------------------

    /** Check off any number of generations, then confirm once for all of them.
     *
     * Multi-choice because somebody clearing space is usually clearing more than
     * one, and a dialog per generation would ask the same frightening question
     * four times.  Sizes are in the list, since "which of these is the 670 MB
     * one" is the actual question being answered. */
    private fun pickRemovals() {
        if (removing) { toast("A removal is already running."); return }
        if (importJob != null) { toast("An import is running; wait for it to finish."); return }
        val gens = PantheraEngine.installedGens(this) +
            PantheraEngine.presentButUnsupportedGens(this)
        if (gens.isEmpty()) {
            removeStatus.text = "There is no engine data to remove."
            toast("No engine data is installed.")
            return
        }
        val labels = gens.map { gen ->
            val bytes = PantheraEngine.removableSize(this, listOf(gen))
            val voices = PantheraEngine.scanVoices(this, gen).size
            "${PantheraEngine.genLabel(gen)} — ${ZipImport.sizeText(bytes)}, $voices voice(s)"
        }.toTypedArray()
        val checked = BooleanArray(gens.size)
        android.app.AlertDialog.Builder(this)
            .setTitle("Remove engine data")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked -> checked[which] = isChecked }
            .setPositiveButton("Remove…") { _, _ ->
                val chosen = gens.filterIndexed { i, _ -> checked[i] }
                if (chosen.isEmpty()) toast("Nothing was selected.") else confirmRemoval(chosen)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Name what goes and what it frees, and say plainly what survives.
     *
     * Deleting hundreds of megabytes the person spent an evening copying over
     * MTP deserves a second question -- and one that says the files are theirs
     * to put back, so the answer is a decision rather than a fright. */
    private fun confirmRemoval(gens: List<String>) {
        val bytes = PantheraEngine.removableSize(this, gens)
        val names = gens.joinToString(", ") { PantheraEngine.genLabel(it) }
        val remaining = PantheraEngine.installedGens(this).filter { it !in gens }
        val after = if (remaining.isEmpty())
            "\n\nThis removes the last generation, so the engine will have no voices " +
            "until you import one again, and apps will stop offering it."
        else "\n\nStill installed afterwards: " +
            remaining.joinToString(", ") { PantheraEngine.genLabel(it) } + "."
        android.app.AlertDialog.Builder(this)
            .setTitle("Remove $names?")
            .setMessage("This deletes the engine files for $names and frees about " +
                        "${ZipImport.sizeText(bytes)}. Your own copy of the speech data is " +
                        "not touched, so you can import it again later." + after)
            .setPositiveButton("Remove") { _, _ -> startRemoval(gens) }
            .setNegativeButton("Cancel") { _, _ -> removeStatus.text = "Nothing was removed." }
            .show()
    }

    /** Off the main thread: it retires worker processes and deletes hundreds of
     * megabytes, either of which would freeze the screen where it stands. */
    private fun startRemoval(gens: List<String>) {
        removing = true
        removeButton.isEnabled = false
        removeStatus.text = "Removing…"
        Thread({
            val freed = try {
                PantheraEngine.removeGenerations(this, gens) { gen ->
                    runOnUiThread { removeStatus.text = "Removing ${PantheraEngine.genLabel(gen)}…" }
                }
            } catch (e: Throwable) {
                Log.w("PantheraSettings", "removal failed", e)
                runOnUiThread {
                    removing = false
                    removeButton.isEnabled = true
                    removeStatus.text = "Removal failed: ${e.message}"
                }
                return@Thread
            }
            runOnUiThread {
                removing = false
                removeButton.isEnabled = true
                val names = gens.joinToString(", ") { PantheraEngine.genLabel(it) }
                removeStatus.text = "Removed $names, freeing ${ZipImport.sizeText(freed)}."
                toast("Removed $names.")
                // The voice list, the gate and the generation switches all move
                // when data goes; rebuild them rather than leave a list naming
                // voices that are not there any more.
                refresh()
                refreshSettings(true)
            }
        }, "panthera-remove").apply { priority = Thread.MIN_PRIORITY }.start()
    }

    private fun toast(t: String) = Toast.makeText(this, t, Toast.LENGTH_SHORT).show()

    private companion object {
        // The engine's own range lives in PantheraEngine, which clamps to it as
        // well; the top moves with the rate-boost switch, so it is asked for
        // rather than held here.
        const val RATE_MIN = PantheraEngine.RATE_FLOOR
        // Which generation the voice list shows: a generation name, or all.
        const val PREF_VOICE_FILTER = "voice_filter"
        const val FILTER_ALL = "all"
        const val REQUEST_ZIP = 41
        // Wear OS answers a document request with this package, whose whole
        // job is to say the feature is not on a watch.
        const val WEAR_STUB = "com.google.android.wearable.frameworkpackagestubs"
        /** The import in flight, if any: one per process, whichever screen
         * instance is showing it. */
        @Volatile private var importJob: ImportJob? = null
        /** The zip being checked, if any, the same way. */
        @Volatile private var importCheck: ImportCheck? = null
    }
}
