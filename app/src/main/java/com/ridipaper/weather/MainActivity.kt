package com.ridipaper.weather

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.ConnectivityManager
import android.net.NetworkInfo
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.ridipaper.weather.data.ContentRepository
import com.ridipaper.weather.data.RegionStore
import com.ridipaper.weather.data.SettingsStore
import com.ridipaper.weather.data.WeatherRepository
import com.ridipaper.weather.model.BookItem
import com.ridipaper.weather.model.DashboardSettings
import com.ridipaper.weather.model.EconomyIndicator
import com.ridipaper.weather.model.EnglishStudyItem
import com.ridipaper.weather.model.HistoryDayData
import com.ridipaper.weather.model.MovieItem
import com.ridipaper.weather.model.NewsItem
import com.ridipaper.weather.model.PageType
import com.ridipaper.weather.model.QuoteItem
import com.ridipaper.weather.model.WeatherData
import com.ridipaper.weather.service.LibraryWatcherService
import com.ridipaper.weather.ui.DashboardView
import com.ridipaper.weather.util.SleepScreenManager
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class MainActivity : Activity(), DashboardView.Listener {

    companion object {
        const val EXTRA_FROM_LIBRARY = "from_library"
        private const val TICK_MS = 30L * 1000L
    }

    private lateinit var dashboardView: DashboardView
    private lateinit var settingsStore: SettingsStore
    private lateinit var settings: DashboardSettings
    private var currentWeather: WeatherData? = null
    private var mainQuote: QuoteItem? = null
    private var subQuote: QuoteItem? = null
    private var newsList: List<NewsItem> = emptyList()
    private var bookItem: BookItem? = null
    private var movieItem: MovieItem? = null
    private var economyList: List<EconomyIndicator> = emptyList()
    private var englishItem: EnglishStudyItem? = null
    private var historyData: HistoryDayData? = null
    private var bookBitmap: Bitmap? = null
    private var movieBitmap: Bitmap? = null
    private var currentPage: Int = 0
    private var wakeLock: PowerManager.WakeLock? = null

    private fun enabledPages(): List<PageType> {
        val list = ArrayList<PageType>(8)
        list.add(PageType.WEATHER) // Always fixed ON
        if (settings.showQuotesPage) list.add(PageType.QUOTES)
        if (settings.showNewsPage) list.add(PageType.NEWS)
        if (settings.showBookPage) list.add(PageType.BOOK)
        if (settings.showMoviePage) list.add(PageType.MOVIE)
        if (settings.showEconomyPage) list.add(PageType.ECONOMY)
        if (settings.showEnglishPage) list.add(PageType.ENGLISH)
        if (settings.showHistoryPage) list.add(PageType.HISTORY)
        return list
    }

    private val handler = Handler(Looper.getMainLooper())
    private val netExecutor = Executors.newFixedThreadPool(3)
    private var keepAliveDeadlineMs: Long = 0L
    private var sleepScreenAppliedForSession = false
    @Volatile
    private var keepAliveSessionId: Long = 0L
    @Volatile
    private var isActivityResumed: Boolean = false
    private var origSysBrightnessMode: Int? = null
    private var origSysBrightness: Int? = null
    private var lastFetchMs: Long = 0L
    private var lastPageChangeMs: Long = System.currentTimeMillis()
    private var lastRenderedMinute: Long = -1L
    private var lastRenderedRemainingMin: Int = -1
    private var isFetching = false

    private val tickRunnable = object : Runnable {
        override fun run() {
            val now = System.currentTimeMillis()
            if (keepAliveDeadlineMs > 0L && now >= keepAliveDeadlineMs) {
                onKeepAliveExpired()
                return
            }
            val refreshMs = settings.refreshIntervalMinutes * 60_000L
            if (isWifiConnected() && now - lastFetchMs >= refreshMs) {
                refreshWeather(force = false)
            }
            var pageChanged = false
            val pageCount = enabledPages().size
            if (settings.pageAutoRotateMinutes > 0 &&
                pageCount > 1 &&
                now - lastPageChangeMs >= settings.pageAutoRotateMinutes * 60_000L
            ) {
                currentPage = (currentPage + 1) % pageCount
                lastPageChangeMs = now
                pageChanged = true
            }
            val curMinute = now / 60_000L
            val curRemMin = remainingMinutes()
            if (pageChanged || curMinute != lastRenderedMinute || curRemMin != lastRenderedRemainingMin) {
                lastRenderedMinute = curMinute
                lastRenderedRemainingMin = curRemMin
                render()
            }
            val remMs = keepAliveDeadlineMs - now
            val nextDelayMs = if (keepAliveDeadlineMs > 0L && remMs in 1L until TICK_MS) remMs else TICK_MS
            handler.postDelayed(this, nextDelayMs)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settingsStore = SettingsStore(this)
        settings = settingsStore.load()
        currentWeather = settingsStore.loadLastWeather()

        dashboardView = DashboardView(this).apply {
            listener = this@MainActivity
        }
        setContentView(dashboardView)

        startService(Intent(this, LibraryWatcherService::class.java))
        resetKeepScreenOnTimer()
        refreshWeather(force = true)
    }

    override fun onResume() {
        super.onResume()
        isActivityResumed = true
        captureOriginalSystemBrightness()
        applyBrightness(settings.brightnessPercent)
        resetKeepScreenOnTimer()
        handler.removeCallbacks(tickRunnable)
        handler.post(tickRunnable)
    }

    override fun onPause() {
        isActivityResumed = false
        keepAliveSessionId++
        handler.removeCallbacks(tickRunnable)
        releaseKeepScreenOn()
        restoreOriginalSystemBrightness()
        super.onPause()
    }

    override fun onDestroy() {
        isActivityResumed = false
        keepAliveSessionId++
        handler.removeCallbacks(tickRunnable)
        releaseKeepScreenOn()
        restoreOriginalSystemBrightness()
        netExecutor.shutdownNow()
        bookBitmap?.let { if (!it.isRecycled) it.recycle() }
        movieBitmap?.let { if (!it.isRecycled) it.recycle() }
        bookBitmap = null
        movieBitmap = null
        super.onDestroy()
    }

    override fun onBackPressed() {
        onCloseClick()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP,
            KeyEvent.KEYCODE_PAGE_UP,
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_MEDIA_PREVIOUS -> {
                onPrevPageClick()
                true
            }
            KeyEvent.KEYCODE_VOLUME_DOWN,
            KeyEvent.KEYCODE_PAGE_DOWN,
            KeyEvent.KEYCODE_DPAD_RIGHT,
            KeyEvent.KEYCODE_MEDIA_NEXT -> {
                onNextPageClick()
                true
            }
            else -> super.onKeyDown(keyCode, event)
        }
    }

    private fun resetKeepScreenOnTimer() {
        keepAliveSessionId++
        sleepScreenAppliedForSession = false
        val durationMs = settings.keepScreenMinutes * 60_000L
        keepAliveDeadlineMs = System.currentTimeMillis() + durationMs
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                @Suppress("DEPRECATION")
                wakeLock = pm.newWakeLock(PowerManager.SCREEN_DIM_WAKE_LOCK, "PaperProWeather:KeepOn")
            }
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
            wakeLock?.acquire(durationMs)
        } catch (_: Exception) {
        }
    }

    private fun onKeepAliveExpired() {
        val expiredSession = keepAliveSessionId
        keepAliveDeadlineMs = 0L
        handler.removeCallbacks(tickRunnable)
        releaseKeepScreenOn()
        if (settings.useDashboardAsSleepScreen &&
            !sleepScreenAppliedForSession &&
            dashboardView.width > 0 &&
            dashboardView.height > 0
        ) {
            sleepScreenAppliedForSession = true
            try {
                val bmp = Bitmap.createBitmap(
                    dashboardView.width,
                    dashboardView.height,
                    Bitmap.Config.RGB_565
                )
                val canvas = Canvas(bmp)
                dashboardView.draw(canvas)
                val appCtx = applicationContext
                thread {
                    try {
                        SleepScreenManager.applyDashboardSleepScreen(appCtx, bmp)
                    } finally {
                        if (!bmp.isRecycled) bmp.recycle()
                    }
                    try {
                        Thread.sleep(250L)
                    } catch (_: InterruptedException) {
                    }
                    if (isActivityResumed && keepAliveSessionId == expiredSession) {
                        SleepScreenManager.goToSleepNow()
                    }
                }
            } catch (_: Throwable) {
                thread {
                    if (isActivityResumed && keepAliveSessionId == expiredSession) {
                        SleepScreenManager.goToSleepNow()
                    }
                }
            }
        } else {
            thread {
                if (isActivityResumed && keepAliveSessionId == expiredSession) {
                    SleepScreenManager.goToSleepNow()
                }
            }
        }
    }

    private fun releaseKeepScreenOn() {
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        try {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        } catch (_: Exception) {
        }
    }

    private fun captureOriginalSystemBrightness() {
        try {
            origSysBrightnessMode = Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE)
            origSysBrightness = Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS)
        } catch (_: Exception) {
        }
    }

    private fun restoreOriginalSystemBrightness() {
        try {
            origSysBrightnessMode?.let {
                Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, it)
            }
            origSysBrightness?.let {
                Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, it)
            }
        } catch (_: Exception) {
        } finally {
            origSysBrightnessMode = null
            origSysBrightness = null
        }
    }

    private fun applyBrightness(percent: Int) {
        val clamped = percent.coerceIn(0, 100)
        val lp = window.attributes
        lp.screenBrightness = (clamped / 100f).coerceAtLeast(0.02f)
        window.attributes = lp

        try {
            val sysVal = (clamped * 255 / 100).coerceIn(5, 255)
            Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, 0)
            Settings.System.putInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS, sysVal)
        } catch (_: Exception) {
        }
    }

    private fun isWifiConnected(): Boolean {
        return try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            @Suppress("DEPRECATION")
            val info: NetworkInfo? = cm.getNetworkInfo(ConnectivityManager.TYPE_WIFI)
            info?.isConnected == true
        } catch (_: Exception) {
            false
        }
    }

    private fun remainingMinutes(): Int {
        val remMs = keepAliveDeadlineMs - System.currentTimeMillis()
        return if (remMs > 0) ((remMs + 59_999L) / 60_000L).toInt() else 0
    }

    private fun render(statusMsg: String? = null) {
        val pages = enabledPages()
        if (currentPage >= pages.size) currentPage = 0
        dashboardView.updateState(
            weather = currentWeather,
            mainQuote = mainQuote,
            subQuote = subQuote,
            news = newsList,
            book = bookItem,
            movie = movieItem,
            economy = economyList,
            english = englishItem,
            history = historyData,
            bookBitmap = bookBitmap,
            movieBitmap = movieBitmap,
            activePageType = pages[currentPage],
            pageNumber = currentPage + 1,
            totalPages = pages.size,
            settings = settings,
            wifiConnected = isWifiConnected(),
            remainingMinutes = remainingMinutes(),
            statusMessage = statusMsg
        )
    }

    private fun refreshWeather(force: Boolean) {
        if (isFetching) return
        val isEn = settings.language == "en"
        if (!isWifiConnected()) {
            render(if (force) (if (isEn) "Wi-Fi connection required" else "Wi-Fi 연결이 필요합니다") else null)
            return
        }
        isFetching = true
        render(if (isEn) "Updating weather · quotes · news..." else "날씨 · 명언 · 뉴스 갱신 중...")
        val snapshot = settings
        val fallbackCountry = currentWeather?.countryCode ?: snapshot.manualCountryCode
        thread {
            val appCtx = applicationContext

            // Run independent network/asset tasks concurrently on a small 3-thread pool
            val quotesFut = if (snapshot.showQuotesPage) {
                netExecutor.submit(Callable {
                    try { ContentRepository.fetchQuotes(appCtx, snapshot.language) } catch (_: Exception) { null }
                })
            } else null

            val bookFut = if (snapshot.showBookPage) {
                netExecutor.submit(Callable {
                    val bk = ContentRepository.fetchBook(appCtx)
                    bk to ContentRepository.fetchBitmap(bk.coverUrl)
                })
            } else null

            val movieFut = if (snapshot.showMoviePage) {
                netExecutor.submit(Callable {
                    val mv = ContentRepository.fetchMovie(appCtx)
                    mv to ContentRepository.fetchBitmap(mv.posterUrl)
                })
            } else null

            val economyFut = if (snapshot.showEconomyPage) {
                netExecutor.submit(Callable<List<EconomyIndicator>> {
                    try { ContentRepository.fetchEconomyIndicators() } catch (_: Exception) { emptyList() }
                })
            } else null

            val historyFut = if (snapshot.showHistoryPage) {
                netExecutor.submit(Callable {
                    try { ContentRepository.fetchHistoryToday(snapshot.language) } catch (_: Exception) { null }
                })
            } else null

            var weatherErr: Exception? = null
            var fetchedWeather: WeatherData? = null
            try {
                fetchedWeather = WeatherRepository.fetchWeather(snapshot)
            } catch (e: Exception) {
                weatherErr = e
            }

            val newsCountry = fetchedWeather?.countryCode ?: fallbackCountry
            val fetchedNews = if (snapshot.showNewsPage) {
                try {
                    ContentRepository.fetchNews(newsCountry, snapshot.language)
                } catch (_: Exception) {
                    null
                }
            } else null

            val fetchedEnglish = if (snapshot.showEnglishPage) ContentRepository.fetchEnglishStudy() else null

            val fetchedQuotes = try { quotesFut?.get(12, TimeUnit.SECONDS) } catch (_: Exception) { null }
            val bookPair = try { bookFut?.get(12, TimeUnit.SECONDS) } catch (_: Exception) { null }
            val fetchedBook = bookPair?.first
            val fetchedBookBmp = bookPair?.second
            val moviePair = try { movieFut?.get(12, TimeUnit.SECONDS) } catch (_: Exception) { null }
            val fetchedMovie = moviePair?.first
            val fetchedMovieBmp = moviePair?.second
            val fetchedEconomy: List<EconomyIndicator> = try { economyFut?.get(15, TimeUnit.SECONDS) ?: emptyList() } catch (_: Exception) { emptyList() }
            val fetchedHistory = try { historyFut?.get(12, TimeUnit.SECONDS) } catch (_: Exception) { null }

            handler.post {
                isFetching = false
                if (isFinishing || isDestroyed) {
                    fetchedBookBmp?.let { if (!it.isRecycled) it.recycle() }
                    fetchedMovieBmp?.let { if (!it.isRecycled) it.recycle() }
                    return@post
                }
                if (fetchedWeather != null) {
                    currentWeather = fetchedWeather
                    lastFetchMs = System.currentTimeMillis()
                    settingsStore.saveLastWeather(fetchedWeather)
                }
                if (fetchedQuotes != null) {
                    mainQuote = fetchedQuotes.first
                    subQuote = fetchedQuotes.second
                }
                if (fetchedNews != null && fetchedNews.isNotEmpty()) {
                    newsList = fetchedNews
                }
                val oldBookBmp = if (fetchedBook != null) bookBitmap else null
                if (fetchedBook != null) {
                    bookItem = fetchedBook
                    bookBitmap = fetchedBookBmp
                }
                val oldMovieBmp = if (fetchedMovie != null) movieBitmap else null
                if (fetchedMovie != null) {
                    movieItem = fetchedMovie
                    movieBitmap = fetchedMovieBmp
                }
                if (fetchedEconomy.isNotEmpty()) {
                    economyList = fetchedEconomy
                }
                if (fetchedEnglish != null) {
                    englishItem = fetchedEnglish
                }
                if (fetchedHistory != null) {
                    historyData = fetchedHistory
                }
                if (weatherErr != null && fetchedWeather == null) {
                    val errPrefix = if (snapshot.language == "en") "Update failed: " else "갱신 실패: "
                    val errFallback = if (snapshot.language == "en") "Network error" else "네트워크 오류"
                    render(errPrefix + (weatherErr.message ?: errFallback))
                } else {
                    render()
                }
                if (oldBookBmp != null && oldBookBmp !== bookBitmap && !oldBookBmp.isRecycled) {
                    oldBookBmp.recycle()
                }
                if (oldMovieBmp != null && oldMovieBmp !== movieBitmap && !oldMovieBmp.isRecycled) {
                    oldMovieBmp.recycle()
                }
            }
        }
    }

    override fun onPrevPageClick() {
        resetKeepScreenOnTimer()
        val count = enabledPages().size
        currentPage = (currentPage - 1 + count) % count
        lastPageChangeMs = System.currentTimeMillis()
        render()
    }

    override fun onNextPageClick() {
        resetKeepScreenOnTimer()
        val count = enabledPages().size
        currentPage = (currentPage + 1) % count
        lastPageChangeMs = System.currentTimeMillis()
        render()
    }

    override fun onRefreshClick() {
        resetKeepScreenOnTimer()
        refreshWeather(force = true)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun makeUniformListAdapter(items: Array<String>): ArrayAdapter<String> {
        return object : ArrayAdapter<String>(this, android.R.layout.simple_list_item_1, items) {
            override fun getView(position: Int, convertView: android.view.View?, parent: android.view.ViewGroup): android.view.View {
                val tv = super.getView(position, convertView, parent) as TextView
                tv.textSize = 15f
                tv.setTextColor(android.graphics.Color.BLACK)
                tv.setPadding(dp(18), dp(12), dp(18), dp(12))
                return tv
            }
        }
    }

    private fun showUniformDialog(dialog: AlertDialog, widthRatio: Float = 0.80f): AlertDialog {
        dialog.show()
        val targetW = (resources.displayMetrics.widthPixels * widthRatio).toInt()
        dialog.window?.setLayout(targetW, WindowManager.LayoutParams.WRAP_CONTENT)
        val parentId = resources.getIdentifier("parentPanel", "id", "android")
        if (parentId != 0) {
            dialog.findViewById<android.view.View>(parentId)?.let { panel ->
                panel.layoutParams = panel.layoutParams?.apply { width = targetW }
            }
        }
        dialog.listView?.let { lv ->
            lv.divider = android.graphics.drawable.ColorDrawable(android.graphics.Color.rgb(110, 110, 110))
            lv.dividerHeight = dp(1).coerceAtLeast(2)
        }
        return dialog
    }

    override fun onRegionClick() {
        resetKeepScreenOnTimer()
        val isEn = settings.language == "en"
        val items = if (isEn) {
            arrayOf(
                "Auto Detect Current Location (Wi-Fi)",
                "Select Region (Province / City / District)",
                "Search Location (Global / Domestic)"
            )
        } else {
            arrayOf(
                "현재 위치 자동 감지 (Wi-Fi)",
                "시 · 구 · 동 단계별 선택",
                "동네 검색 (직접 입력)"
            )
        }

        val dlg = AlertDialog.Builder(this)
            .setTitle(if (isEn) "Select Region" else "지역 선택")
            .setAdapter(makeUniformListAdapter(items)) { _, which ->
                when (which) {
                    0 -> {
                        settings = settings.copy(autoLocation = true)
                        settingsStore.save(settings)
                        refreshWeather(force = true)
                    }
                    1 -> showSidoPicker()
                    2 -> showRegionSearchDialog()
                }
            }
            .setNegativeButton(if (isEn) "Cancel" else "취소", null)
            .create()
        showUniformDialog(dlg)
    }

    private fun showSidoPicker() {
        val sidos = RegionStore.getSidos(this)
        if (sidos.isEmpty()) {
            Toast.makeText(this, "지역 데이터를 불러올 수 없습니다", Toast.LENGTH_SHORT).show()
            return
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle("시 / 도 선택")
            .setAdapter(makeUniformListAdapter(sidos.toTypedArray())) { _, idx ->
                val sido = sidos[idx]
                val sigungus = RegionStore.getSigungus(this, sido)
                if (sigungus.size == 1) {
                    showDongPicker(sido, sigungus[0])
                } else {
                    showSigunguPicker(sido)
                }
            }
            .setNegativeButton("취소", null)
            .create()
        showUniformDialog(dlg)
    }

    private fun showSigunguPicker(sido: String) {
        val sigungus = RegionStore.getSigungus(this, sido)
        val dlg = AlertDialog.Builder(this)
            .setTitle("$sido · 시 / 군 / 구 선택")
            .setAdapter(makeUniformListAdapter(sigungus.toTypedArray())) { _, idx ->
                showDongPicker(sido, sigungus[idx])
            }
            .setNeutralButton("이전") { _, _ -> showSidoPicker() }
            .setNegativeButton("취소", null)
            .create()
        showUniformDialog(dlg)
    }

    private fun showDongPicker(sido: String, sigungu: String) {
        val dongs = RegionStore.getDongs(this, sido, sigungu)
        val labels = dongs.map { preset ->
            val prefix = if (sido == sigungu) "$sido " else "$sido $sigungu "
            preset.name.removePrefix(prefix)
        }.toTypedArray()
        val title = if (sido == sigungu) "$sido · 읍 / 면 / 동 선택" else "$sido $sigungu · 읍 / 면 / 동 선택"
        val dlg = AlertDialog.Builder(this)
            .setTitle(title)
            .setAdapter(makeUniformListAdapter(labels)) { _, idx ->
                val chosen = dongs[idx]
                settings = settings.copy(
                    autoLocation = false,
                    manualCityName = chosen.name,
                    manualLat = chosen.lat,
                    manualLon = chosen.lon,
                    manualCountryCode = "KR"
                )
                settingsStore.save(settings)
                refreshWeather(force = true)
            }
            .setNeutralButton("이전") { _, _ ->
                if (RegionStore.getSigungus(this, sido).size == 1) {
                    showSidoPicker()
                } else {
                    showSigunguPicker(sido)
                }
            }
            .setNegativeButton("취소", null)
            .create()
        showUniformDialog(dlg)
    }

    private fun showRegionSearchDialog() {
        val isEn = settings.language == "en"
        val input = EditText(this).apply {
            hint = if (isEn) "e.g. Tokyo, London, New York, Gangnam" else "예: 역삼동, 분당구 정자동, Tokyo, London"
            textSize = 15f
            setSingleLine(true)
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(8))
            addView(input)
        }
        val searchDlg = AlertDialog.Builder(this)
            .setTitle(if (isEn) "Search Location" else "지역 검색 (국내/해외)")
            .setView(box)
            .setPositiveButton(if (isEn) "Search" else "검색") { _, _ ->
                val q = input.text?.toString()?.trim().orEmpty()
                if (q.isEmpty()) return@setPositiveButton
                if (!isWifiConnected()) {
                    Toast.makeText(
                        this,
                        if (isEn) "Wi-Fi connection required" else "Wi-Fi 연결이 필요합니다",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@setPositiveButton
                }
                render(if (isEn) "Searching '$q'..." else "'$q' 지역 검색 중...")
                val lang = settings.language
                thread {
                    try {
                        val found = WeatherRepository.searchKoreanLocations(q, lang)
                        handler.post {
                            render()
                            if (found.isEmpty()) {
                                Toast.makeText(
                                    this,
                                    if (isEn) "No results found" else "검색 결과가 없습니다",
                                    Toast.LENGTH_SHORT
                                ).show()
                            } else {
                                val names = found.map { "${it.name} (${it.countryCode})" }.toTypedArray()
                                val resDlg = AlertDialog.Builder(this)
                                    .setTitle(if (isEn) "Select Location" else "검색 결과 선택")
                                    .setAdapter(makeUniformListAdapter(names)) { _, idx ->
                                        val chosen = found[idx]
                                        settings = settings.copy(
                                            autoLocation = false,
                                            manualCityName = chosen.name,
                                            manualLat = chosen.lat,
                                            manualLon = chosen.lon,
                                            manualCountryCode = chosen.countryCode
                                        )
                                        settingsStore.save(settings)
                                        refreshWeather(force = true)
                                    }
                                    .setNegativeButton(if (isEn) "Cancel" else "취소", null)
                                    .create()
                                showUniformDialog(resDlg)
                            }
                        }
                    } catch (_: Exception) {
                        handler.post {
                            render()
                            Toast.makeText(
                                this,
                                if (isEn) "Location search failed" else "지역 검색에 실패했습니다",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            }
            .setNegativeButton(if (isEn) "Cancel" else "취소", null)
            .create()
        showUniformDialog(searchDlg)
    }

    override fun onSettingsClick() {
        resetKeepScreenOnTimer()
        val isEn = settings.language == "en"
        val dm = resources.displayMetrics

        fun makeAdapter(items: Array<String>): ArrayAdapter<String> {
            return object : ArrayAdapter<String>(this, android.R.layout.simple_spinner_item, items) {
                override fun getView(position: Int, convertView: android.view.View?, parent: android.view.ViewGroup): android.view.View {
                    val tv = super.getView(position, convertView, parent) as TextView
                    tv.textSize = 15f
                    tv.setTextColor(android.graphics.Color.BLACK)
                    return tv
                }

                override fun getDropDownView(position: Int, convertView: android.view.View?, parent: android.view.ViewGroup): android.view.View {
                    val tv = super.getDropDownView(position, convertView, parent) as TextView
                    tv.textSize = 15f
                    tv.setTextColor(android.graphics.Color.BLACK)
                    return tv
                }
            }.apply {
                setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
            }
        }

        fun makeSpinner(items: Array<String>, selectedIdx: Int): Spinner {
            return Spinner(this).apply {
                adapter = makeAdapter(items)
                setSelection(selectedIdx)
                setPadding(dp(4), 0, dp(4), 0)
            }
        }

        fun makeLabel(text: String): TextView {
            return TextView(this).apply {
                this.text = text
                textSize = 15f
                setTextColor(android.graphics.Color.BLACK)
                setSingleLine(true)
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            minimumWidth = (dm.widthPixels * 0.76f).toInt()
            setPadding(dp(18), dp(10), dp(18), dp(8))
        }

        fun addRow(label: TextView, control: android.view.View) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(4), 0, dp(4))
            }
            val labelLp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.45f).apply {
                rightMargin = dp(8)
            }
            val ctrlLp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 0.55f)
            row.addView(label, labelLp)
            row.addView(control, ctrlLp)
            container.addView(row)
        }

        val langChoices = arrayOf("ko", "en")
        val langLabels = arrayOf("한국어 (Korean)", "English")
        val langIdx = langChoices.indexOf(settings.language).let { if (it >= 0) it else 0 }
        val spinnerLang = makeSpinner(langLabels, langIdx)
        addRow(makeLabel(if (isEn) "Language" else "언어 (Language)"), spinnerLang)

        val keepMinChoices = arrayOf(5, 30, 60, 120, 180, 240, 360, 480, 720)
        val keepLabels = keepMinChoices.map { mins ->
            if (mins < 60) {
                if (isEn) "${mins} min" else "${mins}분"
            } else {
                val h = mins / 60
                if (isEn) "${h}h" else "${h}시간"
            }
        }.toTypedArray()
        val initialIdx = keepMinChoices.indexOf(settings.keepScreenMinutes).let { if (it >= 0) it else 2 }
        val spinner = makeSpinner(keepLabels, initialIdx)
        addRow(makeLabel(if (isEn) "Keep Screen On" else "화면 유지 시간"), spinner)

        val refreshChoices = arrayOf(30, 60, 120, 180, 360)
        val refreshLabels = if (isEn) {
            arrayOf("30 min", "1 hour", "2 hours", "3 hours", "6 hours")
        } else {
            arrayOf("30분", "1시간", "2시간", "3시간", "6시간")
        }
        val refreshIdx = refreshChoices.indexOf(settings.refreshIntervalMinutes).let { if (it >= 0) it else 0 }
        val spinnerRefresh = makeSpinner(refreshLabels, refreshIdx)
        addRow(makeLabel(if (isEn) "Auto Refresh (Wi-Fi)" else "업데이트 주기 (Wi-Fi)"), spinnerRefresh)

        val rotateChoices = arrayOf(0, 1, 3, 5, 10)
        val rotateLabels = if (isEn) {
            arrayOf("Off", "1 min", "3 min", "5 min", "10 min")
        } else {
            arrayOf("사용 안 함", "1분마다", "3분마다", "5분마다", "10분마다")
        }
        val rotateIdx = rotateChoices.indexOf(settings.pageAutoRotateMinutes).let { if (it >= 0) it else 0 }
        val spinnerRotate = makeSpinner(rotateLabels, rotateIdx)
        addRow(makeLabel(if (isEn) "Auto Page Switch" else "하단 페이지 자동 전환"), spinnerRotate)

        val initialBrightStep = ((settings.brightnessPercent + 5) / 10).coerceIn(0, 10)
        val tvBright = makeLabel(
            if (isEn) "Brightness: ${initialBrightStep * 10}%" else "디스플레이 밝기: ${initialBrightStep * 10}%"
        )
        val seekBar = SeekBar(this).apply {
            max = 10
            progress = initialBrightStep
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                    val percent = progress * 10
                    tvBright.text = if (isEn) "Brightness: ${percent}%" else "디스플레이 밝기: ${percent}%"
                    applyBrightness(percent)
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        addRow(tvBright, seekBar)

        val nowMs = System.currentTimeMillis()
        val wcLabels = SettingsStore.WORLD_CLOCKS.map {
            SettingsStore.formatWorldClockLabel(it, nowMs, settings.language)
        }.toTypedArray()
        fun findWcIndex(saved: String): Int {
            if (saved.isBlank()) return 0
            val parts = saved.split("|", limit = 2)
            return if (parts.size == 2) {
                SettingsStore.WORLD_CLOCKS.indexOfFirst { it.cityName == parts[0] && it.timeZoneId == parts[1] }
            } else {
                SettingsStore.WORLD_CLOCKS.indexOfFirst { it.timeZoneId == saved }
            }.let { if (it >= 0) it else 0 }
        }
        val spinnerWc1 = makeSpinner(wcLabels, findWcIndex(settings.worldClock1))
        val spinnerWc2 = makeSpinner(wcLabels, findWcIndex(settings.worldClock2))
        addRow(makeLabel(if (isEn) "World Clock 1" else "세계시간 1"), spinnerWc1)
        addRow(makeLabel(if (isEn) "World Clock 2" else "세계시간 2"), spinnerWc2)

        // Page visibility section (Weather fixed ON, other pages toggleable)
        val div = android.view.View(this).apply {
            setBackgroundColor(android.graphics.Color.rgb(180, 180, 180))
        }
        val divLp = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply {
            topMargin = dp(8)
            bottomMargin = dp(8)
        }
        container.addView(div, divLp)

        val secHeader = TextView(this).apply {
            text = if (isEn) "Lower Pages (Weather Fixed ON)" else "하단 페이지 표시 (날씨 고정 · 선택 토글)"
            textSize = 15f
            setTypeface(null, android.graphics.Typeface.BOLD)
            setTextColor(android.graphics.Color.BLACK)
            setPadding(0, dp(2), 0, dp(6))
        }
        container.addView(secHeader)

        val fixedLabel = TextView(this).apply {
            text = if (isEn) "Fixed ON" else "고정 ON"
            textSize = 14f
            setTextColor(android.graphics.Color.rgb(90, 90, 90))
            gravity = Gravity.END
        }
        addRow(makeLabel(if (isEn) "Hourly & 7-Day Weather" else "시간별 · 주간 날씨"), fixedLabel)

        fun makeEinkSwitch(checked: Boolean): Switch {
            fun makeTrack(isOn: Boolean): android.graphics.drawable.GradientDrawable {
                return android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                    cornerRadius = dp(6).toFloat()
                    setSize(dp(64), dp(30))
                    if (isOn) {
                        setColor(android.graphics.Color.rgb(20, 20, 20))
                        setStroke(dp(2), android.graphics.Color.rgb(20, 20, 20))
                    } else {
                        setColor(android.graphics.Color.rgb(248, 248, 248))
                        setStroke(dp(2), android.graphics.Color.rgb(60, 60, 60))
                    }
                }
            }

            fun makeThumb(isOn: Boolean): android.graphics.drawable.GradientDrawable {
                return android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.RECTANGLE
                    cornerRadius = dp(4).toFloat()
                    setSize(dp(30), dp(24))
                    if (isOn) {
                        setColor(android.graphics.Color.WHITE)
                        setStroke(dp(2), android.graphics.Color.rgb(20, 20, 20))
                    } else {
                        setColor(android.graphics.Color.rgb(55, 55, 55))
                        setStroke(dp(2), android.graphics.Color.rgb(248, 248, 248))
                    }
                }
            }

            val trackStates = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_checked), makeTrack(true))
                addState(intArrayOf(), makeTrack(false))
            }
            val thumbStates = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_checked), makeThumb(true))
                addState(intArrayOf(), makeThumb(false))
            }

            return Switch(this).apply {
                trackDrawable = trackStates
                thumbDrawable = thumbStates
                textOn = "ON"
                textOff = "OFF"
                thumbTextPadding = dp(6)
                switchMinWidth = dp(64)
                setTextColor(android.graphics.Color.BLACK)
                isChecked = checked
            }
        }

        val swQuotes = makeEinkSwitch(settings.showQuotesPage)
        val swNews = makeEinkSwitch(settings.showNewsPage)
        val swBook = makeEinkSwitch(settings.showBookPage)
        val swMovie = makeEinkSwitch(settings.showMoviePage)
        val swEconomy = makeEinkSwitch(settings.showEconomyPage)
        val swEnglish = makeEinkSwitch(settings.showEnglishPage)
        val swHistory = makeEinkSwitch(settings.showHistoryPage)
        val swSleepScreen = makeEinkSwitch(settings.useDashboardAsSleepScreen)

        addRow(makeLabel(if (isEn) "Daily Quotes" else "오늘의 명언 (영화·애니 포함)"), swQuotes)
        addRow(makeLabel(if (isEn) "Top News Headlines" else "주요 뉴스 헤드라인"), swNews)
        addRow(makeLabel(if (isEn) "Today's Book Pick" else "오늘의 책 추천"), swBook)
        addRow(makeLabel(if (isEn) "Today's Movie Spotlight" else "오늘의 영화 소개"), swMovie)
        addRow(makeLabel(if (isEn) "Key Economic Indicators" else "주요 경제지표 (그래프)"), swEconomy)
        addRow(makeLabel(if (isEn) "Daily English Word & Sentence" else "오늘의 영단어 · 문장"), swEnglish)
        addRow(makeLabel(if (isEn) "On This Day in History" else "오늘의 역사 · 사건"), swHistory)

        val sleepDiv = android.view.View(this).apply {
            setBackgroundColor(android.graphics.Color.rgb(180, 180, 180))
        }
        container.addView(sleepDiv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(1)).apply {
            topMargin = dp(6)
            bottomMargin = dp(6)
        })
        addRow(makeLabel(if (isEn) "Use as Sleep Screen on Timeout" else "유지시간 만료 시 대기화면 적용"), swSleepScreen)

        val scrollView = ScrollView(this).apply {
            addView(container)
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle(if (isEn) "Dashboard Settings" else "대시보드 설정")
            .setView(scrollView)
            .setPositiveButton(if (isEn) "Save" else "저장") { _, _ ->
                val chosenLang = langChoices[spinnerLang.selectedItemPosition]
                val langChanged = chosenLang != settings.language
                val chosenKeepMinutes = keepMinChoices[spinner.selectedItemPosition]
                val chosenRefresh = refreshChoices[spinnerRefresh.selectedItemPosition]
                val chosenRotate = rotateChoices[spinnerRotate.selectedItemPosition]
                val wc1 = SettingsStore.WORLD_CLOCKS[spinnerWc1.selectedItemPosition]
                val wc2 = SettingsStore.WORLD_CLOCKS[spinnerWc2.selectedItemPosition]
                val chosenWc1 = if (wc1.timeZoneId.isBlank()) "" else "${wc1.cityName}|${wc1.timeZoneId}"
                val chosenWc2 = if (wc2.timeZoneId.isBlank()) "" else "${wc2.cityName}|${wc2.timeZoneId}"
                val wasSleepScreen = settings.useDashboardAsSleepScreen
                val wantSleepScreen = swSleepScreen.isChecked
                settings = settings.copy(
                    keepScreenMinutes = chosenKeepMinutes,
                    refreshIntervalMinutes = chosenRefresh,
                    pageAutoRotateMinutes = chosenRotate,
                    brightnessPercent = seekBar.progress * 10,
                    worldClock1 = chosenWc1,
                    worldClock2 = chosenWc2,
                    language = chosenLang,
                    showQuotesPage = swQuotes.isChecked,
                    showNewsPage = swNews.isChecked,
                    showBookPage = swBook.isChecked,
                    showMoviePage = swMovie.isChecked,
                    showEconomyPage = swEconomy.isChecked,
                    showEnglishPage = swEnglish.isChecked,
                    showHistoryPage = swHistory.isChecked,
                    useDashboardAsSleepScreen = wantSleepScreen
                )
                settingsStore.save(settings)
                val appCtx = applicationContext
                if (wantSleepScreen) {
                    thread { SleepScreenManager.backupOriginalIfNeeded(appCtx) }
                } else if (wasSleepScreen) {
                    thread { SleepScreenManager.restoreOriginalSleepScreen(appCtx) }
                }
                lastPageChangeMs = System.currentTimeMillis()
                applyBrightness(settings.brightnessPercent)
                resetKeepScreenOnTimer()
                if (langChanged) {
                    refreshWeather(force = true)
                } else {
                    render()
                }
            }
            .setNegativeButton(if (isEn) "Cancel" else "취소") { _, _ ->
                applyBrightness(settings.brightnessPercent)
            }
            .create()

        showUniformDialog(dialog, 0.80f)
    }

    override fun onCloseClick() {
        keepAliveSessionId++
        releaseKeepScreenOn()
        restoreOriginalSystemBrightness()
        thread {
            val (launched, _) = SleepScreenManager.runSuWithTimeout(
                "am start -n com.ridi.paper/com.ridi.books.viewer.main.activity.MainActivityPaper --activity-clear-top --activity-single-top",
                15_000L
            )
            if (!launched) {
                try {
                    val launch = packageManager.getLaunchIntentForPackage("com.ridi.paper")
                    if (launch != null) {
                        launch.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
                        startActivity(launch)
                    }
                } catch (_: Exception) {
                }
            }
            handler.post { finish() }
        }
    }
}
