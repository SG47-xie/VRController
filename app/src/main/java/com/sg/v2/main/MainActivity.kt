package com.sg.v2.main

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.SystemClock
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.gson.Gson
import com.sg.v2.common.config.AppConfig
import com.sg.v2.common.config.LocalDateInfo
import com.sg.v2.common.config.LocalDateStore
import com.sg.v2.common.device.DeviceControllerFactory
import com.sg.v2.common.model.CourseInfo
import com.sg.v2.common.model.CourseList
import com.sg.v2.common.model.DeviceControlMessage
import com.sg.v2.common.model.MsgType
import com.sg.v2.common.model.ResCmdMessage
import com.sg.v2.common.model.ResInfo
import com.sg.v2.common.model.UserStatusMessage
import com.sg.v2.common.net.ApiClient
import com.sg.v2.common.net.ResourceManager
import com.sg.v2.common.util.L
import com.sg.v2.common.util.ResourcePaths
import com.squareup.picasso.Picasso
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : AppCompatActivity(), ServiceConnector.Listener {

    companion object {
        private const val TAG = "MainActivity"
        private const val REQ_PERMISSION = 1001
        /**
         * 默认推流模式：2=小分辨率 640x360 不带音频。
         * 需求：推流默认走小分辨率，降低带宽与设备负载。
         * 全屏 1920x1080 带音频仍保留为 STREAM_MODE_FULL，需要时可切回。
         */
        private const val STREAM_MODE = 2
        /** 全屏模式：1920x1080 带音频（旧版默认，当前仅在需要时使用） */
        private const val STREAM_MODE_FULL = 1
        /** 设备控制 Cmd=5「刷新」时用小分辨率重启（对齐旧版 InitScreenRecordScreen(false)） */
        private const val STREAM_MODE_SMALL = 2
        /** 登录验证码：5 位数字或英文字母 */
        private val CODE_PATTERN = Regex("^[A-Za-z0-9]{5}$")
        /** 电量轮询间隔：30s。电量变化慢，查太密只是白白占用 AIDL 通道。 */
        private const val BATTERY_INTERVAL_MS = 30_000L
        /** 连接状态巡检间隔：5s。状态行是现场判断「有没有连上」的唯一依据，宁可多问几次。 */
        private const val CONN_INTERVAL_MS = 5_000L
        /** WiFi 状态轮询间隔：4s。切网是现场最常出问题的一环，要能尽快反映到界面。 */
        private const val WIFI_INTERVAL_MS = 4_000L
        /** Pico VR 设置应用包名。启动首页（所有 tab 可见），不锁定单个页面。 */
        private const val PICO_SETTINGS_PKG = "com.picovr.settings"
    }

    /**
     * 推流状态值，需与 streamservice 的 StreamForegroundService.STATE_* 保持一致。
     * 跨模块无法直接引用常量，这里本地镜像一份。
     */
    private object StreamState {
        const val IDLE = 0
        const val CONNECTING = 1
        const val STREAMING = 2
        const val ERROR = 3
    }

    private val job = SupervisorJob()
    private val scope = CoroutineScope(Dispatchers.Main + job)
    private val handler = Handler()
    private val gson = Gson()
    private lateinit var api: ApiClient
    private lateinit var resources: ResourceManager
    private lateinit var connector: ServiceConnector

    private lateinit var titleText: TextView
    private lateinit var statusText: TextView
    private lateinit var statusDot: View
    private lateinit var streamText: TextView
    private lateinit var streamDot: View
    private lateinit var clockText: TextView
    private lateinit var batteryText: TextView
    private lateinit var batteryIcon: BatteryLevelView
    private lateinit var userText: TextView
    private lateinit var wifiText: TextView
    private lateinit var wifiDot: View
    private lateinit var wifiConnectBtn: Button
    private lateinit var headingList: RecyclerView
    private lateinit var groupList: RecyclerView
    private lateinit var emptyView: TextView
    private lateinit var loading: ProgressBar
    private lateinit var headingAdapter: HeadingAdapter
    private lateinit var groupAdapter: GroupCourseAdapter

    private lateinit var downloadTip: View
    private lateinit var tipAppName: TextView
    private lateinit var tipProgress: ProgressBar
    private lateinit var tipPercent: TextView
    private lateinit var tipCount: TextView

    private var allCourses: List<CourseInfo> = emptyList()
    private var currentPid: String = ""
    private var pendingNames: Map<Int, String> = emptyMap()
    private var pendingTotal = 0
    /** 资源列表刷新防重入标志 */
    private val refreshing = java.util.concurrent.atomic.AtomicBoolean(false)
    /**
     * 刷新期间又被请求刷新的标记。
     *
     * 只做防重入会把后来的请求直接丢掉：卸载课件后立刻刷新，若正好撞上
     * 别的刷新在跑，本次刷新被吞掉，界面上「已卸载的课件」就一直留在列表里。
     * 这里改成「忙则记账，跑完再补一次」。
     */
    private val refreshPending = java.util.concurrent.atomic.AtomicBoolean(false)

    /** 登录接口返回的原始 data（含 RealName / MemberID 等），null 表示未登录 */
    private var loginUser: String? = null
    /** 服务端下发的用户显示名（RealName），登录成功后展示 */
    private var loginUserName: String? = null
    /** 登录请求进行中标志，防止输入法「完成」与回车重复提交 */
    @Volatile private var loginInFlight = false
    /** 验证码框里的错误提示控件，登录失败时回写原因用 */
    private var loginErrorText: TextView? = null

    /**
     * 游客信息：由「设备号 + 时间戳」散列生成，格式为「游客」+ 11 位数字。
     *
     * 缓存策略很关键：
     * 本方法第一次被调用是在 onCreate 的 applyUserMode()，那时 ToBService 还没绑定完，
     * getDeviceSn() 必然返回空（Android 10 上 Build.getSerial / ro.serialno 两条回退都被挡），
     * 用空 SN 算出来的号是错的。若像以前那样用 lazy 无条件缓存，这个错号会钉死到进程结束。
     *
     * 所以：SN 有效才缓存；取不到时每次重算（时间戳固定为进程启动时刻，保证同一进程内稳定）。
     * ToBService 绑定完成后由 initDevice 回调触发一次刷新，号就稳定在正确值上。
     */
    @Volatile private var guestNameCache: String? = null
    /** 进程启动时刻，作为游客号的散列盐。用固定值而非实时时间，避免界面刷新时号乱跳。 */
    private val processStartTs = System.currentTimeMillis()

    /** 版本号隐藏入口：短时间内连点 5 次进系统设置。 */
    private var versionTapCount = 0
    /** 上一次点击的时刻（elapsedRealtime，不受系统时间修改影响） */
    private var lastVersionTapAt = 0L

    /**
     * 取当前游客号，格式「游客」+ 11 位数字。
     *
     * 由「设备 SN + 进程启动时刻」散列而来，所以每次启动都会变——这是产品要求，
     * 不需要保持稳定。但**必须基于真实 SN**：SN 为空时算出的号毫无意义，
     * 且服务端若按游客号记录权限会错乱。
     *
     * 因此只在 SN 非空时写缓存（[guestNameCache]）。SN 还没读到时每次重算，
     * 用的是固定的 [processStartTs] 作盐，同一进程内结果一致，界面不会乱跳。
     */
    private fun currentGuestName(): String {
        guestNameCache?.let { return it }
        val sn = try {
            DeviceControllerFactory.get().getDeviceSn()
        } catch (e: Exception) {
            ""
        }
        var h = (sn + processStartTs).hashCode().toLong() * 2654435761L
        h = h xor (h ushr 32)
        // 取正数后对 10^11 取模，正好落在 11 位十进制范围内
        val n = (h and Long.MAX_VALUE) % 100_000_000_000L
        val name = "游客" + n.toString().padStart(11, '0')
        if (sn.isNotBlank()) guestNameCache = name
        return name
    }

    /**
     * 当前是否用户模式。服务端 StatusID：0=用户模式，1=游客模式（旧版 getUserStatus 同义）。
     * 游客模式下没有可退出的用户，因此隐藏「退出登录」。
     */
    @Volatile private var userMode = false
    /** 当前展示中的验证码登录框，用于防止重复弹出、切模式时关闭。 */
    private var loginDialog: AlertDialog? = null
    /** 服务端 WS 是否已连接；自动推流的前置条件。 */
    @Volatile private var serverConnected = false

    /**
     * 主界面是否在前台。
     *
     * 用于资源控制指令的过滤：旧版 `getCurrentAppStatus()` 同义。
     * 播控在前台说明人正在操作界面，此时远程「打开课件」「卸载」会打断操作，
     * 只有「关闭课件」无条件执行（通常是课件卡死需要强制退出）。
     */
    @Volatile private var isForeground = false
    /** WiFi 正在连接中：期间状态行显示「连接中」并隐藏按钮，避免重复点击 */
    @Volatile private var wifiConnecting = false

    /**
     * 缓存的 AccessToken，写 `SG_LocalDate.Json` 时用。
     *
     * 主进程本身不需要 token（WS 的 token 由 wsservice 自己取），
     * 但课件 APK 需要，旧版也是从播控端拿到后写进交接文件的。
     * 在 WS 连上时拉一次并缓存，避免每次启动课件都发一次 HTTP。
     * 取不到时留空串——课件仍能靠 DeviceSN 自己换 token。
     */
    @Volatile private var cachedAccessToken: String = ""
    /** 推流状态行当前展示的文案资源，用于「只在变化时打日志」 */
    private var lastStreamTextRes = 0
    /**
     * 本次进程生命周期内是否连上过服务器。
     * 用来区分「首次连上」和「断线重连」：前者按需启动推流，后者强制重建。
     */
    private var hasEverConnected = false

    /**
     * 最近一次请求的推流模式。
     * 用于 Cmd=6/7 判断「已经是全屏在推了，不用再重建」，
     * 避免服务端连发几条启动命令就把推流反复打断。
     */
    @Volatile private var currentStreamMode = STREAM_MODE

    /**
     * 界面初始化。
     *
     * 末尾四步的**顺序有讲究**，改动前先看这里：
     * 1. [applyUserMode] 先跑，界面立刻有内容，不会白屏等设备服务；
     * 2. [requestPermissions] 申请写外置存储的权限，课件与配置都在那里；
     * 3. [initDevice] 异步绑定 ToBService，回调里补刷电量/游客号；
     * 4. [connector.connect] 拉起两个后台进程并 bind。
     *
     * 注意 [applyUserMode] 一定早于 ToBService 绑定完成，所以此时算出的游客号
     * 基于空 SN——这不是 bug，绑定回调里会再刷一次（见 [initDevice]）。
     */
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        titleText = findViewById(R.id.titleText)
        statusText = findViewById(R.id.statusText)
        statusDot = findViewById(R.id.statusDot)
        streamText = findViewById(R.id.streamText)
        streamDot = findViewById(R.id.streamDot)
        clockText = findViewById(R.id.clockText)
        batteryText = findViewById(R.id.batteryText)
        batteryIcon = findViewById(R.id.batteryIcon)
        userText = findViewById(R.id.userText)
        wifiText = findViewById(R.id.wifiText)
        wifiDot = findViewById(R.id.wifiDot)
        wifiConnectBtn = findViewById(R.id.wifiConnectBtn)
        headingList = findViewById(R.id.headingList)
        groupList = findViewById(R.id.groupList)
        emptyView = findViewById(R.id.emptyView)
        loading = findViewById(R.id.loading)

        downloadTip = findViewById(R.id.downloadTip)
        tipAppName = findViewById(R.id.tipAppName)
        tipProgress = findViewById(R.id.tipProgress)
        tipPercent = findViewById(R.id.tipPercent)
        tipCount = findViewById(R.id.tipCount)

        api = ApiClient(applicationContext)
        resources = ResourceManager.get(this).apply {
            listener = object : ResourceManager.Listener {
                override fun onDownloadProgress(resourcesId: Int, percent: Int) {
                    downloadTip.visibility = View.VISIBLE
                    tipAppName.text = pendingNames[resourcesId] ?: "资源 $resourcesId"
                    tipProgress.progress = percent
                    tipPercent.text = "$percent%"
                    tipCount.text = "共 $pendingTotal 个课件"
                }

                override fun onImageResult(resourcesId: Int, path: String?, success: Boolean) {
                    if (success && !path.isNullOrBlank()) {
                        // 图片文件被替换后，Picasso 仍可能命中旧的内存缓存
                        Picasso.get().invalidate(File(path))
                        groupAdapter.notifyDataSetChanged()
                    }
                }

                override fun onInstallResult(resourcesId: Int, success: Boolean, message: String) {
                    downloadTip.visibility = View.GONE
                    Toast.makeText(this@MainActivity, "资源 $resourcesId：$message", Toast.LENGTH_SHORT).show()
                    // 仅成功时刷新：失败若也刷新，会立刻再次拉回同一条 PullStatus=0 重新下载，
                    // 失败条件不变就会形成无限「下载-失败-刷新」循环。
                    if (success) refreshCourses() else L.w(TAG, "资源 $resourcesId 处理失败，等待下次下发: $message")
                }
            }
        }
        connector = ServiceConnector(this).apply { listener = this@MainActivity }

        // 左侧一级分类（旧版 FirstLevelHeading 竖排）
        headingAdapter = HeadingAdapter { pid ->
            currentPid = pid
            showCoursesForPid(pid)
        }
        headingList.layoutManager = LinearLayoutManager(this)
        headingList.adapter = headingAdapter

        // 右侧二级分组 + 课程网格（旧版 SecondaryHeading + ItemBtn）
        groupAdapter = GroupCourseAdapter { openCourse(it) }
        val grid = GridLayoutManager(this, 4)
        grid.spanSizeLookup = groupAdapter.spanSizeLookup()
        groupList.layoutManager = grid
        groupList.adapter = groupAdapter
        // 卡片之间留白：水平 10dp、行间 10dp、分组之间 18dp
        // 注意：本类有个名为 resources 的 ResourceManager 字段，会遮蔽 Context.resources，
        // 这里必须走 getResources() 才能拿到 DisplayMetrics。
        val density = getResources().displayMetrics.density
        groupList.addItemDecoration(
            CourseGridDecoration(
                gapPx = (10f * density).toInt(),
                sectionGapPx = (18f * density).toInt(),
                spanCount = grid.spanCount,
                isHeader = { groupAdapter.isHeader(it) }
            )
        )

        titleText.text = AppConfig.getConfig(this).titleName
        val versionText = findViewById<TextView>(R.id.versionText)
        versionText.text = getString(R.string.version_format, BuildConfig.VERSION_NAME)
        // 隐藏入口：连点 5 次进系统设置。
        // 刻意不给 background/ripple、关掉点击音效和触感反馈，
        // 界面上完全看不出这里能点——现场不需要让学员发现这个入口。
        versionText.setOnClickListener { onVersionTapped() }

        findViewById<Button>(R.id.loginBtn).setOnClickListener { showLoginDialog() }
        findViewById<Button>(R.id.logoutBtn).setOnClickListener { doLogout() }
        findViewById<Button>(R.id.rebootBtn).setOnClickListener { confirmPowerAction(reboot = true) }
        findViewById<Button>(R.id.shutdownBtn).setOnClickListener { confirmPowerAction(reboot = false) }
        wifiConnectBtn.setOnClickListener { connectFixedWifi() }

        // 启动时默认游客模式：隐藏「退出登录」，避免未登录却出现退出入口。
        // 真正的模式由服务端 MsgType=5 下发后切换。
        applyUserMode(false)

        requestPermissions()
        initDevice()
        connector.connect()
        loadLocalCourses()
    }

    /**
     * 申请写外置存储权限。
     *
     * 只需要 WRITE_EXTERNAL_STORAGE：配置文件和课件都放在
     * `/sdcard/SGDownloader/`，读权限在 API 29 上已随写权限一并授予。
     * 不用请求定位权限——WiFi 信息走的是 ToBService，不经过 Android 的 WifiManager。
     */
    private fun requestPermissions() {
        val perms = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE)
            != PackageManager.PERMISSION_GRANTED) {
            perms.add(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        }
        if (perms.isNotEmpty()) ActivityCompat.requestPermissions(this, perms.toTypedArray(), REQ_PERMISSION)
    }

    /**
     * 绑定设备服务，并在成功后做三件依赖它的事。
     *
     * 为什么这些操作不能放在 onCreate 里：ToBService 是**异步**绑定，
     * 回调触发前 SN、电量、屏幕采集全部不可用。
     *
     * 三件事：
     * 1. 刷电量——服务没绑上时读到的是 0
     * 2. 关休眠 + 保活——课堂上设备无人操作，不关休眠几分钟后推流画面就黑了
     * 3. 补刷用户模式——此时 SN 才可读，游客号会从「基于空 SN」纠正为正确值
     */
    private fun initDevice() {
        DeviceControllerFactory.get().bind(this) { ok ->
            L.i(TAG, "设备服务绑定: $ok")
            runOnUiThread {
                updateBattery()
                DeviceControllerFactory.get().setNeverSleep(true)
                DeviceControllerFactory.get().keepAlive(packageName, true)
                // 绑定完成后 SN 才可读。onCreate 里 applyUserMode() 早于本回调执行，
                // 那时游客号是用空 SN 算的，这里补刷一次让它落到正确值上。
                if (ok) applyUserMode(userMode)
            }
        }
    }

    /**
     * 版本号隐藏入口：短时间内累计点击 5 次进系统设置。
     *
     * 现场设备戴在学员头上，不该让人随便进系统设置，所以做成完全无反馈的「隐形」点击：
     * 没有水波纹、不变色、不弹提示，不知道的人看不出这里能点。
     *
     * 用 elapsedRealtime 而不是 currentTimeMillis：现场设备对时可能把系统时间往回拨，
     * 用墙钟算间隔会出现负数，导致计数永远重置不了。
     */
    private fun onVersionTapped() {
        val now = SystemClock.elapsedRealtime()
        // 两次点击间隔超过 1.5s 视为重新计数，避免零散点几下最后误触发
        if (now - lastVersionTapAt > 1500L) versionTapCount = 0
        lastVersionTapAt = now
        versionTapCount++
        if (versionTapCount < 5) return
        versionTapCount = 0
        L.i(TAG, "版本号连点 5 次，打开系统设置")
        openSystemSettings()
    }

    /**
     * 打开设置页。
     *
     * 直接拉起 Pico 设置应用（com.picovr.settings）的首页，而不是用
     * pbsStartVrSettingsItem 锁定到某个 tab：后者 hideOther=true 时标签栏只剩一个，
     * 用户进去后没法在设置里切换，只能退出重进。
     *
     * 用 getLaunchIntentForPackage 而不是写死 Activity 名，是因为 Pico 不同 PUI 版本
     * 的入口 Activity 会变（当前 5.9.9 是 com.picovr.vrsettingslib.UnityActivity）。
     * 查不到入口或启动失败时才回退到 Android 标准设置。
     */
    private fun openSystemSettings() {
        val launch = packageManager.getLaunchIntentForPackage(PICO_SETTINGS_PKG)
        if (launch != null) {
            try {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(launch)
                L.i(TAG, "已启动 Pico 设置: ${launch.component?.flattenToShortString()}")
                return
            } catch (e: Exception) {
                L.w(TAG, "启动 $PICO_SETTINGS_PKG 失败: ${e.message}")
            }
        } else {
            L.w(TAG, "未找到 $PICO_SETTINGS_PKG 的启动入口")
        }
        val candidates = listOf(
            Intent(android.provider.Settings.ACTION_SETTINGS),
            Intent().setClassName("com.pvr.settings", "com.pvr.settings.SettingsActivity"),
            Intent().setClassName("com.pico.settings", "com.pico.settings.SettingsActivity")
        )
        for (intent in candidates) {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
                L.i(TAG, "已打开系统设置: " + (intent.component?.flattenToShortString() ?: intent.action))
                return
            } catch (e: Exception) {
                L.w(TAG, "打开设置失败: ${intent.component ?: intent.action} (${e.message})")
            }
        }
        Toast.makeText(this, "无法打开系统设置", Toast.LENGTH_SHORT).show()
    }

    /**
     * 电量刷新。
     *
     * ToBService 没有电量变化回调，只能主动查。课堂上设备电量是现场判断
     * 「还能撑多久」的唯一依据，启动时读一次不够，用 30s 轮询兜住。
     */
    private fun updateBattery() {
        val battery = DeviceControllerFactory.get().getBattery()
        batteryText.text = when {
            battery.isBlank() || battery == "0" -> getString(R.string.battery_empty)
            battery.endsWith("%") -> battery
            else -> "$battery%"
        }
        // 电量图标：20% 一格，不足一格画半格，低于 20% 半格变红。
        // "0"/空 视为取不到电量，画空电池而不是画成 0% 红格。
        batteryIcon.level = if (battery.isBlank() || battery == "0") {
            -1
        } else {
            battery.filter { it.isDigit() }.toIntOrNull() ?: -1
        }
    }

    /** 电量轮询任务：先刷一次再排下一次，避免间隔漂移。 */
    private val batteryTicker = object : Runnable {
        override fun run() {
            updateBattery()
            handler.postDelayed(this, BATTERY_INTERVAL_MS)
        }
    }

    /**
     * WiFi 状态轮询。
     *
     * 系统的 WIFI_STATE / NETWORK_STATE 广播在 API 29 上收不到（后台广播被裁），
     * 而现场判断「连错网络」靠的就是这个状态，所以用 4s 轮询兜住。
     * 读 SSID 走 NetworkCapabilities，不需要定位权限，开销很小。
     */
    private val wifiTicker = object : Runnable {
        override fun run() {
            updateWifiStatus()
            handler.postDelayed(this, WIFI_INTERVAL_MS)
        }
    }

    /** 顶部时钟格式：只到分钟，不显示秒。左栏宽度有限，带年份会顶到边。 */
    private val clockFormat = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())

    /**
     * 顶部时钟。
     *
     * 只显示到分钟，所以不需要每秒刷新：每次算到「下一分钟整点」再醒，
     * 一天只有 1440 次唤醒，比每秒刷新省电得多，也不会让界面一直处于刷新状态
     * （每秒 setText 会让 uiautomator 永远等不到 idle，自动化测试直接不可用）。
     */
    private val clockTicker = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            try {
                clockText.text = clockFormat.format(java.util.Date(now))
                // 每分钟一条，便于现场和服务器对时
                L.i(TAG, "时钟: ${clockText.text}")
            } catch (e: Exception) {
                L.e(TAG, "时钟刷新失败", e)
            }
            // +20ms 余量：Handler 定时器可能略早于目标时刻触发，
            // 不加会在 xx:59.999 醒来，取到的还是上一分钟。
            handler.postDelayed(this, 60_000L - now % 60_000L + 20L)
        }
    }

    /**
     * 刷新 WiFi 状态行。三种状态，配色与推流状态行保持一致：
     *  - 连的是固定专网 → 绿点，隐藏「连接」按钮
     *  - 连的是别的网络 → 琥珀点，显示「连接」按钮
     *  - 未连 / WiFi 关闭 → 红点，显示「连接」按钮
     */
    private fun updateWifiStatus() {
        if (wifiConnecting) {
            wifiDot.setBackgroundResource(R.drawable.bg_dot_warn)
            wifiText.setTextColor(ContextCompat.getColor(this, R.color.status_warn))
            wifiText.text = getString(R.string.wifi_connecting)
            wifiConnectBtn.visibility = View.GONE
            return
        }
        val ssid = WifiController.currentSsid(this)
        val target = WifiController.targetSsid(this)
        when {
            ssid == target -> {
                wifiDot.setBackgroundResource(R.drawable.bg_dot_online)
                wifiText.setTextColor(ContextCompat.getColor(this, R.color.status_ok))
                wifiText.text = target
                wifiConnectBtn.visibility = View.GONE
            }
            ssid.isNullOrBlank() -> {
                // 没连任何 WiFi，或 ToBService 还没绑上读不到
                wifiDot.setBackgroundResource(R.drawable.bg_dot_offline)
                wifiText.setTextColor(ContextCompat.getColor(this, R.color.status_error))
                wifiText.text = getString(R.string.wifi_disconnected)
                wifiConnectBtn.visibility = View.VISIBLE
            }
            else -> {
                // 连了别的网络：只给结论，不显示具体网络名（名字太长会被截断）
                wifiDot.setBackgroundResource(R.drawable.bg_dot_warn)
                wifiText.setTextColor(ContextCompat.getColor(this, R.color.status_warn))
                wifiText.text = getString(R.string.wifi_other)
                wifiConnectBtn.visibility = View.VISIBLE
            }
        }
    }

    /** 点击「连接」：自动连回固定专网。 */
    private fun connectFixedWifi() {
        if (wifiConnecting) return
        wifiConnecting = true
        updateWifiStatus()
        Toast.makeText(this, R.string.wifi_connecting, Toast.LENGTH_SHORT).show()
        WifiController.connect(this) { ok, msg ->
            runOnUiThread {
                wifiConnecting = false
                updateWifiStatus()
                val text = if (ok) getString(R.string.wifi_connected) else msg
                Toast.makeText(this, text, Toast.LENGTH_LONG).show()
            }
        }
    }

    /**
     * 连接状态巡检。
     *
     * 正常路径是 wsservice 通过 IPC 回调 onConnected/onDisconnected，
     * 但进程间回调在断网、服务被系统回收时会丢，界面就会一直停在旧状态。
     * 这里定时主动问一次：wsservice 报「已连接」且本机确实有网络，才算在线。
     * 只在状态变化时刷新，避免每 5s 无意义重绘。
     */
    private val connTicker = object : Runnable {
        override fun run() {
            try {
                val remoteOk = try { connector.wsService?.isConnected() == true } catch (e: Exception) { false }
                val netOk = hasLocalNetwork()
                val actual = remoteOk && netOk
                if (actual != serverConnected) {
                    L.i(TAG, "巡检发现连接状态变化: $serverConnected -> $actual (ws=$remoteOk, net=$netOk)")
                    serverConnected = actual
                    updateServerStatus(actual)
                    if (actual) ensureStreamStarted()
                }
                // 推流状态行兜底同步。
                // 之前只有「推流服务主动回调」一个来源，一旦回调丢了、或在
                // serverConnected 还没置 true 时就先到（被判成「未推流」），
                // 界面就会一直停在「未推流」，实际却推得好好的。
                // 这里每 5s 跟服务对一次真实状态，杜绝这种卡死。
                if (actual) updateStreamStatus(connector.getStreamState())
            } catch (e: Exception) {
                // ticker 里不能漏异常：一旦抛出，后面的 postDelayed 就不会执行，巡检彻底停摆
                L.e(TAG, "连接巡检异常", e)
            }
            handler.postDelayed(this, CONN_INTERVAL_MS)
        }
    }

    /** 本机是否还有可用 IPv4 网络。只用公开 API，兼容 API 29。 */
    private fun hasLocalNetwork(): Boolean {
        return try {
            val interfaces = java.net.NetworkInterface.getNetworkInterfaces() ?: return false
            var found = false
            for (nif in interfaces) {
                if (nif.name == "lo") continue
                val addrs = try { nif.inetAddresses } catch (e: Exception) { continue }
                for (addr in addrs) {
                    if (addr is java.net.Inet4Address && !addr.isLoopbackAddress) {
                        found = true
                        break
                    }
                }
                if (found) break
            }
            found
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 从本地 `appConfig.json` 恢复上次的课件列表。
     *
     * 作用是不让界面在 WS 连上之前空着——冷启动到拿到服务端下发之间有几秒，
     * 这段时间显示上次的课件比显示「暂无课件」体验好得多。
     * 读到后由服务端下发的列表覆盖。
     */
    private fun loadLocalCourses() {
        val file = File(AppConfig.getRootDir(), "appConfig.json")
        if (!file.exists()) { showEmpty(true); return }
        try {
            val list = gson.fromJson(file.readText(), CourseList::class.java)
            if (list == null || list.courseList.isEmpty()) showEmpty(true)
            else submitCourses(list.courseList)
        } catch (e: Exception) {
            L.e(TAG, "读取本地课程失败", e)
            showEmpty(true)
        }
    }

    /** 空态与正常态切换：三者互斥，统一在这里改，避免各处漏改造成重叠显示。 */
    private fun showEmpty(empty: Boolean) {
        emptyView.visibility = if (empty) View.VISIBLE else View.GONE
        groupList.visibility = if (empty) View.GONE else View.VISIBLE
        headingList.visibility = if (empty) View.GONE else View.VISIBLE
    }

    /** 按一级分类 / 二级分类组织课程，与旧版 Unity 两级目录一致。 */
    private fun submitCourses(courses: List<CourseInfo>) {
        allCourses = courses
        val pids = courses.map { it.pidCateName }
            .filter { it.isNotBlank() }
            .distinct()
        headingAdapter.submit(pids)
        if (currentPid.isBlank() || currentPid !in pids) {
            currentPid = headingAdapter.selected()
        }
        showCoursesForPid(currentPid)
    }

    /**
     * 展示指定一级分类下的课件。
     *
     * 二级分组直接按 `cateName` 分组生成，顺序沿用服务端下发顺序——
     * 服务端已经排好序，这里再排一次反而可能打乱现场预期的展示次序。
     */
    private fun showCoursesForPid(pid: String) {
        val courses = allCourses.filter { it.pidCateName == pid }
        val sections = courses.groupBy { it.cateName }
            .map { (name, items) -> CourseSection(pid, name, items) }
        if (sections.isEmpty()) {
            showEmpty(true)
        } else {
            showEmpty(false)
            groupAdapter.submit(sections)
        }
    }

    /**
     * 弹出验证码登录框（5 位数字或字母）。
     *
     * 用户模式下 `mustLogin` 为真，此时**弹窗不可关闭**：不登录就拿不到
     * 该用户有权限的课件，任何课件都用不了，关掉弹窗只会让人卡在一个空界面上。
     * 游客模式则可以取消。
     *
     * 弹窗同时把本地状态切到用户模式（见方法内注释）——服务端已经下发了
     * StatusID=0，界面不该还停在游客态。
     */
    private fun showLoginDialog() {
        // 服务端可能重复下发用户模式，避免弹窗堆叠
        if (loginDialog?.isShowing == true) {
            L.i(TAG, "登录框已显示，忽略重复弹出")
            return
        }
        // 弹验证码框的同时把本地状态切到用户模式：
        // 服务端已经下发了 StatusID=0，界面不该还停在「游客模式」。
        // 此时还没完成验证码校验，userText 显示「用户模式」而不是「已登录」。
        if (!userMode) applyUserMode(true)

        val view = LayoutInflater.from(this).inflate(R.layout.dialog_login, null)
        val input = view.findViewById<EditText>(R.id.codeInput)
        val errorText = view.findViewById<TextView>(R.id.codeError)
        // 记下来，登录失败时（异步回调里）还能把原因写回弹窗
        loginErrorText = errorText

        // 5 个方格：内容由透明输入层驱动，界面只负责显示与高亮当前待输入位
        val boxes = listOf(R.id.codeBox1, R.id.codeBox2, R.id.codeBox3, R.id.codeBox4, R.id.codeBox5)
            .map { view.findViewById<TextView>(it) }
        fun renderBoxes(text: String) {
            val active = if (text.length < boxes.size) text.length else -1
            boxes.forEachIndexed { i, box ->
                box.text = if (i < text.length) text[i].toString() else ""
                box.setBackgroundResource(
                    if (i == active) R.drawable.bg_code_box_active else R.drawable.bg_code_box
                )
            }
        }
        // 用原生 TextWatcher：本模块没引 core-ktx，doAfterTextChanged 不可用
        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                renderBoxes(s?.toString().orEmpty())
                // 一开始改动输入就清掉上一次的错误提示，避免旧错误一直挂着
                showLoginError(null)
            }
        })
        renderBoxes("")

        // 用户模式下未登录时，这个框**不可关闭**：
        // 不登录就拿不到该用户有权限的课件，设备上其他课件也不能用，
        // 允许关掉只会让人停在「什么都不能点」的状态。
        // 只有已登录（异常补弹）时才留出关闭入口。
        val mustLogin = userMode && loginUser == null

        val dialog = AlertDialog.Builder(this)
            .setView(view)
            .setCancelable(!mustLogin)
            .create()
        // 取消按钮同步隐藏；setCancelable(false) 已同时挡住返回键和点击外部
        view.findViewById<Button>(R.id.cancelBtn).visibility =
            if (mustLogin) View.GONE else View.VISIBLE

        // 输满 5 位后直接按输入法的「完成/回车」即可提交，不必再移手柄去点按钮
        fun submit() {
            val code = input.text.toString().trim()
            // 分情况提示，别让「没输完」和「输错了」看起来一模一样
            if (code.isEmpty() || code.length < 5) {
                showLoginError(getString(R.string.login_err_incomplete))
                return
            }
            // 验证码规则：5 位「数字 + 英文字母」（旧版 LoginPanel 的 characterLimit = 5）
            if (!CODE_PATTERN.matches(code)) {
                showLoginError(getString(R.string.login_err_format))
                return
            }
            showLoginError(null)
            // 验证码由服务端校验，本地只挡格式。校验失败时保留弹窗，
            // 让用户直接改错的那几位，而不是关掉重开一遍。
            doLogin(code)
        }
        input.setOnEditorActionListener { _, actionId, event ->
            val isDone = actionId == EditorInfo.IME_ACTION_DONE ||
                event?.keyCode == KeyEvent.KEYCODE_ENTER
            if (isDone) {
                submit()
                true
            } else {
                false
            }
        }

        view.findViewById<Button>(R.id.cancelBtn).setOnClickListener { dialog.dismiss() }
        view.findViewById<Button>(R.id.confirmBtn).setOnClickListener { submit() }
        dialog.setOnDismissListener {
            loginDialog = null
            loginErrorText = null
        }
        loginDialog = dialog
        dialog.show()
        // 直接拉起输入法：验证码框是唯一输入目标，不用再让用户点一次
        input.requestFocus()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
    }

    /** 在验证码框里显示/清除错误提示（null 表示清除）。 */
    private fun showLoginError(message: String?) {
        val view = loginErrorText ?: return
        if (message.isNullOrBlank()) {
            view.text = ""
            view.visibility = View.INVISIBLE
        } else {
            view.text = message
            view.visibility = View.VISIBLE
        }
    }

    /**
     * 提交验证码到服务端校验。
     *
     * 本地只挡格式（长度、字符集），正确与否完全由服务端判定——
     * 验证码是按设备 SN 分配的，客户端没有校验依据。
     *
     * 失败时**保留弹窗**，只清输入并提示原因，让人直接改那几位重试。
     */
    private fun doLogin(code: String) {
        // 防重复提交：输入法「完成」和回车可能各触发一次 editor action，
        // 若不禁用会连发两次登录请求，日志和界面都会重复。
        if (loginInFlight) {
            L.i(TAG, "登录请求进行中，忽略重复提交")
            return
        }
        loginInFlight = true
        loading.visibility = View.VISIBLE
        scope.launch {
            try {
                val sn = DeviceControllerFactory.get().getDeviceSn()
                val raw = api.postJson("UserAPI/Login/VRLogin", mapOf("ValiCode" to code, "DeviceSN" to sn))
                loading.visibility = View.GONE
                if (raw == null) {
                    // 先清输入再显示错误：清空会触发 TextWatcher 把错误提示清掉
                    resetLoginInput()
                    showLoginError(getString(R.string.login_err_network))
                    return@launch
                }
                handleLoginResponse(raw)
            } finally {
                loginInFlight = false
            }
        }
    }

    /**
     * 处理登录接口的返回。
     *
     * 成功时只展示**登录接口下发的课件**（`data.Resources`），不再拉设备全量资源——
     * 这与旧版行为一致：用户模式下能看什么，完全由这个用户被授权的范围决定。
     * 若下发的列表为空，就显式清空界面，不能残留游客模式下的课件。
     *
     * 失败时的错误文案优先用服务端返回的 `msg`（如「验证码错误」），
     * 只有拿不到时才用本地兜底文案。
     */
    private fun handleLoginResponse(raw: String) {
        try {
            val resp = gson.fromJson(raw, com.google.gson.JsonObject::class.java)
            if (resp?.get("code")?.asInt == 0) {
                val dataObj = resp.getAsJsonObject("data")
                loginUser = dataObj?.toString()
                // 用户名取服务端下发的 RealName；缺字段时退回「已登录」
                loginUserName = dataObj?.get("RealName")
                    ?.takeIf { !it.isJsonNull }
                    ?.asString
                    ?.takeIf { it.isNotBlank() }
                loginDialog?.takeIf { it.isShowing }?.dismiss()
                applyUserMode(true)
                Toast.makeText(this@MainActivity, "登录成功", Toast.LENGTH_SHORT).show()
                // 登录后只展示该用户被授权的课件（登录接口下发的 Resources），
                // 不再拉取设备全量资源列表——对齐旧版 PicoMgr 的行为。
                val loginCourses = parseLoginResources(dataObj)
                if (loginCourses.isEmpty()) {
                    allCourses = emptyList()
                    showEmpty(true)
                } else {
                    submitCourses(loginCourses)
                }
            } else {
                // 服务端会给出具体原因（如「验证码错误」），优先原样展示；
                // 拿不到再用本地兜底文案，别只弹一个「登录失败」。
                val msg = resp?.get("msg")?.takeIf { !it.isJsonNull }?.asString
                    ?.takeIf { it.isNotBlank() }
                    ?: getString(R.string.login_err_wrong)
                L.w(TAG, "登录失败：$msg")
                // 顺序不能反：resetLoginInput 会清空输入并触发 TextWatcher 清掉错误提示
                resetLoginInput()
                showLoginError(msg)
            }
        } catch (e: Exception) {
            L.e(TAG, "登录解析失败", e)
            Toast.makeText(this@MainActivity, "登录失败", Toast.LENGTH_SHORT).show()
            resetLoginInput()
        }
    }

    /** 登录失败后清空验证码并重新聚焦，省得用户手动全删。 */
    private fun resetLoginInput() {
        val dialog = loginDialog?.takeIf { it.isShowing } ?: return
        val input = dialog.findViewById<EditText>(R.id.codeInput) ?: return
        input.setText("")
        input.requestFocus()
    }

    /**
     * 应用用户模式 / 游客模式，统一维护按钮与用户信息文案。
     *
     * 两种模式 × 是否已登录，共四种呈现：
     *
     * | 模式 | 登录状态 | 用户信息 | 登录按钮 | 退出登录 |
     * |------|----------|----------|----------|----------|
     * | 用户 | 未登录   | 未登录   | 显示     | 隐藏     |
     * | 用户 | 已登录   | 服务端下发的用户名 | 隐藏 | 显示 |
     * | 游客 | —        | 游客+11位数字 | 隐藏  | 隐藏     |
     *
     * 游客信息由设备号 + 时间戳生成，不是服务端下发的。
     *
     * @param userMode true=用户模式（StatusID 0），false=游客模式（StatusID 1）
     */
    private fun applyUserMode(userMode: Boolean) {
        this.userMode = userMode
        if (!userMode) {
            // 回到游客态：清掉登录态，否则下次切回用户模式会误显示上一个用户
            loginUser = null
            loginUserName = null
        }
        val loggedIn = userMode && loginUser != null

        // 退出登录：仅「用户模式 + 已登录」
        findViewById<Button>(R.id.logoutBtn).visibility = if (loggedIn) View.VISIBLE else View.GONE
        // 登录：仅「用户模式 + 未登录」。游客模式下不提供任何登录入口。
        findViewById<Button>(R.id.loginBtn).visibility =
            if (userMode && !loggedIn) View.VISIBLE else View.GONE

        userText.text = when {
            !userMode -> currentGuestName()
            !loggedIn -> getString(R.string.not_logged_in)
            else -> loginUserName ?: getString(R.string.logged_in)
        }

        if (!userMode) {
            // 回到游客态时关闭可能还开着的验证码框（如服务端强制踢出）
            loginDialog?.takeIf { it.isShowing }?.dismiss()
        }
        L.i(TAG, "应用${if (userMode) "用户模式" else "游客模式"}：${userText.text}")
    }

    /**
     * 退出登录。
     *
     * **不能调用 applyUserMode(false)**：用户模式 / 游客模式只能由服务端
     * MsgType=5（StatusID 0/1）决定，客户端自行切回游客模式会和服务器状态打架
     * （服务端仍是用户模式，客户端却显示游客，再下发一次 StatusID=0 又弹一次框）。
     *
     * 正确行为：只清掉本地登录态，保持在用户模式下回到「未登录」，
     * 并重新弹出验证码登录页面，等使用者重新登录。
     */
    private fun doLogout() {
        // 游客模式下没有可退出的用户：按钮已隐藏，这里再兜一层，
        // 避免服务端重复下发 KICK_OUT 时反复上报 logout。
        if (!userMode) {
            L.i(TAG, "当前为游客模式，忽略退出登录")
            return
        }
        // 只清登录态，模式不动
        loginUser = null
        loginUserName = null
        // 用户模式 + 未登录 → 显示「未登录」和登录按钮，隐藏退出登录
        applyUserMode(true)
        connector.sendWsMessage(gson.toJson(mapOf("action" to "logout")))
        Toast.makeText(this, "已退出登录", Toast.LENGTH_SHORT).show()
        // 用户模式下未登录时，设备上的其他课件同样不可用，
        // 所以这里不能回退到全量列表——直接清空，避免出现「看得见点不了」。
        allCourses = emptyList()
        showEmpty(true)
        // 直接回到验证码登录页面
        showLoginDialog()
    }

    private data class ResourceSnapshot(
        val courses: List<CourseInfo>,
        /** PullStatus=0：待下载安装 */
        val pending: List<ResInfo>,
        /** PullStatus=1：已安装，图标可能还没下载，需要单独同步 */
        val installed: List<ResInfo> = emptyList()
    )

    /**
     * 补齐已安装课件的封面图，补到就刷新列表。
     *
     * 触发时机：每次 WS 连接成功（onServerConnected → refreshCourses）以及资源下发。
     * 已存在的图标会被 syncIcons 跳过，不会重复下载。
     */
    private fun syncCourseIcons(installed: List<ResInfo>, courses: List<CourseInfo>) {
        if (installed.isEmpty() || courses.isEmpty()) return
        scope.launch {
            val added = try {
                resources.syncIcons(installed)
            } catch (e: Exception) {
                L.e(TAG, "同步课件图标失败", e)
                0
            }
            if (added > 0) {
                // 文件已更新，但 Picasso 内存缓存里还是旧图（或占位图），先失效再重绘
                courses.forEach { c ->
                    if (c.iconPath.isNotBlank()) {
                        runCatching { Picasso.get().invalidate(File(c.iconPath)) }
                    }
                }
                withContext(Dispatchers.Main) { submitCourses(courses) }
            }
        }
    }

    /**
     * 从服务端拉取设备可见的课件列表，并驱动下载/安装。
     *
     * 这是「设备侧」的刷新入口，与登录后的刷新是两条路径：
     * - 本方法：拉设备全量资源，用户模式下会被登录下发的列表覆盖
     * - [handleLoginResponse]：只展示该用户被授权的课件
     *
     * 三件事按顺序做：写本地缓存（下次冷启动先用它垫着）、刷新界面、
     * 补齐已装课件的封面图。最后对 `PullStatus=0` 的资源发起下载安装。
     *
     * 用 [refreshing] 做防重入：WS 重连、资源下发消息、安装完成回调
     * 都可能同时触发，重入会导致列表重复提交和重复下载。
     * 重入时不丢请求，只打 [refreshPending] 标记，等本轮结束后自动补刷一次。
     */
    private fun refreshCourses() {
        // 防重入：WS 重连、资源下发消息、安装回调可能同时触发刷新
        if (!refreshing.compareAndSet(false, true)) {
            refreshPending.set(true)
            L.i(TAG, "资源列表正在刷新，本次请求排队到下一轮")
            return
        }
        scope.launch {
            try {
                val sn = DeviceControllerFactory.get().getDeviceSn()
                val raw = api.get("VR/VR_Device_Resources_GetList?DeviceSn=$sn") ?: return@launch
                val snapshot = withContext(Dispatchers.Default) { parseResources(raw) }

                if (snapshot.courses.isNotEmpty()) {
                    withContext(Dispatchers.IO) {
                        File(AppConfig.getRootDir(), "appConfig.json")
                            .writeText(gson.toJson(CourseList(courseList = snapshot.courses)))
                    }
                    submitCourses(snapshot.courses)
                    // 已安装课件的封面图本地可能从来没有下载过（processPending 只管
                    // PullStatus=0 的资源），这里补一遍，补到就刷新列表重绘
                    syncCourseIcons(snapshot.installed, snapshot.courses)
                } else if (snapshot.pending.isEmpty()) {
                    showEmpty(true)
                }

                // PullStatus=0 表示服务端已下发但本机还没安装完成
                if (snapshot.pending.isNotEmpty()) {
                    pendingNames = snapshot.pending.associate { (it.resourcesId ?: 0) to (it.resourcesName ?: "") }
                    pendingTotal = snapshot.pending.size
                    Toast.makeText(
                        this@MainActivity,
                        "正在下载 ${snapshot.pending.size} 个课件",
                        Toast.LENGTH_SHORT
                    ).show()
                    resources.processPending(snapshot.pending)
                }
            } finally {
                refreshing.set(false)
                // 本轮期间有人请求过刷新，补一次（先清标记再调用，避免死循环）
                if (refreshPending.compareAndSet(true, false)) {
                    L.i(TAG, "执行排队中的资源刷新")
                    refreshCourses()
                }
            }
        }
    }

    /**
     * 单条资源 -> 课件项。返回 null 表示这条不该进课件列表。
     *
     * PackageName 必须非空、ClassifyName 必须是「一级/二级」两段。
     *
     * @param requireTypeOne 是否要求 Type=1。
     *   旧版两个入口的判定不同，必须区分：
     *   - 设备资源列表（VR_Device_Resources_GetList）：`PullStatus==1 && Type==1`
     *   - 登录返回（data.Resources）：只判 `PullStatus==1`，**不看 Type**
     *   实测登录下发的课件 Type 就是 0，若沿用 Type==1 会把课件全部过滤掉。
     */
    private fun resToCourse(res: ResInfo, requireTypeOne: Boolean): CourseInfo? {
        val pkg = res.packageName ?: return null
        if (pkg.isBlank()) return null
        if (requireTypeOne && res.type != 1) return null
        val parts = res.classifyName?.split("/") ?: return null
        if (parts.size != 2) return null
        // 图片 URL 的选择必须和 ResourceManager.downloadImage/syncIcons 完全一致，
        // 否则会出现「下载到 A 文件名、卡片却去找 B 文件名」，图标永远显示不出来。
        val imgUrl = res.imgPathOssUrl?.takeIf { it.isNotBlank() }
            ?: res.imgPath?.takeIf { it.isNotBlank() }
        return CourseInfo(
            appId = pkg,
            name = res.resourcesName ?: "",
            cateName = parts[1],
            pidCateName = parts[0],
            iconPath = ResourcePaths.iconFile(res.resourcesName, imgUrl).absolutePath,
            resourcesId = res.resourcesId ?: 0,
            resourcesName = res.resourcesName,
            apkUrl = res.apkUrlOssUrl ?: res.apkUrl,
            imgUrl = imgUrl,
            pullStatus = res.pullStatus,
            type = res.type
        )
    }

    /**
     * 解析资源列表接口的返回，按 PullStatus 分流。
     *
     * 分流规则：
     * - `PullStatus=0` → 待下载（本机还没装，不限 Type）
     * - `PullStatus=1` → 已安装，再按课件规则（要求 Type=1）映射成 [CourseInfo]
     *
     * 注意 `data` 在该接口里直接是数组，但部分环境会多包一层
     * `{ data: { data: [] } }`，两种都兼容。
     *
     * 解析失败一律返回空快照而不是抛异常：列表拿不到时界面显示空态，
     * 比让整个刷新协程崩掉要好。
     */
    private fun parseResources(raw: String): ResourceSnapshot {
        return try {
            val obj = gson.fromJson(raw, com.google.gson.JsonObject::class.java)
                ?: return ResourceSnapshot(emptyList(), emptyList())
            if (obj.get("code")?.asInt != 0) {
                L.w(TAG, "资源列表返回 code=${obj.get("code")} msg=${obj.get("msg")}")
                return ResourceSnapshot(emptyList(), emptyList())
            }
            // 该接口的 data 直接是数组（旧项目 ResInfoResult.data 同为数组），
            // 兼容部分环境可能多包一层 {data:{data:[]}} 的写法。
            val root = obj.get("data") ?: return ResourceSnapshot(emptyList(), emptyList())
            val data = when {
                root.isJsonArray -> root.asJsonArray
                root.isJsonObject -> root.asJsonObject.get("data")?.takeIf { it.isJsonArray }?.asJsonArray
                else -> null
            } ?: return ResourceSnapshot(emptyList(), emptyList())

            val courses = mutableListOf<CourseInfo>()
            val pending = mutableListOf<ResInfo>()
            val installed = mutableListOf<ResInfo>()
            for (el in data) {
                val res = gson.fromJson(el, ResInfo::class.java) ?: continue

                when (res.pullStatus) {
                    // PullStatus=0：服务端已下发但本机未安装，需要下载，不限 Type
                    0 -> pending.add(res)
                    // PullStatus=1：已安装，按课件规则映射（资源列表要求 Type=1）
                    1 -> {
                        installed.add(res)
                        resToCourse(res, requireTypeOne = true)?.let { courses.add(it) }
                    }
                }
            }
            L.i(TAG, "资源列表解析完成：课件 ${courses.size} 个，待下载 ${pending.size} 个")
            ResourceSnapshot(courses, pending, installed)
        } catch (e: Exception) {
            L.e(TAG, "课程解析失败", e)
            ResourceSnapshot(emptyList(), emptyList())
        }
    }

    /**
     * 解析登录接口下发的课件列表（对齐旧版 PicoMgr 登录成功后的处理）。
     *
     * 登录返回的 data.Resources 是该用户被授权的课件，只取本机已安装的
     * （PullStatus=1）——旧版 PicoMgr 同样只判 `PullStatus == 1`，不看 Type。
     * 未安装的项不在这里处理，交给资源下发的下载流程。
     */
    private fun parseLoginResources(dataObj: com.google.gson.JsonObject?): List<CourseInfo> {
        val arr = dataObj?.get("Resources")?.takeIf { it.isJsonArray }?.asJsonArray
            ?: return emptyList()
        val courses = mutableListOf<CourseInfo>()
        for (el in arr) {
            val res = gson.fromJson(el, ResInfo::class.java) ?: continue
            if (res.pullStatus != 1) continue
            resToCourse(res, requireTypeOne = false)?.let { courses.add(it) }
        }
        L.i(TAG, "登录下发课件：${courses.size} 个")
        return courses
    }

    /**
     * 启动课件。
     *
     * 三道闸门，缺一不可：
     * 1. 用户模式未登录 → 拒绝并重新弹登录框。列表里理论上不该有课件，
     *    但弹窗被异常销毁时列表可能残留，这里兜底
     * 2. 包名未安装 → 提示并触发刷新，把该资源重新拉进下载队列
     * 3. 通过后启动应用，并异步上报「课件已打开」给服务端
     */
    private fun openCourse(course: CourseInfo) {
        // 用户模式下未登录：任何课件都不允许启动（含设备上已有的其他课件），
        // 只有登录后下发的授权课件才可用。这里兜一层，防止验证码框被异常销毁后
        // 仍能从列表点到课件。
        if (userMode && loginUser == null) {
            L.w(TAG, "用户模式未登录，拒绝启动课件 ${course.appId}")
            Toast.makeText(this, "请先登录", Toast.LENGTH_SHORT).show()
            showLoginDialog()
            return
        }
        if (!isInstalled(course.appId)) {
            Toast.makeText(this, "课件尚未安装完成，请稍候", Toast.LENGTH_SHORT).show()
            refreshCourses()
            return
        }
        // 顺序不能反：先写交接文件，再启动课件。课件一启动就会去读它，
        // 写晚了会读到上一次的旧数据（旧用户、旧 ResourcesID）。
        writeLocalDate(course)
        DeviceControllerFactory.get().launchApp(course.appId)
        // 与旧项目一致：启动课件后向服务端上报验证
        scope.launch { resources.verifyOpened(course.appId) }
    }

    /**
     * 写 `SG_LocalDate.Json`，把当前会话上下文交给即将启动的课件 APK。
     *
     * 对应旧版 `PlatformWrapper.StartActivity`：填好 `LocalDateInfo` →
     * `FileUtil.writeJsonToFile("SG_LocalDate.Json", json)` → `StartActivity`。
     * 路径、字段名、取值口径全部沿用旧版，课件端不需要任何改动。
     *
     * 字段来源：
     * - 服务器地址 / 签名凭据：`server_config.json`
     * - 令牌：WS 连上时缓存的值（可能为空，课件可自行用 DeviceSN 换取）
     * - 用户身份：登录接口返回的 `data`（MemberID / RealName / Cannumber）
     * - `StatusID`：0=用户模式 1=游客模式，与旧版 `GetUserState` 一致
     *
     * 写入失败不影响启动：课件读不到文件会自己降级，不该因此打不开。
     */
    private fun writeLocalDate(course: CourseInfo) {
        try {
            val cfg = AppConfig.getConfig(this)
            val data = loginUser?.let { raw ->
                runCatching {
                    com.google.gson.JsonParser().parse(raw).asJsonObject
                }.getOrNull()
            }
            // 服务端字段可能是 null 或缺省，统一转成空串，保持旧版「全字符串」结构
            fun str(key: String): String =
                data?.get(key)?.takeIf { !it.isJsonNull }?.asString?.trim().orEmpty()

            val info = LocalDateInfo(
                deviceSn = DeviceControllerFactory.get().getDeviceSn(),
                apiHttpUrl = cfg.httpUrl,
                accessKey = cfg.accessKey,
                accessSecret = cfg.accessSecret,
                accessToken = cachedAccessToken,
                vrRecordsAdd = LocalDateStore.VR_RECORDS_ADD,
                statusId = if (userMode) "0" else "1",
                memberId = str("MemberID"),
                // RealName 缺失时退回界面显示的名字，避免课件里显示空白
                realName = str("RealName").ifBlank { loginUserName.orEmpty() },
                // 旧版验证码登录把考号写进 Phone 字段，照抄
                phone = str("Cannumber"),
                resourcesId = course.resourcesId.toString()
            )
            LocalDateStore.write(this, info)
        } catch (e: Exception) {
            L.e(TAG, "写 SG_LocalDate 失败", e)
        }
    }

    /**
     * 课件包是否真的装在设备上。
     *
     * 不能只看服务端的 PullStatus：服务端记的是「它认为已下发」，
     * 而设备可能被手动卸载过。以 PackageManager 的实际结果为准。
     */
    private fun isInstalled(packageName: String): Boolean = try {
        packageManager.getPackageInfo(packageName, 0) != null
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    /**
     * 重启 / 关机二次确认。
     *
     * 这两个操作不可逆（关机后无法远程唤醒），设备在课堂现场使用时误触代价很高，
     * 因此不像旧版设置面板那样点一下直接执行。
     */
    private fun confirmPowerAction(reboot: Boolean) {
        AlertDialog.Builder(this)
            .setTitle(if (reboot) R.string.reboot else R.string.shutdown)
            .setMessage(if (reboot) R.string.confirm_reboot else R.string.confirm_shutdown)
            .setNegativeButton(R.string.cancel, null)
            .setPositiveButton(R.string.confirm) { _, _ ->
                // ToBService 未绑定时 pbsControlSetDeviceAction 是空调用，会静默无反应，
                // 这里提前拦截给出提示，避免用户以为按钮坏了。
                if (!DeviceControllerFactory.get().isBound()) {
                    Toast.makeText(this, R.string.device_not_ready, Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                L.i(TAG, if (reboot) "执行重启设备" else "执行关机")
                if (reboot) DeviceControllerFactory.get().reboot()
                else DeviceControllerFactory.get().shutdown()
            }
            .show()
    }

    /**
     * 按旧版逻辑：WebSocket 连接成功后自动开启视频推流，不再需要手动点击。
     *
     * 幂等：WS 重连、推流服务晚于 WS 绑定完成等场景都会重复调用，
     * 已在推流/连接中就直接跳过，避免重复 start 打断推流。
     *
     * 注意：推流服务 binder 为 null 时不主动重新拉起服务进程。
     * 实测单独 force-stop streamservice 后再拉起，Pico 的 ToBService 会绑定卡死
     * （bindTobService 回调永不返回），推流永远起不来。服务进程正常不会被单独回收，
     * 真要恢复就整机重启应用。
     */
    private fun ensureStreamStarted() {
        if (!serverConnected) return
        if (connector.streamService == null) {
            L.w(TAG, "推流服务未绑定，等待服务自身启动完成后回调")
            return
        }
        val state = connector.getStreamState()
        if (state == StreamState.STREAMING || state == StreamState.CONNECTING) {
            L.i(TAG, "推流已在进行中（state=$state），跳过自动开启")
            return
        }
        L.i(TAG, "WS 已连接，自动开启视频推流（原状态=$state）")
        currentStreamMode = STREAM_MODE
        connector.startStream(STREAM_MODE)
    }

    /**
     * 强制重建推流（对齐旧版「收到下发命令后重建连接」的行为）。
     *
     * 与 ensureStreamStarted 的区别：这里不判断当前状态，直接重新 start，
     * 即使正在推流也会打断重建。用于资源变更、WS 重连等需要「干净重连」的场景。
     *
     * @param streamMode 推流模式，默认全屏 1920x1080 带音频；
     *                   设备控制 Cmd=5「刷新」传 STREAM_MODE_SMALL（640x360 不带音频）。
     */
    private fun restartStream(reason: String, streamMode: Int = STREAM_MODE) {
        if (!serverConnected) {
            L.w(TAG, "服务器未连接，跳过重建推流（$reason）")
            return
        }
        if (connector.streamService == null) {
            L.w(TAG, "推流服务未绑定，跳过重建（$reason）")
            return
        }
        L.i(TAG, "重建推流：$reason（mode=$streamMode）")
        currentStreamMode = streamMode
        connector.restartStream(streamMode)
    }

    /** AIDL 通道建立（不代表 WS 已连通），只记日志；真实状态由 [onServerConnected] 反映。 */
    override fun onWsConnected() { L.i(TAG, "WS 服务已连接") }

    /** AIDL 通道断开：服务进程挂了或正在重启，界面按离线处理。 */
    override fun onWsDisconnected() {
        runOnUiThread {
            serverConnected = false
            updateServerStatus(false)
            // 推流状态独立于 WS，断开时也按 RTSP 真实状态刷一次，避免残留旧文案
            updateStreamStatus(connector.getStreamState())
        }
    }

    /**
     * WebSocket 真实连通状态变化。
     *
     * 连上时做两件关键的事，且要区分首次与重连：
     * - **首次**连上：按需启动推流（[ensureStreamStarted] 幂等，已在推就不动）
     * - **重连**成功：强制重建 RTSP。旧连接在服务端大概率已失效，
     *   等它自己超时重试会让画面黑屏很久
     *
     * 无论连断都要刷推流行：RTSP 与 WS 是两条独立连接，
     * 曾因这里漏刷导致「实际在推流却显示未推流」。
     */
    override fun onServerConnected(connected: Boolean) {
        runOnUiThread {
            val wasConnected = serverConnected
            serverConnected = connected
            updateServerStatus(connected)
            // 无论连上还是断开，都按 RTSP 真实状态刷一次推流行。
            // 推流与 WS 是两条独立连接，WS 断开时推流通常还在跑，不能因此显示「未推流」。
            updateStreamStatus(connector.getStreamState())
            if (connected) {
                refreshCourses()
                // 顺手取一次 AccessToken 缓存起来：启动课件时要把 token 写进
                // SG_LocalDate.Json 交给课件，而写文件必须同步完成，不能现取。
                // 失败不影响任何流程，留空串即可。
                scope.launch {
                    val token = api.getAccessToken(DeviceControllerFactory.get().getDeviceSn())
                    if (!token.isNullOrBlank()) {
                        cachedAccessToken = token
                        L.i(TAG, "已缓存 AccessToken（供课件交接文件使用）")
                    }
                }
                if (!hasEverConnected) {
                    // 进程启动后首次连上：按需启动，不清空已在推流的状态
                    hasEverConnected = true
                    ensureStreamStarted()
                } else {
                    // 断线后重连成功：旧 RTSP 连接在服务端大概率已失效，
                    // 不等它自己超时重试，直接重建一条干净的连接。
                    restartStream("WS 重连成功")
                }
            }
        }
    }

    /** 推流服务绑定完成。WS 可能先于它连通，这里补一次自动推流，并把当前状态刷到界面。 */
    override fun onStreamServiceReady() {
        runOnUiThread {
            ensureStreamStarted()
            updateStreamStatus(connector.getStreamState())
        }
    }

    /**
     * 处理设备控制下发（MsgType=3）。
     *
     * 报文：{ MsgType:3, MD5, Data:{ DeviceSN, Cmd } }
     * Cmd 语义对齐旧版 WebSocketService.getDeviceController：
     *   1=亮屏、2=灭屏、3=关机、4=重启、5=刷新推流、6/7=启动推流。
     *
     * 本版本接管 Cmd=5 与 Cmd=6/7，语义对齐旧版：
     *   5=刷新推流 → 小分辨率 640x360 不带音频（InitScreenRecordScreen(false)）
     *   6/7=启动推流 → 全屏 1920x1080 带音频（InitScreenRecordScreen(true)）
     * 其余 Cmd（1 亮屏 / 2 灭屏 / 3 关机 / 4 重启）由 Pico ToBService 侧执行，本进程不干预。
     */
    private fun handleDeviceControlMessage(message: String) {
        try {
            val msg = gson.fromJson(message, DeviceControlMessage::class.java) ?: return
            val data = msg.data ?: return
            val cmd = data.cmd

            val sn = data.deviceSn
            val localSn = DeviceControllerFactory.get().getDeviceSn()
            // 服务端可能广播给多台设备，只处理发给本机的
            if (!sn.isNullOrBlank() && sn != localSn) {
                L.i(TAG, "设备控制消息非本机($sn != $localSn)，忽略")
                return
            }

            L.i(TAG, "设备控制命令 Cmd=$cmd")
            when (cmd) {
                // 1=亮屏 / 2=灭屏。旧版由 Android 端直接调 ToBService，
                // V2 里 DeviceController 已有实现，这里必须显式调用——
                // 之前这里只有 else 打日志，服务端下发亮屏/灭屏设备毫无反应。
                1 -> {
                    L.i(TAG, "Cmd=1 亮屏")
                    DeviceControllerFactory.get().screenOn()
                }
                2 -> {
                    L.i(TAG, "Cmd=2 灭屏")
                    DeviceControllerFactory.get().screenOff()
                }
                // 3=关机 / 4=重启。执行后本进程会被杀掉，日志可能来不及落盘，
                // 所以先打日志再下发。
                3 -> {
                    L.i(TAG, "Cmd=3 关机")
                    DeviceControllerFactory.get().shutdown()
                }
                4 -> {
                    L.i(TAG, "Cmd=4 重启")
                    DeviceControllerFactory.get().reboot()
                }
                // 5=刷新：旧版是「停录屏服务 → 500ms 后重拉」，这里等价为强制重建，
                // 并按小分辨率推（640x360 不带音频，对齐 InitScreenRecordScreen(false)）
                5 -> {
                    L.i(TAG, "Cmd=5 刷新：按小分辨率(640x360 无音频)重建推流")
                    restartStream("设备控制刷新", STREAM_MODE_SMALL)
                }
                // 6/7=启动推流：全屏 1920x1080 带音频（对齐 InitScreenRecordScreen(true)）
                6, 7 -> {
                    val st = connector.getStreamState()
                    if (st == StreamState.STREAMING && currentStreamMode == STREAM_MODE_FULL) {
                        L.i(TAG, "Cmd=$cmd 已是全屏推流中，跳过重复重建")
                    } else {
                        L.i(TAG, "Cmd=$cmd 启动：全屏 1920x1080 带音频推流")
                        restartStream("设备控制全屏", STREAM_MODE_FULL)
                    }
                }
                else -> L.w(TAG, "未识别的设备控制 Cmd=$cmd，忽略")
            }
        } catch (e: Exception) {
            L.e(TAG, "解析设备控制消息失败", e)
        }
    }

    /**
     * 处理资源控制下发（MsgType=2）。
     *
     * 报文：`{ MsgType:2, MD5, Data:{ DeviceSN, ResourcesID, PackageName, Cmd } }`
     * Cmd 语义对齐旧版 `WebSocketService.getResController`：
     *   1=打开课件 / 2=关闭课件 / 3=卸载课件
     *
     * **过滤规则**：播控在前台时，除「关闭」外全部忽略。
     * 人正在界面上操作，远程启动或卸载会打断他；而「关闭」通常是为了
     * 强制退出卡死的课件，任何时候都该执行。
     *
     * 打开课件走 [openCourse]，与手动点击完全同一条路径——
     * 这样登录校验、安装校验、写 `SG_LocalDate.Json` 都不会漏。
     */
    private fun handleResourceControlMessage(message: String) {
        try {
            val msg = gson.fromJson(message, ResCmdMessage::class.java) ?: return
            val data = msg.data ?: return

            val sn = data.deviceSn
            val localSn = DeviceControllerFactory.get().getDeviceSn()
            if (!sn.isNullOrBlank() && sn != localSn) {
                L.i(TAG, "资源控制消息非本机($sn != $localSn)，忽略")
                return
            }

            val cmd = data.cmd ?: return
            val pkg = data.packageName.orEmpty()
            val resId = data.resourcesId ?: 0
            L.i(TAG, "资源控制 Cmd=$cmd package=$pkg resourcesId=$resId")

            if (isForeground && cmd != 2) {
                L.i(TAG, "播控在前台，忽略资源控制 Cmd=$cmd（仅关闭指令无条件执行）")
                return
            }

            when (cmd) {
                1 -> {
                    if (pkg.isBlank()) {
                        L.w(TAG, "Cmd=1 缺少 PackageName，忽略")
                        return
                    }
                    // 优先取列表里的完整条目：写交接文件需要 resourcesName 等字段，
                    // 服务端只给了包名和资源 ID，缺失的字段用默认值兜住。
                    val course = allCourses.firstOrNull { it.appId == pkg }
                        ?: CourseInfo(appId = pkg, resourcesId = resId)
                    L.i(TAG, "Cmd=1 远程打开课件 $pkg")
                    openCourse(course)
                }
                2 -> {
                    if (pkg.isBlank()) {
                        L.w(TAG, "Cmd=2 缺少 PackageName，忽略")
                        return
                    }
                    L.i(TAG, "Cmd=2 远程关闭课件 $pkg")
                    DeviceControllerFactory.get().killApp(pkg)
                }
                3 -> uninstallCourse(pkg, resId)
                else -> L.w(TAG, "未识别的资源控制 Cmd=$cmd，忽略")
            }
        } catch (e: Exception) {
            L.e(TAG, "解析资源控制消息失败", e)
        }
    }

    /**
     * 远程卸载课件：静默卸载 → 通知服务端 → 刷新列表。
     *
     * 与旧版 `AppInstaller.UnloadApp` 一致：**不删本地 APK 与封面图**，
     * 只卸载应用并调 `VR/VR_Resource_Del`。残留文件在下次下发同名资源时
     * 会被直接覆盖，不值得为此增加删除失败的风险。
     *
     * 顺序不能反：先让服务端把这条资源标记为删除，再拉列表。
     * 旧版是 API 回调成功后再 `postDelayed(UpdateResourcesList, 1000)`，
     * 留 1 秒给服务端落库；这里同样延迟，否则刚删完就拉，服务端还没处理完，
     * 刷回来的列表里课件依旧在，表现为「卸载了但列表没变」。
     *
     * 返回码：0=成功；-1 旧版也按成功处理（应用本来就没装）；
     * 1=失败、2=无权限（缺 AUTH_CHECK）、101+ 为系统卸载错误码。
     */
    private fun uninstallCourse(packageName: String, resourcesId: Int) {
        if (packageName.isBlank()) {
            L.w(TAG, "卸载失败：包名为空")
            return
        }
        val code = DeviceControllerFactory.get().uninstallApp(packageName)
        L.i(TAG, "卸载 $packageName 返回码=$code")
        if (code != 0 && code != -1) {
            val reason = when (code) {
                1 -> "卸载失败"
                2 -> "无权限卸载（缺 AUTH_CHECK）"
                else -> "卸载失败，返回码 $code"
            }
            L.w(TAG, "卸载 $packageName 失败：$reason")
            Toast.makeText(this, reason, Toast.LENGTH_SHORT).show()
            return
        }

        scope.launch {
            // 1) 上报服务端。resourcesId <= 0 时 notifyUninstalled 直接返回 true（无资源可删）
            var ok = resources.notifyUninstalled(resourcesId)
            if (!ok) {
                // 网络抖动很常见，重试一次；仍失败就只留日志，不阻塞本地列表刷新
                L.w(TAG, "VR_Resource_Del 上报失败，1s 后重试（ResourcesID=$resourcesId）")
                delay(1000)
                ok = resources.notifyUninstalled(resourcesId)
            }
            if (!ok) {
                L.w(TAG, "VR_Resource_Del 最终失败，服务端仍认为课件存在，下次下发会重新安装")
            }

            // 2) 等服务端落库后再刷新（对齐旧版 postDelayed 1000）
            delay(1000)
            refreshCourses()
        }
    }

    /**
     * 处理服务端用户模式下发（MsgType=5）。
     *
     * 报文结构：{ MsgType:5, Data:{ DeviceSN, Data:{ StatusID } } }
     * StatusID 0=用户模式、1=游客模式，与旧版 WebSocketService.getUserStatus 同义。
     * 旧版行为：切到游客模式时刷新资源列表（游客看到的是公共资源）。
     */
    private fun handleUserModeMessage(message: String) {
        try {
            val msg = gson.fromJson(message, UserStatusMessage::class.java) ?: return
            // 跨模块访问 data class 属性无法智能转换，先取到局部变量再判空
            val data = msg.data ?: return
            val info = data.data ?: return
            val statusId = info.statusId ?: return

            val sn = data.deviceSn
            val localSn = DeviceControllerFactory.get().getDeviceSn()
            // 服务端可能广播给多台设备，只处理发给本机的
            if (!sn.isNullOrBlank() && sn != localSn) {
                L.i(TAG, "用户模式消息非本机($sn != $localSn)，忽略")
                return
            }

            val isUserMode = statusId == 0
            // 已是同一模式就不再重复处理。用户模式下未登录时界面上已有「登录」按钮，
            // 不需要靠服务端重复下发来补弹验证码框（否则操作员关一次就弹一次）。
            if (isUserMode == userMode) return

            if (isUserMode) {
                // 服务端要求切到用户模式：不能直接置为「已登录」，
                // 必须弹出验证码框让使用者输入 5 位验证码完成登录。
                L.i(TAG, "服务端切换到用户模式，弹出验证码登录框")
                showLoginDialog()
            } else {
                // 切游客模式：关闭可能还开着的登录框，回到游客态并刷新资源
                L.i(TAG, "服务端切换到游客模式")
                applyUserMode(false)
                refreshCourses()
            }
        } catch (e: Exception) {
            L.e(TAG, "解析用户模式消息失败", e)
        }
    }

    /**
     * 刷新服务器连接状态。
     *
     * 状态行只保留「小圆点 + 两字」，和推流状态并排占一行。
     * 圆点用状态色：已连接绿、断开红——服务器断没断是一眼要看清的事，
     * 用中性灰表达「断开」在深色背景上几乎看不出来。
     *
     * 服务器断开时推流必然断（或正在重连），推流状态同步降级，避免出现
     * 「服务器断开 + 推流中」这种自相矛盾的一行。
     */
    private fun updateServerStatus(connected: Boolean) {
        statusText.text = getString(if (connected) R.string.status_online_short else R.string.status_offline_short)
        statusText.setTextColor(
            ContextCompat.getColor(this, if (connected) R.color.status_ok else R.color.status_error)
        )
        statusDot.setBackgroundResource(if (connected) R.drawable.bg_dot_online else R.drawable.bg_dot_offline)
        if (!connected) updateStreamStatus(StreamState.IDLE)
    }

    /**
     * 刷新推流状态，取值与 streamservice 的 STATE_* 一致。
     * 服务未绑定（-1）时按「未推流」处理，避免刚启动时显示成异常。
     *
     * 配色规则和服务器状态保持一致：推流中=绿、异常=红、连接中=琥珀、未推流=灰。
     * 服务器已断开时不允许显示绿色——推流服务可能还没收到断开事件，
     * 此时若照实显示「推流中」，界面就和服务器状态互相打架。
     */
    private fun updateStreamStatus(state: Int) {
        val textRes: Int
        val dotRes: Int
        val colorRes: Int
        // 只看推流链路（RTSP）自己的状态，不能被 WS 连接状态绑架：
        // RTSP 与 WS 是两条独立连接，WS 断开时推流照样在跑（曾因此把「推流中」错显成「未推流」）。
        // WS 断没断由上面的服务器状态行负责展示，这里只反映推流事实。
        when (state) {
            StreamState.STREAMING -> {
                textRes = R.string.stream_running
                dotRes = R.drawable.bg_dot_online
                colorRes = R.color.status_ok
            }
            StreamState.CONNECTING -> {
                textRes = R.string.stream_connecting
                dotRes = R.drawable.bg_dot_warn
                colorRes = R.color.status_warn
            }
            StreamState.ERROR -> {
                textRes = R.string.stream_error
                dotRes = R.drawable.bg_dot_offline
                colorRes = R.color.status_error
            }
            else -> {
                textRes = R.string.stream_idle
                dotRes = R.drawable.bg_dot_idle
                colorRes = R.color.text_tertiary
            }
        }
        // 只在文案真的变化时打日志，避免 5s 巡检刷屏；出问题时可据此判断是谁把状态改回去的
        if (lastStreamTextRes != textRes) {
            L.i(TAG, "推流状态行: state=$state serverConnected=$serverConnected -> ${getString(textRes)}")
            lastStreamTextRes = textRes
        }
        streamText.setText(textRes)
        streamText.setTextColor(ContextCompat.getColor(this, colorRes))
        streamDot.setBackgroundResource(dotRes)
    }

    /**
     * 服务端消息总入口（由 wsservice 原样转发，含完整报文）。
     *
     * 只按 `MsgType` 分发，不在这里做任何协议解析——解析交给各 handleXxx 方法，
     * 这样新增一种消息只要加一个分支。
     *
     * 每条消息都打日志：排查「服务端发了但设备没反应」时，
     * 能一眼区分「没收到」和「收到了但走了 else 分支」。
     */
    override fun onMessage(message: String) {
        runOnUiThread {
            try {
                val obj = gson.fromJson(message, com.google.gson.JsonObject::class.java)
                val type = obj?.get("MsgType")?.asInt
                // 主进程侧也留一条：确认 wsservice 转发过来了，以及最终走了哪个分支
                L.i(TAG, "收到服务端命令 MsgType=$type(${MsgType.name(type)}) 报文: " + L.brief(message))
                when (type) {
                    MsgType.RESOURCE_DISTRIBUTE -> {
                        L.i(TAG, "资源下发：刷新课件列表")
                        refreshCourses()
                        // 旧版行为：收到下发命令后顺手确认推流还在。
                        // 推流断了（异常/服务重启）就在这里补上，不用等下一次 WS 重连。
                        val st = connector.getStreamState()
                        if (st != StreamState.STREAMING && st != StreamState.CONNECTING) {
                            L.w(TAG, "资源下发时推流未在运行（state=$st），触发重建")
                            restartStream("资源下发")
                        }
                        Toast.makeText(this, "收到资源更新", Toast.LENGTH_SHORT).show()
                    }
                    MsgType.RESOURCE_CONTROL -> handleResourceControlMessage(message)
                    MsgType.DEVICE_CONTROL -> handleDeviceControlMessage(message)
                    MsgType.USER_INFO -> L.i(TAG, "用户信息下发：当前版本未使用")
                    MsgType.USER_MODE -> handleUserModeMessage(message)
                    MsgType.KICK_OUT -> {
                        L.i(TAG, "收到强制退出命令")
                        doLogout()
                    }
                    else -> L.w(TAG, "未识别的 MsgType=$type，未做处理")
                }
            } catch (e: Exception) {
                L.e(TAG, "处理消息失败，原始报文: " + L.brief(message), e)
            }
        }
    }

    /**
     * 推流状态变化：只更新左栏状态行，不再弹 Toast。
     * 推流是自动开启的，重连时会连续收到多条状态，弹窗会盖住课件列表。
     */
    override fun onStreamState(state: Int, message: String?) {
        L.i(TAG, "推流状态变化: state=$state msg=$message")
        runOnUiThread { updateStreamStatus(state) }
    }

    /**
     * 回到前台：重启所有轮询。
     *
     * 每个 ticker 都是「先 removeCallbacks 再 post」——不先移除的话，
     * 反复前后台切换会叠加多个同名 Runnable，轮询频率成倍上升。
     *
     * 用轮询而不是系统广播，是因为 API 29 上 WiFi 变化广播收不到，
     * 而 AIDL 的连接状态回调在网络抖动、服务进程被停时也会丢。
     */
    override fun onResume() {
        super.onResume()
        isForeground = true
        // 回到前台立刻刷新一次电量，再按 30s 轮询；重复 post 前先清一次，避免叠加多个任务
        handler.removeCallbacks(batteryTicker)
        handler.post(batteryTicker)
        // 连接状态巡检：IPC 回调在网络抖动、进程被系统停掉等场景会丢，
        // 每 5s 主动问一次 wsservice 真实连接状态，避免状态行长期停在「已连接」。
        handler.removeCallbacks(connTicker)
        handler.post(connTicker)
        // WiFi 状态：系统广播在 API 29 收不到，只能轮询
        handler.removeCallbacks(wifiTicker)
        handler.post(wifiTicker)
        // 顶部时钟
        handler.removeCallbacks(clockTicker)
        handler.post(clockTicker)
    }

    /**
     * 离开前台：停掉界面刷新相关的轮询，省电。
     *
     * WiFi 轮询不在这里停，统一由 [onDestroy] 收尾——它同时承担
     * 「切网后自动连回专网」的检测，后台也需要保持工作。
     */
    override fun onPause() {
        isForeground = false
        handler.removeCallbacks(batteryTicker)
        handler.removeCallbacks(connTicker)
        handler.removeCallbacks(clockTicker)
        super.onPause()
    }

    /**
     * 销毁：停掉全部轮询、解绑服务、取消协程。
     *
     * 解绑两个后台服务不会让它们停止——它们由 startForegroundService 拉起，
     * 生命周期独立于界面。这样旋转/重建 Activity 时不会把推流打断。
     */
    override fun onDestroy() {
        handler.removeCallbacks(batteryTicker)
        handler.removeCallbacks(connTicker)
        handler.removeCallbacks(wifiTicker)
        handler.removeCallbacks(clockTicker)
        connector.disconnect()
        DeviceControllerFactory.get().unbind(this)
        job.cancel()
        super.onDestroy()
    }
}
