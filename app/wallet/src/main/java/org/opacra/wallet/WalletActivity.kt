// SPDX-License-Identifier: BSD-3-Clause
package org.opacra.wallet

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.view.MotionEvent
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.*
import com.google.zxing.BarcodeFormat
import com.google.zxing.MultiFormatWriter
import java.io.File
import java.math.BigInteger
import java.security.SecureRandom
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.Executors

class WalletActivity : Activity() {
    private val night = Color.rgb(7,10,18)
    private val ivory = Color.rgb(246,239,227)
    private val amber = Color.rgb(255,201,139)
    private var screenGeneration=0L
    private val handler = CrashGuard.handler()
    private val prefs by lazy { getSharedPreferences("app", MODE_PRIVATE) }
    private val vault by lazy { Vault(this) }
    private val fingerprint by lazy { FingerprintUnlock(this) }
    private val addressClipboard by lazy { AddressClipboard(this) }
    private val walletPath get() = File(WalletStorage.root(this),"wallet").absolutePath
    private val setupController by lazy { SetupController(this) }
    private var foreground = false
    private var busy = false
    private var opened = false
    private var network = 0
    private var receiveAddress = ""
    private var snapshot = emptyList<String>()
    private var seedWords = emptyList<String>()
    private var statusText = ""
    private var unlockNotice = ""
    private var obscuredGesture = false
    private var startupMaintenancePending = true
    private var column: LinearLayout?=null
    private val activeColumn:LinearLayout get()=checkNotNull(column)
    internal var screenName = ""
        private set
    internal var visibleMessage = ""
        private set
    private var scanner: QrScanner? = null
    internal fun scannerFrames() = scanner?.framesProcessed ?: 0

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        if(android.os.Build.VERSION.SDK_INT>=31) window.setHideOverlayWindows(true)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        if(android.os.Build.VERSION.SDK_INT>=33)setRecentsScreenshotEnabled(false)
        network = prefs.getInt("network",0).let { if(NetworkConfig.valid(it))it else 0 }
        window.decorView.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        // Ignore saved state. Credentials and unfinished sends are never restored.
    }
    override fun onResume() {
        super.onResume(); val returning = !foreground; foreground = true
        WalletSession.observe(this,::retireUi) {if(foreground){busy=false;opened=false;entrance()}}
        if(WalletSession.closing){base("Locking wallet");text("Waiting for wallet cleanup.");return}
        if(returning && !busy) if(opened) home() else entrance()
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && WalletSession.owns(this)) addressClipboard.clearAbandoned()
    }
    override fun dispatchTouchEvent(event:MotionEvent):Boolean {
        if(event.actionMasked==MotionEvent.ACTION_DOWN) obscuredGesture=false
        val mask=MotionEvent.FLAG_WINDOW_IS_OBSCURED or
            (if(android.os.Build.VERSION.SDK_INT>=29) MotionEvent.FLAG_WINDOW_IS_PARTIALLY_OBSCURED else 0)
        if(!obscuredGesture && event.flags and mask != 0) {
            obscuredGesture=true
            val cancel=MotionEvent.obtain(event)
            try {cancel.action=MotionEvent.ACTION_CANCEL;super.dispatchTouchEvent(cancel)}
            finally {cancel.recycle()}
        }
        return if(obscuredGesture) true else super.dispatchTouchEvent(event)
    }
    override fun onPause() {
        addressClipboard.clearOwned()
        super.onPause()
    }
    private fun retireUi() {
        foreground=false
        fingerprint.cancel();addressClipboard.clearOwned()
        opened=false;busy=false;snapshot=emptyList();receiveAddress="";statusText=""
        scanner?.close();scanner=null;seedWords=emptyList()
        screenName="";visibleMessage=""
        clearViews()
        handler.removeCallbacksAndMessages(null)
        setContentView(View(this).apply {setBackgroundColor(night)})
    }
    override fun onStop() {
        WalletSession.release(this)
        retireUi()
        super.onStop()
    }
    override fun onDestroy() { fingerprint.cancel();addressClipboard.clearOwned();scanner?.close();WalletSession.release(this);clearViews();super.onDestroy() }
    override fun onSaveInstanceState(out: Bundle) { /* Never persist view text or a pending send. */ }
    @Deprecated("Framework back navigation")
    override fun onBackPressed() {
        if(busy || !foreground || !WalletSession.owns(this) || WalletSession.closing)return
        if(opened && !BackupConfirmation.accepted(prefs)) {
            message("Complete the three-word backup check before using this wallet.")
            return
        }
        scanner?.close(); scanner=null; seedWords=emptyList()
        if(opened) work("Discarding unfinished send", { NativeWallet.discard() }) { home() } else entrance()
    }
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private fun clearViews() {
        ++screenGeneration
        fun clear(view:View) {
            view.contentDescription=null
            view.setOnClickListener(null);view.setOnLongClickListener(null)
            if(view is EditText)view.text.clear() else if(view is TextView)view.text=""
            if(view is android.view.ViewGroup){for(i in 0 until view.childCount)clear(view.getChildAt(i));view.removeAllViews()}
        }
        column?.let(::clear)
        column=null
    }
    private fun lockWallet() {
        fingerprint.cancel();seedWords=emptyList();snapshot=emptyList();opened=false;busy=false
        WalletSession.invalidate();base("Locking wallet");text("Waiting for wallet cleanup.")
    }
    private fun base(name: String, secure: Boolean = false) {
        fingerprint.cancel();clearViews()
        scanner?.close(); scanner=null;addressClipboard.clearOwned()
        screenName = name; visibleMessage = ""
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(22),dp(18),dp(22),dp(28)); setBackgroundColor(night) }
        val scroll = ScrollView(this).apply { isFillViewport=true; addView(activeColumn) }
        val root=LinearLayout(this).apply {orientation=LinearLayout.VERTICAL;setBackgroundColor(night)}
        root.setOnApplyWindowInsetsListener { v, i -> v.setPadding(0,i.systemWindowInsetTop,0,i.systemWindowInsetBottom); i }
        val banner=TextView(this).apply {
            text=NetworkConfig.banner(network)
            textSize=17f;setTextColor(night);setBackgroundColor(amber);setTypeface(null,Typeface.BOLD)
            setPadding(dp(18),dp(12),dp(18),dp(12));contentDescription=text;isSaveEnabled=false
        }
        root.addView(banner,LinearLayout.LayoutParams(-1,-2))
        root.addView(scroll,LinearLayout.LayoutParams(-1,0,1f));setContentView(root)
        // Every screen remains protected, including recents and recording.
        text("◯  Opacra Wallet", 21, ivory)
        text(name, 24, ivory).setPadding(0,dp(24),0,dp(12))
    }
    private fun text(s: String, size: Int = 16, color: Int = ivory): TextView = TextView(this).apply {
        text=s; textSize=size.toFloat(); setTextColor(color); setPadding(0,dp(6),0,dp(8)); isSaveEnabled=false
        activeColumn.addView(this,LinearLayout.LayoutParams(-1,-2))
    }
    private fun button(s: String, action: () -> Unit): Button = Button(this).apply {
        text=s; textSize=16f; isAllCaps=false; setTextColor(night); backgroundTintList=android.content.res.ColorStateList.valueOf(amber)
        contentDescription=s; isSaveEnabled=false
        activeColumn.addView(this, LinearLayout.LayoutParams(-1,-2).apply { topMargin=dp(8) })
        val session=WalletSession.ticket();val screen=screenGeneration
        setOnClickListener { CrashGuard.run {if(!busy && this@WalletActivity.foreground && WalletSession.current(session) && screen==screenGeneration) action()} }
    }
    private fun pairedButtons(first: String, firstAction: () -> Unit, second: String, secondAction: () -> Unit) {
        val row=LinearLayout(this).apply {orientation=LinearLayout.HORIZONTAL}
        val a=button(first,firstAction);val b=button(second,secondAction)
        activeColumn.removeView(a);activeColumn.removeView(b)
        row.addView(a,LinearLayout.LayoutParams(0,-2,1f).apply {rightMargin=dp(6)})
        row.addView(b,LinearLayout.LayoutParams(0,-2,1f).apply {leftMargin=dp(6)})
        activeColumn.addView(row)
    }
    private fun field(label: String, secret: Boolean = false, number: Boolean = false, recipient: Boolean = false): EditText {
        text(label,14,amber)
        return (if (recipient) RecipientField(this) else EditText(this)).apply {
            setTextColor(ivory); setHintTextColor(Color.GRAY); textSize=17f; contentDescription=label
            isSaveEnabled=false; importantForAutofill=View.IMPORTANT_FOR_AUTOFILL_NO
            inputType=if(secret) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD else if(number) InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions=EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            if(secret){setTextIsSelectable(false); isLongClickable=false}
            if(secret && label.contains("PIN")) {
                inputType=InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
                filters=arrayOf(android.text.InputFilter.LengthFilter(64))
            }
            activeColumn.addView(this,LinearLayout.LayoutParams(-1,-2))
        }
    }
    private fun message(s: String) { visibleMessage=s; text(s,16,amber) }
    private fun failure(s: String) { if(foreground) { base("Needs attention");message(s);button("Back") { if(opened) home() else entrance() } } }
    private fun <T> work(label: String, action: () -> T, cleanup:()->Unit={}, invalidatesSyncOnFailure:Boolean=false, progress:Boolean=false, done: (T) -> Unit) {
        if(busy || !foreground || WalletSession.closing){cleanup();return}
        busy=true; base(label,true); text("Keep this screen open. Sync stops when you leave the app.")
        if(progress) showScanProgress() else activeColumn.addView(ProgressBar(this))
        val ticket=WalletSession.ticket()
        WalletSession.submit(ticket,action,{result ->
            if(foreground && WalletSession.current(ticket)){busy=false;done(result)}
        },{e ->
            if(foreground && WalletSession.current(ticket)){
                busy=false
                val state=(e as? SendStatusChanged)?.state ?: "unverified"
                if(invalidatesSyncOnFailure) snapshot=snapshot.mapIndexed {i,value -> if(i==4)state else value}
                failure(catchUpMessage(state) ?: if(e is IllegalStateException || e is IllegalArgumentException) e.message ?: "Operation failed." else "Operation failed. Check your input and try again deliberately.")}
        },cleanup)
    }
    private fun entrance() {
        try {
            when(setupController.state()) {
                SetupController.State.NEW -> welcome()
                SetupController.State.INCOMPLETE -> {
                    base("Setup interrupted")
                    text("Setup did not finish. No completed wallet exists in this installation. Remove the unfinished setup and try again.")
                    button("Set up again") {work("Removing unfinished setup",{setupController.retryIncomplete();""}){entrance()}}
                }
                SetupController.State.COMPLETE -> {
                    val (storedNetwork,height)=setupController.metadata()
                    check(NetworkConfig.valid(storedNetwork))
                    network=storedNetwork
                    if(startupMaintenancePending) {
                        startupMaintenancePending=false
                        StorageReserve.replenish(this)
                    }
                    PinGate(this).reconcileBoot()
                    check(prefs.edit().putInt("network",network).putLong("restoreHeight",if (prefs.getBoolean("genesisRequested",false) || RescanRequest.pending()) 0L else height).commit())
                    unlock()
                }
                SetupController.State.UNRECOGNIZED -> {
                    base("Wallet protection needs review")
                    text("Existing wallet data or protection was found. It cannot be reset here. This prototype has no migration from older protection formats. Keep your paper backup.")
                }
            }
        }catch(e:AuthStorageProblem){base("Unlock needs storage");text(e.message!!);button("Try again deliberately") {entrance()}}
        catch(e:AuthProblem){base("Wallet protection unavailable");text(e.message ?: "Wallet protection unavailable.")}
        catch(_:Exception){base("Wallet protection unavailable");text("Existing wallet protection is unavailable or changed. It cannot be reset here. Restore from your paper backup on a fresh installation.")}
    }
    private fun welcome() {
        base("Welcome")
        text("Your keys stay on this phone. Opacra can't recover them.")
        button("Create wallet") { setup(false) }; button("Restore wallet") { setup(true) }
        for((value,label) in NetworkConfig.options)if(value!=network)button("Use "+label.lowercase()) {
            if(prefs.edit().putInt("network",value).commit()) {network=value;welcome()}
            else failure("Could not save the selected network. Choose the network again.")
        }
        text("Choose the network before creating or restoring. Foreground sync only.",14)
        button("Licences") {licences()}

    }
    private fun openForDisplay(password:String):String {
        NativeWallet.open(walletPath,password,network,0,"",prefs.getLong("restoreHeight",0))
        return try {NativeWallet.snapshot()} catch (failure:Throwable) {
            try {NativeWallet.close()} catch (cleanup:Throwable) {failure.addSuppressed(cleanup)}
            throw failure
        }
    }
    private fun unlock() {
        base("Unlock wallet",true)
        if(WalletSession.closeNotice.isNotBlank())message(WalletSession.closeNotice)
        if(unlockNotice.isNotBlank()) {message(unlockNotice);unlockNotice=""}
        val pin=field("PIN",true)
        showPinWait("Unlock wallet")
        fingerprint.retiredNotice()?.let {message(it)}
        if(fingerprint.enabled())button("Unlock with fingerprint") {
            fingerprint.authenticate(success={password ->
                if(foreground)work("Unlocking", {
                    openForDisplay(password)
                }){opened=true;snapshot=it.lines();if(BackupConfirmation.accepted(prefs))home() else showWords(true)}
            },failure={if(foreground){if(!fingerprint.enabled()){unlockNotice=it;unlock()} else message(it)}})
        }
        button("Unlock") {
            val chars=pin.text.toString().toCharArray();pin.text.clear()
            work("Unlocking", {
                val password=vault.unlock(chars)
                openForDisplay(password)
            },cleanup={chars.fill('\u0000')}) { opened=true;snapshot=it.lines(); if(BackupConfirmation.accepted(prefs))home() else showWords(true) }
        }
    }
    private fun setup(restore: Boolean) {
        base(if(restore) "Restore wallet" else "Create wallet",true)
        text("Use at least 8 digits. Keep your PIN private.")
        val pin=field("New PIN",true)
        val confirm=field("Repeat PIN",true)
        val words=if(restore)field("25 recovery words",true).apply { setSingleLine(false); minLines=3 } else null
        val height=if(restore)field("Restore height (0 scans from genesis)",number=true).apply { setText("0") } else null
        if(restore)text("An earlier height means a longer scan. A height after your first payment may miss it. The fund index still scans from genesis.",14)
        button(if(restore) "Restore" else "Create") {
            val p=pin.text.toString()
            if(!PinGate.valid(p.toCharArray()) || p!=confirm.text.toString()){message("Use matching PINs with at least 8 digits.");return@button}
            val seed=words?.text?.toString()?.trim()?.lowercase()?.split(Regex("\\s+"))?.joinToString(" ") ?: ""
            val h=if(restore)height?.text?.toString()?.toLongOrNull() else 0L
            if(h==null || h<0 || (restore && seed.split(' ').size!=25)){message("Enter 25 words and a valid restore height.");return@button}
            pin.text.clear();confirm.text.clear();words?.text?.clear()
            work(if(restore) "Restoring wallet" else "Creating wallet", {
                setupController.begin()
                try {
                    val password=vault.create(p.toCharArray())
                    NativeWallet.open(walletPath,password,network,if(restore)2 else 1,seed,h)
                    LifecycleCheckpoint.reached("setup.wallet")
                    NativeWallet.flush()
                    LifecycleCheckpoint.reached("setup.rings")
                    val closeNotice=NativeWallet.close()
                    check(closeNotice.isEmpty()) {closeNotice}
                    LifecycleCheckpoint.reached("setup.closed")
                    check(BackupConfirmation.save(prefs,restore))
                    LifecycleCheckpoint.reached("setup.preferences")
                    setupController.finish(network,h)
                    NativeWallet.open(walletPath,password,network,0,"",h)
                    LifecycleCheckpoint.reached("setup.open")
                    NativeWallet.snapshot()
                }catch(e:Exception){
                    try {NativeWallet.close()}catch(_:Exception){}
                    throw e
                }
            }) {
                opened=true;snapshot=it.lines()
                if (!prefs.edit().putInt("network",network).putLong("restoreHeight",h).commit()) {
                    unlockNotice="Could not save setup preferences. Check the wallet before continuing."
                    lockWallet();return@work
                }
                if(restore)home() else showWords(true)
            }
        }
        button("Cancel") { welcome() }
    }
    private fun showWords(setup: Boolean) {
        work("Opening recovery words", { NativeWallet.seed() }) { seed ->
            seedWords=seed.split(' ')
            base("Recovery words",true)
            text("Write these 25 words on paper, in order. Never share them. Screenshots are blocked.")
            text(seedWords.mapIndexed { i,w -> "${i+1}. $w" }.joinToString("\n"),17)
            if(setup)button("I wrote them on paper") { confirmWords() }
            else button("Hide words") { seedWords=emptyList();home() }
        }
    }
    private fun confirmWords() {
        val positions=seedWords.indices.shuffled(SecureRandom()).take(3)
        var step=0
        fun question() {
            base("Check your backup",true)
            val position=positions[step]
            text("Tap word ${position+1}. Check ${step+1} of 3.")
            seedWords.distinct().shuffled(SecureRandom()).forEach { candidate -> button(candidate) {
                if(candidate!=seedWords[position])message("That word does not match. Check your paper backup.")
                else if(++step==3){
                    seedWords=emptyList()
                    if(BackupConfirmation.save(prefs,true)) home()
                    else failure("Could not save backup confirmation. Check the recovery words again.")
                }
                else question()
            } }
        }
        question()
    }
    private fun endpoint() = NetworkConfig.endpoint(network,prefs.getString("node.$network",null))
    private fun currentScan() = snapshot.getOrNull(4)=="1" && !RescanRequest.pending()
    private fun nodeCatchUp():String? = catchUpMessage(snapshot.getOrNull(4))
    private fun catchUpMessage(status:String?):String? {
        val state=status?.split('|') ?: return null
        if (state.size!=3 || state[0]!="catching") return null
        return "Node catching up. Height ${state[1]}, target ${state[2]}. Confirmations are unverified."
    }
    private fun home() {
        if(opened && !BackupConfirmation.accepted(prefs)) {showWords(true);return}
        base("Home")
        val payments = PaymentStatus.read()
        val current = currentScan()
        if(snapshot.size>=5) {
            text((if (current) "" else "Last known balance: ") + Policy.display(snapshot[1]),26)
            text((if (current) "Available: " else "Last known available: ") + Policy.display(snapshot[2]))
            val locked=BigInteger(snapshot[1])-BigInteger(snapshot[2])
            text("Locked: ${Policy.display(locked.toString())}")
            if(locked.signum()>0)text("Received coins need 10 blocks, about 5 minutes. Mined coins need 60 blocks.",14)
            text("Wallet height ${snapshot[3]}")
            val catching=nodeCatchUp()
            message(when {
                current -> "Synced this session. Before signing, the wallet checks ring members against its local fund-output index. That index depends on the chain history supplied by your chosen node."
                catching!=null -> catching
                snapshot[4]=="unverified" -> "Sync could not verify the selected tip. Sync again or rescan from genesis."
                else -> "Fund index incomplete or not checked this session. Sync fully before sending."
            })
        }
        if(statusText.isNotBlank()){message(statusText);statusText=""}
        val storageIssue=NativeWallet.storageStatus()
        if(storageIssue.isNotBlank())message(storageIssue)
        button("Sync now") { sync(false) }
        paymentWarnings(payments)
        button("Send") {send()}.isEnabled=storageIssue.isBlank() && !payments.pausesSends && current
        button("Receive") {receive(false)}
        pairedButtons("History",{history()},"Settings",{settings()})
        snapshot.drop(5).takeLast(2).reversed().forEach { row ->
            val p=row.split('|');if(p.size==7)text("${if(p[1]=="0")"Received" else "Outgoing"} ${Policy.display(p[2])} · ${payments.label(p, current)}",14)
        }
        button("Lock wallet") {lockWallet()}
    }
    private fun sync(rescan: Boolean) {
        snapshot=snapshot.mapIndexed { i,s -> if(i==4) "0" else s }
        if (rescan) try { RescanRequest.request() } catch (e: Exception) {
            failure(e.message ?: "Could not save the rescan request. Sending is paused."); return
        }
        if(!NetworkConfig.fixture(network) && prefs.getString("nodeConsent",null)!=endpoint()) {
            base("Node privacy")
            text(if(network==0 && endpoint()==NetworkConfig.endpoint(0,null))
                "Your wallet uses the project node for chain history. You can choose your own trusted node in Settings. The node sees your IP address and when you sync or send."
                else "Use a node you trust. Your wallet relies on it for chain history. It sees your IP address and when you sync or send.")
            text(endpoint().ifEmpty {"No testnet node selected. Set your own testnet node in Settings."})
            button("Accept and sync") {
                if (prefs.edit().putString("nodeConsent",endpoint()).commit()) sync(false)
                else failure("Could not save node consent. Sync was stopped.")
            }
            button("Choose node") {settings()}
            button("Cancel") {home()}
            return
        }
        if(endpoint().startsWith("https://") && !PlatformTrust.available){failure("Android system certificate store is unavailable. HTTPS is disabled.");return}
        val fullRescan=RescanRequest.pending()
        work(if(fullRescan)"Rescanning from genesis" else "Syncing", {
            NativeWallet.configure(endpoint())
            NativeWallet.refresh(fullRescan)
            NativeWallet.snapshot()
        },progress=true) {snapshot=it.lines();home()}
    }
    private fun receive(next: Boolean) {
        work("Preparing receive address", { NativeWallet.address(next) }) { receiveAddress=it;receiveScreen() }
    }
    private fun receiveScreen() {
        base("Receive")
        text("Check the address on your own screen before sharing it.",14)
        val qr=ImageView(this)
        activeColumn.addView(qr,LinearLayout.LayoutParams(dp(260),dp(260)).apply { gravity=android.view.Gravity.CENTER_HORIZONTAL })
        fun updateQr(payload: String) {
            val matrix=MultiFormatWriter().encode(payload,BarcodeFormat.QR_CODE,480,480)
            val pixels=IntArray(480*480) { if(matrix[it%480,it/480])Color.BLACK else Color.WHITE }
            qr.setImageBitmap(Bitmap.createBitmap(pixels,480,480,Bitmap.Config.ARGB_8888))
        }
        updateQr("opacra:$receiveAddress")
        text(receiveAddress,15)
        button("Copy address") {
            if (addressClipboard.copy(receiveAddress)) message("Address copied. It clears after 60 seconds while the app is running, or when you leave this screen. Check the first and last 6 characters after pasting.")
            else message("Could not copy the address.")
        }
        button("Share address") {
            startActivity(android.content.Intent.createChooser(android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                type="text/plain";putExtra(android.content.Intent.EXTRA_TEXT,receiveAddress)
            },"Share public address"))
        }
        val amount=field("Optional requested amount (OPCA)",number=true)
        button("Update QR") { try { Policy.atomic(amount.text.toString());updateQr("opacra:$receiveAddress?tx_amount=${amount.text}") }catch(_: Exception){message("Enter a valid amount with up to 12 decimals.")} }
        button("New address") { receive(true) };button("Home") { home() }
    }
    private fun paymentWarnings(payments: PaymentStatus) {
            val records=payments.records
            if (records == null) {
                message("Outgoing payments: Status unknown. Payment safety records need review. Sending is paused. You can still sync and view the wallet.")
                return
            }
            val atCapacity=payments.atCapacity
            if(atCapacity)message(UNRESOLVED_CAPACITY)
            records.filter {it.state==RelayState.ARMED || it.state==RelayState.UNKNOWN}.forEach {r ->
                message(OUTCOME_UNKNOWN)
                text("Transaction ID: "+r.txid,14)
                if(r.acknowledged)text("Acknowledged, still unknown.",14)
                else button("Review unknown payment") {unknownPayment(r)}
            }
    }
    private fun unknownPayment(record:SendRecord) {
        base("Unknown payment")
        text(OUTCOME_UNKNOWN);text("Transaction ID: "+record.txid,14)
        button("Sync to check") {sync(false)}
        button("Acknowledge unresolved payment") {
            base("Acknowledge unknown payment",true);text(OUTCOME_UNKNOWN)
            text("This does not cancel the payment or send it again. It permits you to prepare a separate payment deliberately.")
            val pin=field("PIN",true);showPinWait("Acknowledge unknown payment")
            val ticket=WalletSession.ticket()
            button(ACKNOWLEDGEMENT) {
                val chars=pin.text.toString().toCharArray();pin.text.clear()
                work("Saving acknowledgement",{NativeWallet.acknowledgeSend(record.attempt,chars,ticket)},cleanup={chars.fill('\u0000')}){home()}
            }
            button("Cancel") {home()}
        }
        button("Home") {home()}
    }
    private fun send() {
        base("Send")
        val address=field("Recipient address", recipient=true)
        val endpoints=text("Check the full recipient address before sending.",18,amber)
        val amount=field("Amount (OPCA)",number=true)
        val all=CheckBox(this).apply { text="Send all unlocked OPCA";setTextColor(ivory);isSaveEnabled=false;activeColumn.addView(this) }
        fun setPayment(raw: String) {
            try {
                val p=Policy.payment(raw)
                all.isChecked=false
                amount.setText(p.amount.orEmpty())
                address.setText(p.address)
                endpoints.text="${p.address.take(6)} … ${p.address.takeLast(6)}"
            }catch(_: Exception){message("Invalid payment request.")}
        }
        button("Paste address") {
            val copied=getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString()
            if(copied.isNullOrBlank()) message("The clipboard is empty. Copy the recipient address first, or scan its QR code.") else setPayment(copied)
        }
        button("Scan QR") {
            scanner?.close()
            scanner=QrScanner(this) { raw -> scanner?.close();scanner=null;setPayment(raw) }
            scanner?.open(activeColumn) { message(it) }
        }
        button("Review payment") {
            val destination=address.text.toString().trim()
            if(!NativeWallet.addressValid(destination,if(network==1)1 else 0)){message("Address does not match this network.");return@button}
            val sweep=all.isChecked
            val atomic=try { if(sweep)"0" else Policy.atomic(amount.text.toString()) }catch(_: Exception){message("Enter a valid amount with up to 12 decimals.");return@button}
            work("Syncing and preparing payment", {
                val fresh=NativeWallet.prepareFresh(destination,atomic,sweep)
                fresh to NativeWallet.snapshot()
            },invalidatesSyncOnFailure=true) { (prepared,latest) ->
                snapshot=latest.lines()
                val parts=prepared.display.lines();base("Confirm send")
                text("Recipient",14,amber);text(destination,16)
                text("Amount: ${Policy.display(parts[0])}");text("Fee: ${Policy.display(parts[1])}")
                text("Total: ${Policy.display((BigInteger(parts[0])+BigInteger(parts[1])).toString())}")
                text("Check the full address. A failed send is never automatically signed or retried.",14)
                button("Send confirmed transaction") {
                    work("Sending once", { NativeWallet.commit(prepared.digest) },invalidatesSyncOnFailure=true) { statusText=it;reloadHome() }
                }
                button("Cancel transaction") { work("Discarding",{NativeWallet.discard()}) {home()} }
            }
        }
        button("Home") { home() }
    }
    override fun onRequestPermissionsResult(request: Int, permissions: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(request, permissions, results);scanner?.permissionResult(request,results)
    }
    private fun reloadHome() { work("Updating balance", {NativeWallet.snapshot()}) {snapshot=it.lines();home()} }
    private fun history() {
        base("History")
        val payments=PaymentStatus.read()
        paymentWarnings(payments)
        nodeCatchUp()?.let {message(it)}
        val current=currentScan()
        val rows=snapshot.drop(5)
        val outgoingIds=rows.map {it.split('|')}.filter {it.size==7 && it[1]!="0"}.mapTo(mutableSetOf()) {it[0]}
        for (record in payments.withoutHistory(outgoingIds)) {
            text("Outgoing payment · "+payments.journalLabel(record,current))
            text(record.createdUtc+" · "+record.txid,14)
        }
        if(rows.isEmpty() && payments.records?.isEmpty()==true)text("No transactions yet.")
        rows.reversed().forEach { row ->
            val p=row.split('|')
            if(p.size==7) {
                val certainty=payments.label(p,current)
                button("${if(p[1]=="0")"Received" else "Outgoing"} ${Policy.display(p[2])}\n$certainty · ${utc(p[5])}") { detail(p) }
            }
        }
        button("Home") {home()}
    }
    private fun detail(p: List<String>) {
        val certainty=PaymentStatus.read().label(p,currentScan())
        base("Transaction details")
        nodeCatchUp()?.let {message(it)}
        text(if(p[1]=="0")"Incoming" else "Outgoing")
        text(Policy.display(p[2]),22);text("Fee: ${Policy.display(p[3])}");text(certainty);text(utc(p[5]))
        text("Transaction ID",14,amber);text(p[0],15)
        text("Only addresses can be copied to the clipboard.",14)
        button("History") {history()}
    }
    private fun utc(seconds: String):String {
        val epoch=seconds.toLongOrNull()?.takeIf {it>=0} ?: return "Time unavailable"
        return try {
            DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss 'UTC'").withZone(ZoneOffset.UTC).format(Instant.ofEpochSecond(epoch))
        } catch (_:java.time.DateTimeException) {"Time unavailable"}
    }
    private fun authenticate(title: String, action: (String) -> Unit) {
        base(title,true);val pin=field("PIN",true);showPinWait(title)
        button("Continue") {
            val chars=pin.text.toString().toCharArray();pin.text.clear()
            work("Checking PIN", { vault.unlock(chars) },cleanup={chars.fill('\u0000')}) { action(it) }
        }
        button("Cancel") {settings()}
    }
    private fun settings() {
        base("Settings")
        text(NetworkConfig.banner(network))
        text("Change network only when creating or restoring a fresh wallet.",14)
        if(network==0 && endpoint()==NetworkConfig.endpoint(0,null))text("Your wallet uses the project node for chain history. You can choose your own trusted node in Settings. The node sees your IP address and when you sync or send.",14)
        NetworkConfig.fixtureRoutes(network).forEach { (label, route) ->
            button(label) {
                snapshot=snapshot.mapIndexed {i,value -> if(i==4)"0" else value}
                work("Selecting local test route", { NativeWallet.configure(route) }) {
                    snapshot=snapshot.mapIndexed { i, value -> if (i==4) "0" else value }
                    if (prefs.edit().putString("node.$network",route).commit()) settings()
                    else {unlockNotice="Could not save the test route. Check the selected node.";lockWallet()}
                }
            }
        }
        val node=field("Node URL").apply {setText(endpoint());isEnabled=!NetworkConfig.fixture(network)}
        if(!NetworkConfig.fixture(network) && endpoint().startsWith("http://"))
            text("Unencrypted connection. Use it only for your own node on a network you trust, such as home Wi-Fi.",14)
        val http=CheckBox(this).apply {text="Allow unencrypted HTTP to this local node";setTextColor(ivory);isChecked=false;activeColumn.addView(this);visibility=if(NetworkConfig.fixture(network))View.GONE else View.VISIBLE}
        text("Use a node you trust. Your wallet relies on it for chain history. It sees your IP address and when you sync or send.",14)
        button("Save node") {
            try {val url=Policy.node(node.text.toString().trim(),http.isChecked || NetworkConfig.fixture(network))
                base("Confirm node")
                text(url)
                if(url.startsWith("http://"))
                    text("This connection is not encrypted. Use it only for your own node on a network you trust, such as home Wi-Fi.")
                text("Use a node you trust. Your wallet relies on it for chain history. It sees your IP address and when you sync or send.")
                button("Use this node") {
                    snapshot=snapshot.mapIndexed {i,value -> if(i==4)"0" else value}
                    work("Saving node",{NativeWallet.configure(url)}) {
                        if(!NetworkConfig.fixture(network) && !prefs.edit().putString("node.$network",url).remove("nodeConsent").commit()) {
                            unlockNotice="Could not save the selected node. Check it before syncing."
                            lockWallet();return@work
                        }
                        snapshot=snapshot.mapIndexed {i,s -> if(i==4)"0" else s}
                        settings();message("Node saved. Sync before sending.")
                    }
                }
                button("Cancel") { settings() }
            } catch(e: Exception){message(e.message ?: "Invalid node URL.")}
        }
        button("Change PIN") { authenticate("Confirm current PIN") {password ->
            base("Change PIN",true);val p=field("New PIN",true);val repeat=field("Repeat PIN",true)
            button("Save new PIN") save@{
                val a=p.text.toString();if(!PinGate.valid(a.toCharArray())||a!=repeat.text.toString()){message("Use matching PINs with at least 8 digits.");return@save}
                p.text.clear();repeat.text.clear();work("Changing PIN",{vault.replace(a.toCharArray(),password)}){settings();message("PIN changed.")}
            }
        } }
        button(if(fingerprint.enabled())"Disable fingerprint" else "Enable fingerprint") {authenticate("Confirm PIN for fingerprint") {password ->
            if(fingerprint.enabled()){val gone=fingerprint.disable();settings();message(if(gone)"Fingerprint disabled." else "Fingerprint could not be disabled completely. Try again.")}
            else fingerprint.authenticate(password,success={if(foreground){settings();message("Fingerprint enabled. Your PIN remains available.")}},failure={if(foreground){settings();message(it)}})
        }}
        button("Show recovery words") {authenticate("Confirm PIN to show words") {showWords(false)}}
        button("Rescan from genesis") {base("Confirm rescan");text("Rebuild the wallet and fund index from genesis. Keep the app open. Sending stays blocked until it finishes.");button("Start full rescan"){sync(true)};button("Cancel"){settings()}}
        button("About") {base("About");text("Opacra Wallet ${BuildConfig.VERSION_NAME}");text("New app and JNI code: BSD 3-Clause. Core and dependency notices are included with the source.");text("https://opacra.org").apply {android.text.util.Linkify.addLinks(this,android.text.util.Linkify.WEB_URLS);setLinkTextColor(amber)};text("Early release. Keep small amounts on the phone; keep the desktop wallet as your main wallet. No mining, analytics, background sync or automatic send retries. Payment proofs and Tor are not available yet.");button("Settings"){settings()}}
        button("Licences") {licences()}
        button("Home") {home()}
    }
    private fun licences() {
        base("Licences")
        text(assets.open("NOTICE.txt").bufferedReader().use {it.readText()},14)
        val index=org.json.JSONArray(assets.open("licences.json").bufferedReader().use {it.readText()})
        for(i in 0 until index.length()) {
            val item=index.getJSONObject(i)
            button(item.getString("title")) {licenceText(item.getString("title"),item.getString("asset"),0)}
        }
        button(if(opened)"Settings" else "Welcome") {if(opened)settings() else welcome()}
    }
    private fun licenceText(title:String,asset:String,page:Int) {
        val all=assets.open(asset).bufferedReader().use {it.readText()}
        val count=(all.length+5999)/6000
        base("Licence text");text(title,17);text("Page ${page+1} of $count",14)
        text(all.substring(page*6000,minOf(all.length,(page+1)*6000)),14)
        if(page>0)button("Previous page"){licenceText(title,asset,page-1)}
        if(page+1<count)button("Next page"){licenceText(title,asset,page+1)}
        button("Licences"){licences()}
    }
    // Display only: reads the scan's block counter once a second while this sync screen is showing.
    private fun showScanProgress() {
        text("The first sync of a new or restored wallet scans the whole chain. On a phone this can take a while.",14)
        val status=text("Connecting to the node",15,amber)
        val bar=ProgressBar(this,null,android.R.attr.progressBarStyleHorizontal).apply {isIndeterminate=true;max=1000}
        activeColumn.addView(bar,LinearLayout.LayoutParams(-1,-2))
        val screen=screenGeneration;val name=screenName
        fun update() {
            if(!foreground || !busy || screen!=screenGeneration || screenName!=name)return
            val parts=try {NativeWallet.scanProgress().split('|')} catch(_:Throwable) {emptyList()}
            val done=parts.getOrNull(0)?.toLongOrNull() ?: 0L
            val total=parts.getOrNull(1)?.toLongOrNull() ?: 0L
            if(total>0) {
                val shown=minOf(done,total)
                bar.isIndeterminate=false;bar.progress=((shown*1000)/total).toInt()
                status.text=if(done>=total)"Checking the result" else "Block %,d of %,d (%d%%)".format(shown,total,shown*100/total)
            }
            handler.postDelayed({update()},1000)
        }
        update()
    }
    private fun showPinWait(expectedScreen:String) {
        val status=text("",16,amber)
        val ticket=WalletSession.ticket();val screen=screenGeneration
        fun update() {
            if(!foreground || !WalletSession.current(ticket) || screen!=screenGeneration || screenName!=expectedScreen)return
            try {val seconds=PinGate(this).remainingSeconds();status.text=if(seconds>0)"PIN attempts are paused. Wait $seconds seconds." else ""}
            catch(e:AuthProblem){status.text=e.message ?: "PIN protection unavailable."}
            handler.postDelayed({update()},1000)
        }
        update()
    }
}
