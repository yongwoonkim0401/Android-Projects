package com.example.peakfinder

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebView
import org.json.JSONArray
import java.util.Locale

/**
 * 카카오 지도 JavaScript SDK(services 라이브러리)로 주변 산봉우리를 검색한다.
 *
 * 카카오 로컬 REST API 는 REST 키가 필요하지만, JavaScript 키만 있어도
 * 보이지 않는 WebView 안에서 kakao.maps.services.Places 로 같은 검색을 할 수 있다.
 * (GpsToggleWidget 에 등록된 JS 키를 그대로 재사용하기 위한 방식)
 *
 * 카카오 개발자 콘솔의 플랫폼 → Web 사이트 도메인에 https://localhost 가 등록되어 있어야 한다.
 *
 * 전력: WebView 는 첫 검색 때 만들고, 검색이 끝나면 곧바로 정지시킨다
 * (onPause + pauseTimers). 검색은 1km 이상 이동하거나 새로고침할 때만 일어나므로
 * 대부분의 시간 동안 렌더러가 아무 일도 하지 않는다.
 */
@SuppressLint("SetJavaScriptEnabled")
class KakaoJsPlaceSearch(private val activityContext: android.content.Context) {

    private val main = Handler(Looper.getMainLooper())

    private var parent: ViewGroup? = null
    private var webView: WebView? = null

    private var ready = false
    private var failed: String? = null
    private var idle = true
    private var seq = 0
    private val waiting = HashMap<Int, (List<Peak>, String?) -> Unit>()
    private val onReadyQueue = ArrayList<() -> Unit>()

    /** WebView 는 화면에 붙어 있어야 스크립트가 안정적으로 동작한다 (1x1, 투명) */
    fun attachTo(p: ViewGroup) {
        parent = p
    }

    fun destroy() {
        webView?.let {
            (it.parent as? ViewGroup)?.removeView(it)
            it.destroy()
        }
        webView = null
    }

    /** 검색을 하지 않는 동안에는 WebView 를 완전히 재운다 */
    fun setIdle(value: Boolean) {
        if (idle == value) return
        idle = value
        val wv = webView ?: return
        if (value) {
            wv.onPause()
            wv.pauseTimers()
        } else {
            wv.onResume()
            wv.resumeTimers()
        }
    }

    /** 첫 검색 때만 WebView 를 만들고 카카오 SDK 를 읽는다 */
    private fun ensureWebView(): WebView {
        webView?.let { return it }
        val wv = WebView(activityContext)
        wv.settings.javaScriptEnabled = true
        wv.settings.domStorageEnabled = false      // 이 페이지는 저장소를 쓰지 않는다
        wv.addJavascriptInterface(Bridge(), "PeakBridge")
        wv.loadDataWithBaseURL("https://localhost/", html(), "text/html", "utf-8", null)
        parent?.let {
            it.addView(wv, ViewGroup.LayoutParams(1, 1))
            wv.alpha = 0f
        }
        webView = wv
        idle = false

        // SDK 로드(키/도메인 문제 등)로 준비가 끝나지 않으면 실패 처리
        main.postDelayed({
            if (!ready && failed == null) {
                failed = "카카오 지도 SDK 로드 실패 (JS 키/도메인 등록 확인)"
                flushQueue()
            }
        }, 8000)
        return wv
    }

    /**
     * 주변 봉우리 검색. 콜백은 메인 스레드에서 호출된다.
     * error 가 null 이 아니면 검색 실패.
     */
    fun search(lat: Double, lon: Double, radiusM: Int, cb: (List<Peak>, String?) -> Unit) {
        val wv = ensureWebView()
        setIdle(false)
        val run: () -> Unit = {
            val err = failed
            if (err != null) {
                setIdle(true)
                cb(emptyList(), err)
            } else {
                val id = ++seq
                waiting[id] = cb
                val js = String.format(
                    Locale.US, "searchPeaks(%d, %.7f, %.7f, %d);", id, lat, lon, radiusM
                )
                wv.evaluateJavascript(js, null)
                main.postDelayed({
                    val late = waiting.remove(id)
                    if (late != null) {
                        if (waiting.isEmpty()) setIdle(true)
                        late.invoke(emptyList(), "카카오 장소 검색 시간 초과")
                    }
                }, 12000)
            }
        }
        if (ready || failed != null) run() else onReadyQueue.add(run)
    }

    private fun flushQueue() {
        val q = ArrayList(onReadyQueue)
        onReadyQueue.clear()
        q.forEach { it() }
    }

