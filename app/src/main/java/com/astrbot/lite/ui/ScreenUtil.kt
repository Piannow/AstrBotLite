package com.astrbot.lite.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Rect
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.Window
import android.view.WindowManager
import android.widget.AbsListView
import android.widget.ScrollView

/** 横竖屏 / 窗口尺寸自适应的统一判断，避免各页签各写一整套屏幕尺寸逻辑。 */
object ScreenUtil {
    fun bounds(ctx: Context): Rect {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            val m = wm?.currentWindowMetrics
            if (m != null) return m.bounds
        }
        val dm = ctx.resources.displayMetrics
        return Rect(0, 0, dm.widthPixels, dm.heightPixels)
    }

    /** 手机竖屏 / 窄窗口：< 600dp，单列；电视与横屏宽窗口维持原双列布局 */
    fun isNarrow(ctx: Context): Boolean {
        return bounds(ctx).width() / ctx.resources.displayMetrics.density < 600f
    }

    /** 弹窗宽度：窄屏占满大部分宽度，宽屏保留 TV 时代的固定比例（始终小于窗口） */
    fun dialogWidth(ctx: Context, bounds: Rect): Int {
        val d = ctx.resources.displayMetrics.density
        val max = (bounds.width() - 16f * d).toInt().coerceAtLeast((200f * d).toInt())
        return if (isNarrow(ctx)) {
            minOf((bounds.width() * 0.92f).toInt(), (560f * d).toInt())
        } else {
            (bounds.width() * 0.32f).toInt().coerceAtLeast((360f * d).toInt())
        }.coerceAtMost(max)
    }

    /** 弹窗高度上限（整屏口径，仅作兜底）：窗口高减去状态栏/边框余量 */
    fun dialogHeight(ctx: Context, bounds: Rect): Int {
        val d = ctx.resources.displayMetrics.density
        return (bounds.height() - 24f * d).toInt().coerceAtLeast((240f * d).toInt())
    }

    /**
     * 弹窗所在窗口的真实可用高度：自由窗口/分屏下弹窗是 Activity 的子窗口，
     * 只能占所在窗口（而非整屏）。Activity 已布局时用其 decorView 高度，
     * 否则退回整屏口径。1.7.392 修复「窗口缩小时取消/保存按钮被顶出屏幕」。
     */
    fun realWindowHeight(ctx: Context): Int {
        val d = ctx.resources.displayMetrics.density
        (ctx as? Activity)?.window?.decorView?.let { v ->
            if (v.height > 0) return v.height - (12f * d).toInt()
        }
        return dialogHeight(ctx, bounds(ctx))
    }

    /** 弹窗所在窗口的真实宽度（decorView 口径），供窗口缩放时同步弹窗宽度。 */
    private fun realWindowWidth(ctx: Context): Int {
        val d = ctx.resources.displayMetrics.density
        (ctx as? Activity)?.window?.decorView?.let { v ->
            if (v.width > 0) return v.width - (12f * d).toInt()
        }
        return dialogWidth(ctx, bounds(ctx))
    }

    /**
     * 弹窗宽高自适应（1.7.391）：show 之后统一调整 window attributes。
     * 窄屏（手机竖屏）把弹窗拉伸到 92% 窗宽（上限 560dp），宽屏维持系统默认。
     * fitHeight=true 时弹窗按需限高：内容放得下就收缩为内容高；超高才压到所在窗口高，
     * 同时把中间内容面板包进 ScrollView（1.7.392），标题与底部按钮栏（取消/保存等）
     * 始终钉在弹窗内可见。
     * 1.7.392：挂 decorView 布局监听——宿主窗口拖大/拖小时弹窗宽高实时跟随，
     * 「拉伸回去要恢复」。
     * 在 dlg.show() 之前调用；注意会覆盖已有 setOnShowListener，已有监听的弹窗
     * 请改用 fitDialogWindow 并在原监听里调用。
     */
    fun fitDialog(dlg: android.app.Dialog, ctx: Context, fitHeight: Boolean = false) {
        dlg.setOnShowListener {
            dlg.window?.let { w ->
                applyWidth(w, ctx)
                if (fitHeight) applyHeight(w, ctx)
                followHost(dlg, w, ctx, fitHeight)
            }
        }
    }

    /** 已有 setOnShowListener 的弹窗：在监听块内调用，只调整窗口属性而不覆盖监听。 */
    fun fitDialogWindow(dlg: android.app.Dialog, ctx: Context, fitHeight: Boolean = false) {
        dlg.window?.let { w ->
            applyWidth(w, ctx)
            if (fitHeight) applyHeight(w, ctx)
            followHost(dlg, w, ctx, fitHeight)
        }
    }

    /**
     * 已自行处理尺寸的弹窗（如 ModelTab 编辑供应商）：只挂「跟随宿主窗口」监听，
     * 不立即改动当前宽高。宿主窗口变化时回调 onResize 重新套用调用方自己的尺寸逻辑。
     */
    fun followHostDialog(dlg: android.app.Dialog, ctx: Context, onResize: () -> Unit) {
        dlg.window?.let { w ->
            val host = (ctx as? Activity)?.window?.decorView ?: return
            var lastW = host.width
            var lastH = host.height
            host.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    // 1.7.423：同 followHost，弹窗关闭后立即摘监听，避免每帧回调越积越多
                    if (!host.isAttachedToWindow || !dlg.isShowing) {
                        host.viewTreeObserver.removeOnPreDrawListener(this)
                        return true
                    }
                    val nw = host.width
                    val nh = host.height
                    if (nw != lastW || nh != lastH) {
                        lastW = nw
                        lastH = nh
                        onResize()
                        if (nw != w.attributes.width) applyWidth(w, ctx)
                    }
                    return true
                }
            })
        }
    }

    private fun applyWidth(w: Window, ctx: Context) {
        if (isNarrow(ctx)) {
            val lp = w.attributes
            lp.width = dialogWidth(ctx, bounds(ctx))
            w.attributes = lp
        }
    }

    /**
     * 按需限高（1.7.392）：先量内容自然高度——
     * 1) 放得下：若之前被设过更大的固定高度则收缩为 WRAP_CONTENT；
     * 2) 放不下：压到所在窗口的真实可用高度，并把中间内容包进 ScrollView，
     *    标题与按钮栏常驻弹窗内，不再被表单顶出屏幕。
     */
    private fun applyHeight(w: Window, ctx: Context) {
        val frame = w.findViewById<View>(android.R.id.content) as? ViewGroup ?: return
        frame.post {
            val avail = realWindowHeight(ctx)
            val root = frame.getChildAt(0) as? ViewGroup ?: return@post
            if (root.width <= 0) return@post
            root.measure(
                View.MeasureSpec.makeMeasureSpec(root.width, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
            val need = root.measuredHeight
            val lp = w.attributes
            if (need <= avail) {
                if (lp.height > 0 && lp.height > need) {
                    lp.height = ViewGroup.LayoutParams.WRAP_CONTENT
                    w.attributes = lp
                }
                return@post
            }
            lp.height = avail
            w.attributes = lp
            frame.post { ensureScrollable(frame, avail) }
        }
    }

    /**
     * 跟随宿主窗口尺寸（1.7.392）：Activity 的 decorView 尺寸一变（拖动窗口边框、
     * 旋转、分屏），就重新套用弹窗宽度与按需限高——缩小后按钮不丢，拉伸回大窗口
     * 弹窗同步恢复。decorView 销毁时监听随之失效，无需手动解绑。
     */
    private fun followHost(dlg: android.app.Dialog, w: Window, ctx: Context, fitHeight: Boolean) {
        val host = (ctx as? Activity)?.window?.decorView ?: return
        var lastW = host.width
        var lastH = host.height
        host.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                val vto = host.viewTreeObserver
                // 1.7.423：弹窗关闭后也必须摘掉监听。旧实现只在宿主销毁时摘，
                // 于是每开一次弹窗就永久多一个「每帧回调」，开几十次后整页明显掉帧。
                if (!host.isAttachedToWindow || !dlg.isShowing) {
                    vto.removeOnPreDrawListener(this)
                    return true
                }
                val nw = host.width
                val nh = host.height
                if (nw != lastW || nh != lastH) {
                    lastW = nw
                    lastH = nh
                    if (nw != w.attributes.width) applyWidth(w, ctx)
                    if (fitHeight) applyHeight(w, ctx)
                }
                return true
            }
        })
    }

    /**
     * 把内容面板包进 ScrollView（weight=1 占据标题与按钮栏之间的剩余空间）：
     * 中间内容自己滚动，按钮栏永远贴底可见。
     * AlertDialog 结构：parentPanel[ topPanel / contentPanel / customPanel / buttonPanel ]。
     */
    private fun ensureScrollable(frame: ViewGroup, avail: Int) {
        val root = frame.getChildAt(0) as? ViewGroup ?: return
        if (root is ScrollView || root is AbsListView) return
        var mid: ViewGroup? = null
        var midH = -1
        for (i in 0 until root.childCount) {
            val c = root.getChildAt(i)
            if (c.visibility != View.VISIBLE) continue
            val isBtn = c.findViewById<View>(android.R.id.button1) != null ||
                c.findViewById<View>(android.R.id.button2) != null ||
                c.findViewById<View>(android.R.id.button3) != null
            if (isBtn) continue
            if (c.height >= midH) {
                midH = c.height
                mid = c as? ViewGroup
            }
        }
        val panel = mid as? ViewGroup ?: return
        if (panel is ScrollView || panel is AbsListView) return
        // 消息类弹窗框架自带 scrollView（内容已可滚），无需处理
        for (i in 0 until panel.childCount) {
            if (panel.getChildAt(i) is ScrollView || panel.getChildAt(i) is AbsListView) return
        }
        val idx = root.indexOfChild(panel)
        root.removeView(panel)
        val scroll = ScrollView(panel.context)
        scroll.addView(
            panel,
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        )
        // 根布局限为可用高，滚动区以 weight=1 吃掉「标题+按钮」之外的剩余空间
        root.layoutParams = root.layoutParams.apply { height = avail }
        root.addView(
            scroll,
            idx,
            android.widget.LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ),
        )
    }
}

/** 链式替代 .show()：创建弹窗 → 套上宽高自适应 → 显示。 */
fun AlertDialog.Builder.showFitted(ctx: Context, fitHeight: Boolean = false): AlertDialog {
    val dlg = create()
    ScreenUtil.fitDialog(dlg, ctx, fitHeight)
    dlg.show()
    return dlg
}
