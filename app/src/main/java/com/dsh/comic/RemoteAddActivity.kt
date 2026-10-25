package com.dsh.comic

import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import java.util.UUID

/**
 * 添加网络来源（全屏表单）。
 *
 * 原来是一个 AlertDialog：四个裸输入框 + 一组 RadioButton + 三段说明挤在 360dp 宽的弹窗里，
 * 键盘一弹就把「测试并保存」顶出屏幕；而且**失败的路是断的** —— 连不上只弹一句
 * 「仍然保存这个服务器吗？」，新手在这里只能放弃。
 *
 * 这个页面补三件事：
 * 1. **地址模板**：群晖 / 坚果云 / Alist 点一下就把地址填好，不用去查端口；
 * 2. **测试结果留在页面上**：成功显示"找到 N 项"，失败显示原因，两者都能当场重测；
 * 3. **失败也有出口**：卡里给「仍然保存」，不是只有"改对"一条路。
 *
 * 交互是两段式：`测试连接` → 成功后变 `保存并浏览`。
 * 没有做成一步到位（测完直接存），是因为"存了才发现连不上"比多点一次麻烦得多，
 * 而成功时的"找到 42 项"也值得让用户看一眼再决定。
 */
class RemoteAddActivity : AppCompatActivity() {

    companion object {
        const val RESULT_SOURCE_ID = "remote_source_id"
    }

    private lateinit var etName: EditText
    private lateinit var etUrl: EditText
    private lateinit var etUser: EditText
    private lateinit var etPass: EditText
    private lateinit var segDav: TextView
    private lateinit var segHttp: TextView
    private lateinit var presetsBar: LinearLayout
    private lateinit var tip: TextView
    private lateinit var resultCard: View
    private lateinit var resultTitle: TextView
    private lateinit var resultSub: TextView
    private lateinit var btnRetest: TextView
    private lateinit var btnSave: TextView
    private lateinit var btnEye: ImageButton

    private var type = RemoteSource.Type.WEBDAV
    private var pick = -1
    private var passVisible = false

    /** 是否测过 / 上次结果。改任何字段都会退回"没测过"，免得拿旧结论去保存新地址 */
    private var tested = false
    private var testOk = false
    private var lastError: String = ""
    private var lastCount = 0
    private var lastDirs = 0
    private var lastCostMs = 0L
    private var testing = false

    private class Preset(
        val label: String,
        val url: String,
        val type: RemoteSource.Type,
        val note: String,
    )

    /**
     * 地址模板只写**确定正确**的那几项。
     * 威联通没进列表：它的 WebDAV 端口取决于套件版本，写一个"大概是 8080"的默认值
     * 只会让人照着填完后连不上 —— 不如让它留在「自定义」里，帮助卡里说清要查套件设置。
     */
    private val presetList = listOf(
        Preset(
            "群晖", "https://nas.local:5006", RemoteSource.Type.WEBDAV,
            "把 nas.local 换成你的 NAS 地址。群晖要在套件中心装 WebDAV Server，HTTPS 默认 5006、HTTP 是 5005。"
        ),
        Preset(
            "坚果云", "https://dav.jianguoyun.com/dav", RemoteSource.Type.WEBDAV,
            "用户名填坚果云账号（邮箱），密码要填「应用密码」—— 网页登录密码在第三方客户端用不了。"
        ),
        Preset(
            "Alist", "http://192.168.1.10:5244/dav", RemoteSource.Type.WEBDAV,
            "把 IP 换成跑 Alist 的那台机器。Alist 的 WebDAV 挂在 /dav 下，默认端口 5244。"
        ),
        Preset(
            "自定义", "", RemoteSource.Type.WEBDAV,
            "地址末尾不用写 /dav，喵阅会自己补。填错了也不要紧，下面可以重新测试。"
        ),
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_remote_add)

        etName = findViewById(R.id.et_name)
        etUrl = findViewById(R.id.et_url)
        etUser = findViewById(R.id.et_user)
        etPass = findViewById(R.id.et_pass)
        segDav = findViewById(R.id.seg_dav)
        segHttp = findViewById(R.id.seg_http)
        presetsBar = findViewById(R.id.presets)
        tip = findViewById(R.id.tip)
        resultCard = findViewById(R.id.result_card)
        resultTitle = findViewById(R.id.result_title)
        resultSub = findViewById(R.id.result_sub)
        btnRetest = findViewById(R.id.btn_retest)
        btnSave = findViewById(R.id.btn_save)
        btnEye = findViewById(R.id.btn_eye)