    inner class Bridge {
        @JavascriptInterface
        fun onReady() {
            main.post {
                ready = true
                flushQueue()
            }
        }

        @JavascriptInterface
        fun onFail(msg: String) {
            main.post {
                failed = msg
                flushQueue()
            }
        }

        @JavascriptInterface
        fun onResult(reqId: Int, json: String) {
            main.post {
                val cb = waiting.remove(reqId)
                if (waiting.isEmpty()) setIdle(true)   // 검색이 끝나면 즉시 재운다
                cb?.invoke(parse(json), null)
            }
        }
    }

    private fun parse(json: String): List<Peak> {
        val out = ArrayList<Peak>()
        try {
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val name = o.optString("name")
                val category = o.optString("category")
                if (!PeakFilter.accept(name, category)) continue
                val lon = o.optString("x").toDoubleOrNull() ?: continue
                val lat = o.optString("y").toDoubleOrNull() ?: continue
                out.add(
                    Peak(
                        name = name, lat = lat, lon = lon,
                        address = o.optString("address"),
                        category = category, source = "kakao"
                    )
                )
            }
        } catch (_: Exception) {
        }
        return out
    }

    private fun html(): String = """
        <!DOCTYPE html>
        <html>
        <head>
          <meta charset="utf-8">
          <script src="https://dapi.kakao.com/v2/maps/sdk.js?appkey=${MapKeys.KAKAO_JS_KEY}&libraries=services&autoload=false"></script>
        </head>
        <body>
        <script>
          var READY = false;

          function boot() {
            try {
              if (!window.kakao || !kakao.maps || !kakao.maps.load) {
                PeakBridge.onFail('카카오 SDK를 불러오지 못했습니다 (네트워크/키 확인)');
                return;
              }
              kakao.maps.load(function () {
                READY = true;
                PeakBridge.onReady();
              });
            } catch (e) {
              PeakBridge.onFail('카카오 SDK 초기화 오류: ' + e);
            }
          }

          // 봉우리 이름에 흔히 쓰이는 키워드 + 관광명소(AT4) 카테고리를 함께 훑는다
          var KEYWORDS = ['산', '봉', '봉우리', '고개'];
          var MAIN_KEYWORDS = ['산', '봉우리'];      // 정확도순으로도 훑을 키워드
          var MAX_PAGE = 3;   // 카카오는 페이지당 15건

          function searchPeaks(reqId, lat, lng, radius) {
            if (!READY) { PeakBridge.onResult(reqId, '[]'); return; }

            var ps = new kakao.maps.services.Places();
            var loc = new kakao.maps.LatLng(lat, lng);
            var out = [], seen = {}, pending = 0, finished = false;

            function push(list) {
              for (var i = 0; i < list.length; i++) {
                var d = list[i];
                var key = d.place_name + '@' + d.x + ',' + d.y;
                if (seen[key]) continue;
                seen[key] = 1;
                out.push({
                  name: d.place_name,
                  x: d.x,
                  y: d.y,
                  category: d.category_name || '',
                  address: d.road_address_name || d.address_name || ''
                });
              }
            }

            function done() {
              if (finished) return;
              finished = true;
              PeakBridge.onResult(reqId, JSON.stringify(out));
            }

            function makeCb() {
              return function (data, status, pagination) {
                if (status === kakao.maps.services.Status.OK) {
                  push(data);
                  if (pagination && pagination.hasNextPage && pagination.current < MAX_PAGE) {
                    pagination.nextPage();   // 같은 콜백이 다시 불린다
                    return;
                  }
                }
                pending--;
                if (pending <= 0) done();
              };
            }

            var byDistance = { location: loc, radius: radius, sort: kakao.maps.services.SortBy.DISTANCE, size: 15 };
            // 거리순만 쓰면 가까운 작은 봉우리들이 45건(3페이지)을 다 채워
            // 멀리 있는 큰 산이 결과에서 잘려 나간다. 정확도순 조회를 함께 돌려
            // 이름난 산이 빠지지 않게 한다.
            var byAccuracy = { location: loc, radius: radius, sort: kakao.maps.services.SortBy.ACCURACY, size: 15 };

            for (var k = 0; k < KEYWORDS.length; k++) {
              pending++;
              ps.keywordSearch(KEYWORDS[k], makeCb(), byDistance);
            }
            for (var k = 0; k < MAIN_KEYWORDS.length; k++) {
              pending++;
              ps.keywordSearch(MAIN_KEYWORDS[k], makeCb(), byAccuracy);
            }
            pending++;
            ps.categorySearch('AT4', makeCb(), byDistance);   // 관광명소 카테고리

            // 콜백이 오지 않는 경우 대비
            setTimeout(done, 9000);
          }

          boot();
        </script>
        </body>
        </html>
    """.trimIndent()
}
