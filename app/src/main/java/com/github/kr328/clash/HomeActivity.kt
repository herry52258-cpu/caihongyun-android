package com.github.kr328.clash

import android.animation.ObjectAnimator
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.animation.LinearInterpolator
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.github.kr328.clash.core.model.ProxySort
import com.github.kr328.clash.remote.Remote
import com.github.kr328.clash.util.startClashService
import com.github.kr328.clash.util.stopClashService
import com.github.kr328.clash.util.withClash
import com.github.kr328.clash.util.withProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

class HomeActivity : AppCompatActivity() {

    private val vpnPermission = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) startClashService()
    }

    private lateinit var nodeName: TextView
    private lateinit var subStatus: TextView
    private lateinit var statusMain: TextView
    private lateinit var statusSub: TextView
    private lateinit var connectBtn: TextView
    private lateinit var ring: ImageView
    private lateinit var cat: ImageView
    private lateinit var ringAnim: ObjectAnimator

    private var connecting = false
    private var connectStartAt = 0L
    private var selectorGroup: String? = null
    private var nodeDialogReload: (() -> Unit)? = null
    private var webOverlay: WebView? = null
    private var trialWelcomeShown = false
    private var expiredPromptShown = false

    private val density by lazy { resources.displayMetrics.density }
    private fun dp(v: Int) = (v * density).toInt()

    companion object {
        // 必须与面板 v2_settings.try_out_plan_id 一致（体验卡套餐 id）
        private const val TRIAL_PLAN_ID = 12
        private const val KEY_TRIAL_WELCOMED = "trial_welcomed"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (!SetupActivity.isSetupDone(this)) {
            startActivity(Intent(this, SetupActivity::class.java))
            finish()
            return
        }

        setContentView(buildLayout())
        startStatePolling()
        // 启动检查新版本（有更新弹框，可一键在线更新）
        Updater.checkAndPrompt(this)
    }

    override fun onBackPressed() {
        if (webOverlay != null) { closeWeb(); return }
        super.onBackPressed()
    }

    override fun onResume() {
        super.onResume()
        if (!::subStatus.isInitialized) return
        // 每次回到首页刷新订阅状态（体验倒计时 / 会员到期 / 升级后立即变化）
        refreshSubscription()
        LineRefresh.onLinesUpdated = {
            if (!isDestroyed) nodeDialogReload?.invoke()
        }
        // 打开首页、从后台回到首页时自动重拉线路（60 秒节流，失败不提示）
        LineRefresh.scheduleAuto(this)
    }

    override fun onDestroy() {
        nodeDialogReload = null
        if (LineRefresh.onLinesUpdated != null) LineRefresh.onLinesUpdated = null
        super.onDestroy()
    }

    // ---------------- 订阅 / 免费体验状态 ----------------

    private fun refreshSubscription() {
        if (webOverlay != null) return
        val token = getSharedPreferences(SetupActivity.PREFS_NAME, Context.MODE_PRIVATE)
            .getString(SetupActivity.KEY_AUTH_TOKEN, null)
        if (token.isNullOrEmpty()) {
            subStatus.text = "🎁 开通彩虹猫会员 · 解锁全部节点"
            return
        }
        lifecycleScope.launch {
            try {
                val (c, r) = withContext(Dispatchers.IO) {
                    SetupActivity.httpApiRequest("GET", "/api/v1/user/info", mapOf("Authorization" to token))
                }
                if (c != 200) return@launch
                val d = JSONObject(r).optJSONObject("data") ?: return@launch
                val planId = d.optInt("plan_id", 0)
                val expired = d.optLong("expired_at", 0L)          // 秒；null/0 = 无到期
                val total = d.optLong("transfer_enable", 0L)
                val used = d.optLong("u", 0L) + d.optLong("d", 0L)
                val now = System.currentTimeMillis() / 1000
                val remainSec = expired - now
                val remainBytes = (total - used).coerceAtLeast(0)
                val trafficUsedUp = total > 0 && used >= total
                val remainDisplay = if (remainBytes >= 1073741824)
                    "%.2fG".format(remainBytes / 1073741824.0)
                    else "${remainBytes / 1048576}M"
                val isTrial = planId == TRIAL_PLAN_ID

                when {
                    // 无有效订阅（体验已被清 / 从未开通）
                    expired == 0L && planId == 0 -> {
                        subStatus.text = "🎁 免费体验已结束 · 点右侧升级畅享"
                        maybeShowExpiredPrompt(trial = true, trafficUsedUp = false)
                    }
                    // 时间已到期（体验/会员到点）
                    expired != 0L && remainSec <= 0 -> {
                        subStatus.text = if (isTrial) "⏰ 体验已结束 · 点右侧升级畅享"
                            else "⏰ 会员已到期 · 点右侧续费"
                        maybeShowExpiredPrompt(trial = isTrial, trafficUsedUp = false)
                    }
                    // 流量用完（时间没到，但用着用着断了）—— 关键转化点
                    trafficUsedUp -> {
                        subStatus.text = if (isTrial) "⚠️ 体验流量已用完 · 升级解锁不限速"
                            else "⚠️ 流量已用完 · 升级/续费解锁不限速"
                        maybeShowExpiredPrompt(trial = isTrial, trafficUsedUp = true)
                    }
                    // 不限时流量包（expired_at 为空但有有效套餐，流量未用完）
                    expired == 0L && planId > 0 -> {
                        subStatus.text = "⏰ 不限时流量 · 剩 $remainDisplay 流量"
                    }
                    // 体验中：倒计时 + 剩余流量
                    isTrial -> {
                        val h = remainSec / 3600
                        val m = (remainSec % 3600) / 60
                        val left = if (h > 0) "${h}小时${m}分" else "${m}分钟"
                        subStatus.text = "🎁 免费体验中 · 剩 $left · $remainDisplay"
                        maybeShowTrialWelcome()
                    }
                    // 付费会员
                    else -> {
                        val days = remainSec / 86400
                        subStatus.text = if (days > 3650) "👑 永久会员 · 剩 $remainDisplay 流量"
                            else "👑 会员有效 · 剩 $days 天 · $remainDisplay"
                    }
                }
            } catch (_: Exception) { /* 网络波动忽略，保留原文案 */ }
        }
    }

    // 首启一次性：告诉新用户已获赠免费体验
    private fun maybeShowTrialWelcome() {
        val prefs = getSharedPreferences(SetupActivity.PREFS_NAME, Context.MODE_PRIVATE)
        if (trialWelcomeShown || prefs.getBoolean(KEY_TRIAL_WELCOMED, false)) return
        trialWelcomeShown = true
        prefs.edit().putBoolean(KEY_TRIAL_WELCOMED, true).apply()
        AlertDialog.Builder(this)
            .setTitle("🎉 已送你 1 天免费体验")
            .setMessage("新用户专享免费体验，全部节点畅连。\n\n点「🚀 一键连接」立即开启；体验流量用完或到期后，可随时升级会员，解锁不限速专线与更多流量。")
            .setPositiveButton("立即体验") { di, _ -> di.dismiss() }
            .setNegativeButton("了解会员") { _, _ ->
                startActivity(Intent(this@HomeActivity, PurchaseActivity::class.java))
            }
            .show()
    }

    // 到期/流量用完提醒：每次打开 app 至多提醒一次，引导升级
    private fun maybeShowExpiredPrompt(trial: Boolean, trafficUsedUp: Boolean) {
        if (expiredPromptShown) return
        expiredPromptShown = true
        val title = when {
            trial && trafficUsedUp -> "免费体验流量已用完"
            trial -> "免费体验已结束"
            trafficUsedUp -> "流量已用完"
            else -> "会员已到期"
        }
        val msg = when {
            trial && trafficUsedUp -> "你的免费体验流量已用完，连接已断开。升级彩虹猫会员，畅享不限速专线、全部节点与更多流量。"
            trial -> "你的 1 天免费体验已结束。升级彩虹猫会员，畅享不限速专线、全部节点与更多流量。"
            trafficUsedUp -> "本期流量已用完，连接已断开。升级或续费即可恢复不限速专线。"
            else -> "会员已到期，续费即可继续使用全部节点与不限速专线。"
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(msg)
            .setPositiveButton("立即升级") { _, _ ->
                startActivity(Intent(this@HomeActivity, PurchaseActivity::class.java))
            }
            .setNegativeButton("稍后", null)
            .show()
    }

    // ---------------- UI ----------------

    private fun rounded(color: Int, radius: Int, stroke: Int = 0, strokeColor: Int = 0) =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radius).toFloat()
            if (stroke > 0) setStroke(dp(stroke), strokeColor)
        }

    private fun gradientPill(radius: Int, colors: IntArray) =
        GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, colors).apply {
            cornerRadius = dp(radius).toFloat()
        }

    private fun buildLayout(): View {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#0d0b18")) }

        // top rainbow strip
        root.addView(View(this).apply {
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(0xFFff1e6e.toInt(), 0xFFffe500.toInt(), 0xFF00f076.toInt(), 0xFF00c8ff.toInt(), 0xFFc433ff.toInt())
            )
        }, FrameLayout.LayoutParams(MATCH_PARENT, dp(4)))

        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(22), dp(18), dp(22))
        }
        root.addView(col, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))

        // top bar: node chip + menu
        val topBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val nodeChip = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(0x14FFFFFF, 16, 1, 0x1AFFFFFF)
            setPadding(dp(14), dp(11), dp(14), dp(11))
            setOnClickListener { pickNode() }
        }
        nodeChip.addView(TextView(this).apply { text = "🌐"; textSize = 17f }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = dp(10) })
        nodeName = TextView(this).apply { text = "选择节点"; setTextColor(Color.WHITE); textSize = 15f; setTypeface(typeface, android.graphics.Typeface.BOLD) }
        nodeChip.addView(nodeName, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        nodeChip.addView(TextView(this).apply { text = "⌄"; setTextColor(Color.parseColor("#9b93b8")); textSize = 16f })
        topBar.addView(nodeChip, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))

        val menuBtn = TextView(this).apply {
            text = "☰"; setTextColor(Color.parseColor("#cfc7e6")); textSize = 20f; gravity = Gravity.CENTER
            background = rounded(0x14FFFFFF, 14, 1, 0x1AFFFFFF)
            setOnClickListener { showMenu(this) }
        }
        topBar.addView(menuBtn, LinearLayout.LayoutParams(dp(46), dp(46)).apply { leftMargin = dp(8) })
        col.addView(topBar)

        // subscription status bar
        val subBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(0x29ff2d8c.toInt(), 0x24c433ff.toInt())
            ).apply { cornerRadius = dp(15).toFloat(); setStroke(dp(1), 0x52ff2d8c.toInt()) }
            setPadding(dp(14), dp(11), dp(12), dp(11))
        }
        subStatus = TextView(this).apply { text = "🎁 正在查询订阅状态…"; setTextColor(Color.WHITE); textSize = 13f }
        subBar.addView(subStatus, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        subBar.addView(TextView(this).apply {
            text = "升级 ›"; setTextColor(Color.WHITE); textSize = 13f; setTypeface(typeface, android.graphics.Typeface.BOLD)
            background = gradientPill(12, intArrayOf(0xFFff2d6e.toInt(), 0xFFff8a3c.toInt()))
            setPadding(dp(15), dp(8), dp(15), dp(8))
            setOnClickListener { startActivity(Intent(this@HomeActivity, PurchaseActivity::class.java)) }
        }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
        col.addView(subBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(11) })

        // 邀请好友返利入口
        val inviteBar = TextView(this).apply {
            text = "🎁 邀请好友注册，拉新得返利 ›"
            setTextColor(Color.parseColor("#e0b3ff")); textSize = 13.5f
            setTypeface(typeface, android.graphics.Typeface.BOLD); gravity = Gravity.CENTER
            background = rounded(0x14FFFFFF, 13, 1, 0x40c433ff.toInt())
            setPadding(dp(14), dp(11), dp(14), dp(11))
            setOnClickListener { startActivity(Intent(this@HomeActivity, InviteActivity::class.java)) }
        }
        col.addView(inviteBar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(9) })

        // stage: ring + cat
        val stage = FrameLayout(this)
        ring = ImageView(this).apply { setImageResource(R.drawable.ring_rainbow); alpha = 0f }
        cat = ImageView(this).apply { setImageResource(R.drawable.cat_hero); alpha = 0.9f }
        stage.addView(ring, FrameLayout.LayoutParams(dp(230), dp(230), Gravity.CENTER))
        stage.addView(cat, FrameLayout.LayoutParams(dp(150), dp(150), Gravity.CENTER))
        col.addView(stage, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        ringAnim = ObjectAnimator.ofFloat(ring, "rotation", 0f, 360f).apply {
            setDuration(1400L); repeatCount = ObjectAnimator.INFINITE; interpolator = LinearInterpolator()
        }

        // status text
        statusMain = TextView(this).apply { text = "● 未连接"; setTextColor(Color.WHITE); textSize = 18f; gravity = Gravity.CENTER; setTypeface(typeface, android.graphics.Typeface.BOLD) }
        statusSub = TextView(this).apply { text = "点下方按钮，一键开启"; setTextColor(Color.parseColor("#9b93b8")); textSize = 12.5f; gravity = Gravity.CENTER }
        col.addView(statusMain, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        col.addView(statusSub, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(4) })

        // connect button
        connectBtn = TextView(this).apply {
            text = "🚀 一键连接"; setTextColor(Color.WHITE); textSize = 18f; gravity = Gravity.CENTER
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(0, dp(17), 0, dp(17))
            background = gradientPill(20, intArrayOf(0xFFff1e6e.toInt(), 0xFFff6a00.toInt(), 0xFF00c8ff.toInt(), 0xFFc433ff.toInt()))
            setOnClickListener { onConnectClick() }
        }
        col.addView(connectBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(22) })

        col.addView(TextView(this).apply {
            text = "安全自由 · 专属 LGBT 社群"; setTextColor(Color.parseColor("#6f6a86")); textSize = 12f; gravity = Gravity.CENTER
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(10) })

        return root
    }

    // ---------------- connect ----------------

    private fun onConnectClick() {
        if (Remote.broadcasts.clashRunning) {
            stopClashService()
            connecting = false
            return
        }
        lifecycleScope.launch {
            var active = withProfile { queryActive() }
            if (active == null || !active.imported) {
                // 续费/开通后本地可能还是"空配置"——先自动重拉一次订阅，拉到节点就直接连
                // （修复"已续费却显示尚无可用节点/去开通"的老坑）
                val refreshed = SetupActivity.reimportNodes(this@HomeActivity)
                if (refreshed) active = withProfile { queryActive() }
            }
            if (active == null || !active.imported) {
                // 重拉后仍没有 = 真的没套餐/过期 —— 引导去开通
                AlertDialog.Builder(this@HomeActivity)
                    .setTitle("尚无可用节点")
                    .setMessage("你还没有有效套餐（或已到期）。开通后即可一键连接，畅享全部节点。\n\n新用户注册送 1 天免费体验。")
                    .setPositiveButton("去开通") { _, _ ->
                        startActivity(Intent(this@HomeActivity, PurchaseActivity::class.java))
                    }
                    .setNegativeButton("稍后", null)
                    .show()
                return@launch
            }
            connecting = true
            connectStartAt = System.currentTimeMillis()
            val req = startClashService()
            if (req != null) vpnPermission.launch(req)
        }
    }

    private fun startStatePolling() {
        lifecycleScope.launch {
            var tick = 1
            while (isActive) {
                render()
                // 约每 60 秒刷新一次订阅，连接中流量耗尽也能当场变状态并弹升级
                if (tick % 85 == 0) refreshSubscription()
                tick++
                kotlinx.coroutines.delay(700)
            }
        }
    }

    private suspend fun render() {
        if (webOverlay != null) return
        val running = Remote.broadcasts.clashRunning
        if (running) connecting = false
        val connectingNow = connecting && (System.currentTimeMillis() - connectStartAt < 15000)

        if (running) {
            var node = "已连接"
            try {
                val g = selectorGroupName()
                if (g != null) node = withClash { queryProxyGroup(g, ProxySort.Default) }.now
            } catch (_: Exception) {}
            statusMain.text = "● 已连接"
            statusMain.setTextColor(Color.parseColor("#22e08a"))
            statusSub.text = if (node.isNotEmpty()) "节点：${nf(node)}" else "已连接"
            if (node.isNotEmpty()) nodeName.text = nf(node)
            cat.alpha = 1f
            ring.alpha = 1f
            if (!ringAnim.isStarted) ringAnim.start()
            ringAnim.setDuration(4000L)
            connectBtn.text = "● 已连接　点击断开"
            connectBtn.background = rounded(0x0FFFFFFF, 20, 2, 0x99ff5078.toInt())
            connectBtn.setTextColor(Color.parseColor("#ff6b8b"))
        } else if (connectingNow) {
            statusMain.text = "● 连接中…"
            statusMain.setTextColor(Color.parseColor("#ffd54a"))
            statusSub.text = "正在建立安全隧道"
            cat.alpha = 0.95f
            ring.alpha = 1f
            if (!ringAnim.isStarted) ringAnim.start()
            ringAnim.setDuration(1200L)
        } else {
            statusMain.text = "● 未连接"
            statusMain.setTextColor(Color.WHITE)
            statusSub.text = "点下方按钮，一键开启"
            cat.alpha = 0.88f
            ring.alpha = 0f
            if (ringAnim.isStarted) ringAnim.cancel()
            ring.rotation = 0f
            connectBtn.text = "🚀 一键连接"
            connectBtn.background = gradientPill(20, intArrayOf(0xFFff1e6e.toInt(), 0xFFff6a00.toInt(), 0xFF00c8ff.toInt(), 0xFFc433ff.toInt()))
            connectBtn.setTextColor(Color.WHITE)
        }
    }

    private suspend fun selectorGroupName(): String? {
        selectorGroup?.let { return it }
        return try {
            val names = withClash { queryProxyGroupNames(true) }
            names.firstOrNull()?.also { selectorGroup = it }
        } catch (_: Exception) { null }
    }

    // ---------------- node picker ----------------

    private fun pickNode() {
        val names = mutableListOf<String>()
        var groupName: String? = null
        var selectable = false

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(6), dp(16), dp(4))
        }
        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleSmall).apply {
            isIndeterminate = true
            visibility = View.GONE
        }
        val refreshBtn = androidx.appcompat.widget.AppCompatButton(this).apply {
            text = "🔄 刷新线路"
            isAllCaps = false
            setTextColor(Color.WHITE)
            textSize = 16f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            supportBackgroundTintList = null
            background = gradientPill(
                14,
                intArrayOf(0xFFff1e6e.toInt(), 0xFFff6a00.toInt(), 0xFF00c8ff.toInt(), 0xFFc433ff.toInt())
            )
        }
        val refreshRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(progress, LinearLayout.LayoutParams(dp(28), dp(28)))
            addView(refreshBtn, LinearLayout.LayoutParams(0, dp(48), 1f).apply { leftMargin = dp(8) })
        }
        val status = TextView(this).apply {
            text = "刷新时会自动短暂断开旧连接，确保拉取最新线路"
            setTextColor(Color.parseColor("#888888"))
            textSize = 12f
            setPadding(0, dp(8), 0, dp(4))
        }
        val empty = TextView(this).apply {
            text = "正在读取线路…"
            gravity = Gravity.CENTER
            setTextColor(Color.parseColor("#666666"))
            setPadding(0, dp(28), 0, dp(12))
        }
        val list = ListView(this).apply { visibility = View.GONE }
        root.addView(refreshRow)
        root.addView(status)
        root.addView(empty)
        root.addView(list, LinearLayout.LayoutParams(MATCH_PARENT, dp(300)))

        fun render(items: List<Pair<String, String>>, canSelect: Boolean, group: String?) {
            names.clear()
            groupName = group
            selectable = canSelect
            items.forEach { names.add(it.first) }
            list.adapter = ArrayAdapter(this, android.R.layout.simple_list_item_1, items.map { it.second })
            val isEmpty = items.isEmpty()
            empty.text = if (isEmpty) "暂无线路，点上方刷新" else ""
            empty.visibility = if (isEmpty) View.VISIBLE else View.GONE
            list.visibility = if (isEmpty) View.GONE else View.VISIBLE
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("线路列表")
            .setView(root)
            .setNegativeButton("关闭", null)
            .create()

        val reload: () -> Unit = {
            lifecycleScope.launch {
                val (items, canSelect, group) = queryLineRows()
                if (isDestroyed || !dialog.isShowing) return@launch
                render(items, canSelect, group)
            }
        }
        nodeDialogReload = reload

        list.setOnItemClickListener { _, _, which, _ ->
            if (!selectable || !Remote.broadcasts.clashRunning) {
                toast("请先连接后再切换线路")
                return@setOnItemClickListener
            }
            val group = groupName ?: return@setOnItemClickListener
            val name = names.getOrNull(which) ?: return@setOnItemClickListener
            lifecycleScope.launch {
                try {
                    withClash { patchSelector(group, name) }
                    nodeName.text = nf(name)
                    reload()
                } catch (_: Exception) {
                    toast("切换失败")
                }
            }
        }

        refreshBtn.setOnClickListener {
            if (!refreshBtn.isEnabled) return@setOnClickListener
            refreshBtn.isEnabled = false
            refreshBtn.alpha = 0.55f
            refreshBtn.text = "刷新中…"
            progress.visibility = View.VISIBLE
            status.setTextColor(Color.parseColor("#888888"))
            val wasConnected = Remote.broadcasts.clashRunning
            status.text = if (wasConnected) "正在断开旧连接并拉取最新线路…" else "正在重新拉取订阅…"
            lifecycleScope.launch {
                if (wasConnected) {
                    stopClashService()
                    connecting = false
                    var waited = 0
                    while (Remote.broadcasts.clashRunning && waited < 2500) {
                        kotlinx.coroutines.delay(150)
                        waited += 150
                    }
                    kotlinx.coroutines.delay(200)
                }
                val result = try {
                    LineRefresh.refresh(this@HomeActivity)
                } catch (e: Exception) {
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    LineRefresh.Result(false, 0, "刷新失败：请稍后重试")
                }
                if (isDestroyed) return@launch
                var finalMsg = result.message
                if (result.ok && wasConnected) {
                    kotlinx.coroutines.delay(250)
                    connecting = true
                    connectStartAt = System.currentTimeMillis()
                    val req = startClashService()
                    if (req != null) vpnPermission.launch(req)
                    finalMsg = "${result.message}，已自动重连"
                }
                refreshBtn.isEnabled = true
                refreshBtn.alpha = 1f
                refreshBtn.text = "🔄 刷新线路"
                progress.visibility = View.GONE
                status.setTextColor(
                    if (result.ok) Color.parseColor("#1b8a4a") else Color.parseColor("#d32f2f")
                )
                status.text = finalMsg
                Toast.makeText(this@HomeActivity, finalMsg, Toast.LENGTH_LONG).show()
                if (dialog.isShowing) reload()
            }
        }

        dialog.setOnDismissListener {
            if (nodeDialogReload === reload) nodeDialogReload = null
        }
        dialog.show()
        reload()
    }

    private suspend fun queryLineRows(): Triple<List<Pair<String, String>>, Boolean, String?> {
        if (Remote.broadcasts.clashRunning) {
            try {
                selectorGroup = null
                val group = selectorGroupName()
                if (group != null) {
                    val proxies = withClash { queryProxyGroup(group, ProxySort.Default) }
                    if (proxies.proxies.isNotEmpty()) {
                        val items = proxies.proxies.map { p ->
                            val mark = if (p.name == proxies.now) "✓ " else "   "
                            val delay = if (p.delay in 1..9999) "  ${p.delay}ms" else ""
                            p.name to (mark + nf(p.name) + delay)
                        }
                        return Triple(items, true, group)
                    }
                }
            } catch (_: Exception) {
            }
        }
        val saved = LineRefresh.savedLineNames(this)
        return Triple(saved.map { it to ("   " + nf(it)) }, false, null)
    }

    // ---------------- menu ----------------

    private fun showMenu(anchor: View) {
        val pm = PopupMenu(this, anchor)
        pm.menu.add(0, 1, 0, "购买 / 我的订阅")
        pm.menu.add(0, 6, 1, "🎁 邀请好友返利")
        pm.menu.add(0, 2, 2, "复制订阅链接")
        pm.menu.add(0, 3, 3, "高级设置")
        pm.menu.add(0, 4, 4, "切换账号")
        pm.menu.add(0, 7, 5, "检查更新")
        pm.menu.add(0, 5, 6, "关于")
        pm.setOnMenuItemClickListener {
            when (it.itemId) {
                1 -> startActivity(Intent(this@HomeActivity, PurchaseActivity::class.java))
                6 -> startActivity(Intent(this@HomeActivity, InviteActivity::class.java))
                2 -> copySubscription()
                3 -> startActivity(Intent(this, MainActivity::class.java))
                4 -> switchAccount()
                7 -> { toast("正在检查更新…"); Updater.checkAndPrompt(this, manual = true) }
                5 -> toast("彩虹猫 v${SetupActivity.APP_VERSION} · ${SetupActivity.XBOARD_HOST}")
            }
            true
        }
        pm.show()
    }

    private fun copySubscription() {
        val url = getSharedPreferences(SetupActivity.PREFS_NAME, Context.MODE_PRIVATE)
            .getString(SetupActivity.KEY_SUBSCRIPTION_URL, null)
        if (url.isNullOrEmpty()) { toast("暂无订阅链接"); return }
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
        cm.setPrimaryClip(android.content.ClipData.newPlainText("subscription", url))
        toast("订阅链接已复制")
    }

    private fun switchAccount() {
        if (Remote.broadcasts.clashRunning) stopClashService()
        getSharedPreferences(SetupActivity.PREFS_NAME, Context.MODE_PRIVATE)
            .edit().remove(SetupActivity.KEY_SUBSCRIPTION_URL).apply()
        startActivity(Intent(this, SetupActivity::class.java))
        finish()
    }

    // ---------------- in-app web (purchase / panel) ----------------

    private fun openWeb(url: String) {
        // 用登录时存下的 token 提前设 access_token cookie，面板 SPA 读到即自动登录
        val base = "https://${SetupActivity.webPanelHost()}"
        val token = getSharedPreferences(SetupActivity.PREFS_NAME, Context.MODE_PRIVATE)
            .getString(SetupActivity.KEY_AUTH_TOKEN, null)
        val cm = android.webkit.CookieManager.getInstance()
        cm.setAcceptCookie(true)
        if (!token.isNullOrEmpty()) {
            cm.setCookie(base, "access_token=" + token.replace(" ", "%20") + "; path=/")
        }
        val wv = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            cm.setAcceptThirdPartyCookies(this, true)
            setBackgroundColor(Color.parseColor("#0d0b18"))
            webViewClient = WebViewClient()
            loadUrl(url)
        }
        cm.flush()
        webOverlay = wv
        setContentView(wv)
    }

    private fun closeWeb() {
        webOverlay?.destroy()
        webOverlay = null
        // 复用同一个轮询协程（读取字段，buildLayout 已重新赋值视图引用）
        setContentView(buildLayout())
    }

    // 节点名前加国旗，好区分又好看
    private fun flagFor(name: String): String = when {
        name.contains("美国") || name.contains("洛杉矶") || name.contains("弗吉尼亚") || name.contains("硅谷") || name.contains("US", true) -> "🇺🇸"
        name.contains("日本") || name.contains("东京") || name.contains("大阪") || name.contains("JP", true) -> "🇯🇵"
        name.contains("香港") || name.contains("HK", true) -> "🇭🇰"
        name.contains("新加坡") || name.contains("狮城") || name.contains("SG", true) -> "🇸🇬"
        name.contains("韩国") || name.contains("首尔") || name.contains("KR", true) -> "🇰🇷"
        name.contains("台湾") || name.contains("台北") || name.contains("TW", true) -> "🇹🇼"
        name.contains("英国") || name.contains("伦敦") || name.contains("UK", true) -> "🇬🇧"
        name.contains("德国") || name.contains("DE", true) -> "🇩🇪"
        name.contains("自动") -> "🎯"
        name.contains("故障") || name.contains("转移") -> "🔀"
        name.contains("直连") || name.contains("DIRECT", true) -> "🏠"
        name.contains("拒绝") || name.contains("REJECT", true) -> "🚫"
        else -> "🌐"
    }
    private fun nf(name: String) = "${flagFor(name)} $name"

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
}