        // 密码框默认会切成等宽字体，跟上面三个框对不上；显式按住默认字体，
        // 后面切换可见性时也不会跳字形
        etPass.typeface = Typeface.DEFAULT

        findViewById<ImageButton>(R.id.btn_close).setOnClickListener { finish() }
        segDav.setOnClickListener { setType(RemoteSource.Type.WEBDAV) }
        segHttp.setOnClickListener { setType(RemoteSource.Type.HTTP_DIR) }
        btnEye.setOnClickListener { togglePassVisible() }
        btnSave.setOnClickListener { onPrimary() }
        btnRetest.setOnClickListener { onSecondary() }

        buildPresets()
        setType(RemoteSource.Type.WEBDAV)

        // 任何字段改动都让上次的测试结论失效：存下来的必须是"刚测过的那个地址"
        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) = invalidateTest()
        }
        etUrl.addTextChangedListener(watcher)
        etUser.addTextChangedListener(watcher)
        etPass.addTextChangedListener(watcher)
    }

    // ================= 协议与预设 =================

    private fun setType(t: RemoteSource.Type) {
        type = t
        styleSeg(segDav, t == RemoteSource.Type.WEBDAV)
        styleSeg(segHttp, t == RemoteSource.Type.HTTP_DIR)
        val p = presetList.getOrNull(pick)
        if (p != null) {
            // 协议和预设对不上时（选了群晖却切到 HTTP 目录）退回「自定义」：
            // 留着群晖那条"默认端口 5006"的说明去描述一个 HTTP 目录，只会误导人
            if (p.type != t) selectPreset(presetList.lastIndex, fillUrl = false)
            else tip.text = p.note
        }
        invalidateTest()
    }

    private fun styleSeg(tv: TextView, on: Boolean) {
        tv.background = if (on) ContextCompat.getDrawable(this, R.drawable.bg_seg_on) else null
        tv.setTextColor(c(if (on) R.color.text_title else R.color.text_value))
        tv.paint.isFakeBoldText = on
    }

    private fun buildPresets() {
        presetsBar.removeAllViews()
        presetList.forEachIndexed { idx, p ->
            val chip = TextView(this).apply {
                text = p.label
                textSize = 13f
                setPadding(dp(13), dp(7), dp(13), dp(7))
                isClickable = true
                setOnClickListener { pickPreset(idx) }
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { if (idx > 0) marginStart = dp(8) }
            }
            styleChip(chip, idx == pick)
            presetsBar.addView(chip)
        }
    }

    private fun styleChip(chip: TextView, on: Boolean) {
        chip.background = ContextCompat.getDrawable(
            this, if (on) R.drawable.bg_chip_on else R.drawable.bg_chip
        )
        chip.setTextColor(c(if (on) R.color.accent_deep else R.color.text_value))
        chip.paint.isFakeBoldText = on
    }

    private fun pickPreset(idx: Int) = selectPreset(idx, fillUrl = true)

    /**
     * 选中某个预设。[fillUrl] = false 时只换说明与高亮，不动用户已经填的地址
     * （切协议那一下不该把地址清掉）。
     */
    private fun selectPreset(idx: Int, fillUrl: Boolean) {
        pick = idx
        (0 until presetsBar.childCount).forEach { i ->
            (presetsBar.getChildAt(i) as? TextView)?.let { styleChip(it, i == idx) }
        }
        val p = presetList.getOrNull(idx) ?: return
        tip.text = p.note
        if (!fillUrl || p.url.isEmpty()) return
        etUrl.setText(p.url)
        etUrl.setSelection(etUrl.text.length)
        if (p.type != type) {
            type = p.type
            styleSeg(segDav, type == RemoteSource.Type.WEBDAV)
            styleSeg(segHttp, type == RemoteSource.Type.HTTP_DIR)
        }
    }

    // ================= 密码可见 =================

    private fun togglePassVisible() {
        passVisible = !passVisible
        val sel = etPass.selectionEnd.coerceAtLeast(0)
        etPass.inputType = if (passVisible) {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        } else {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        // 改 inputType 会把光标弹到开头，也会把字体换回等宽
        etPass.typeface = Typeface.DEFAULT
        etPass.setSelection(sel.coerceAtMost(etPass.text.length))
        btnEye.setImageResource(if (passVisible) R.drawable.ic_eye_off else R.drawable.ic_eye)
        btnEye.contentDescription = if (passVisible) "隐藏密码" else "显示密码"
    }

    // ================= 测试 / 保存 =================

    private fun invalidateTest() {
        if (!tested && resultCard.visibility == View.GONE) return
        tested = false
        testOk = false
        resultCard.visibility = View.GONE
        renderPrimary()
    }

    private fun renderPrimary() {
        btnSave.text = when {
            !tested -> "测试连接"
            testOk -> "保存并浏览"
            else -> "重新测试"
        }
    }

    private fun onPrimary() {
        if (testing) return
        if (!tested) { test() ; return }
        if (testOk) { commit(readUrl() ?: return) }
        else test()
    }

    private fun onSecondary() {
        if (testing) return
        // 成功时的"重新测试"= 再测一次；失败时的"仍然保存"= 带着问题先存下来
        if (tested && !testOk) commit(readUrl() ?: return) else test()
    }

    private fun readUrl(): String? {
        val raw = etUrl.text.toString().trim()
        if (raw.isEmpty()) {
            Feedback.warn(this, "先填一个地址", 96)
            etUrl.requestFocus()
            return null
        }
        return RemoteSources.normalize(raw)
    }

    private fun buildSource(url: String): RemoteSource {
        var name = etName.text.toString().trim()
        if (name.isEmpty()) {
            // 没写名字就拿主机名顶替：列表里有几个"未命名"根本分不清
            name = runCatching { java.net.URI(url).host }.getOrNull()
                ?.removePrefix("www.")?.takeIf { it.isNotBlank() } ?: url
        }
        return RemoteSource(
            id = UUID.randomUUID().toString().take(8),
            name = name,
            type = type,
            baseUrl = url,
            user = etUser.text.toString().trim(),
            pass = etPass.text.toString(),
        )
    }

    private fun test() {
        val url = readUrl() ?: return
        val s = buildSource(url)
        testing = true
        Feedback.hideKeyboard(this)
        setBusy(true)
        val loader = Feedback.loading(this, "正在测试连接…")
        val t0 = System.currentTimeMillis()
        lifecycleScope.launch {
            val r = RemoteClient.list(s, s.baseUrl)
            val cost = System.currentTimeMillis() - t0
            loader.dismiss()
            testing = false
            tested = true
            testOk = r.ok
            lastError = r.error.orEmpty()
            lastCount = r.entries.size
            lastDirs = r.entries.count { it.isDir }
            lastCostMs = cost
            renderResult()
            setBusy(false)
            revealResult()
        }
    }

    private fun setBusy(busy: Boolean) {
        btnSave.isEnabled = !busy
        btnSave.alpha = if (busy) 0.6f else 1f
        btnRetest.isEnabled = !busy
        if (busy) btnSave.text = "正在测试…" else renderPrimary()
    }

    /**
     * 结果卡在页面底部，用户点「测试连接」时它往往落在屏幕外面 ——
     * 滚一下让它进视野，否则看起来像"点了没反应"。
     */
    private fun revealResult() {
        val sv = findViewById<ScrollView>(R.id.scroll)
        sv.post {
            val target = resultCard.bottom - sv.height + dp(16)
            if (target > sv.scrollY) sv.smoothScrollTo(0, target)
        }
    }

    private fun renderResult() {
        if (testOk) {
            resultCard.setBackgroundResource(R.drawable.bg_ok_card)
            resultTitle.text = "✓ 连接成功"
            resultTitle.setTextColor(c(R.color.ok_deep))
            val files = lastCount - lastDirs
            resultSub.text = buildString {
                append("找到 ").append(lastCount).append(" 项")
                if (lastCount > 0) {
                    append(" · ").append(lastDirs).append(" 个文件夹 / ").append(files).append(" 个文件")
                }
                append(" · 响应 ").append(lastCostMs).append(" ms")
            }
            btnRetest.text = "重新测试"
            btnRetest.setTextColor(c(R.color.ok_deep))
        } else {
            resultCard.setBackgroundResource(R.drawable.bg_seg)
            resultTitle.text = "连不上"
            resultTitle.setTextColor(c(R.color.danger))
            resultSub.text = buildString {
                append(lastError.ifBlank { "服务器没有响应" })
                append("\n改完地址再测一次；如果这台机器暂时不在线，也可以先存下来。")
            }
            btnRetest.text = "仍然保存"
            btnRetest.setTextColor(c(R.color.text_value))
        }
        resultCard.visibility = View.VISIBLE
    }

    private fun commit(url: String) {
        val s = buildSource(url)
        Prefs.addRemoteSource(this, s)
        Feedback.hideKeyboard(this)
        setResult(RESULT_OK, Intent().putExtra(RESULT_SOURCE_ID, s.id))
        finish()
    }

    // ================= 小工具 =================

    private fun c(id: Int): Int = ContextCompat.getColor(this, id)

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
