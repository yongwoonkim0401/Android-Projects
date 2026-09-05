package com.example.peakfinder

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import java.net.URLEncoder

/**
 * 선택한 봉우리를 카카오맵 / 네이버 지도로 열기.
 * 앱이 설치돼 있으면 앱 스킴으로, 없으면 웹 지도로 연다.
 */
object MapLinks {

    fun open(context: Context, peak: Peak, provider: String) {
        when (provider) {
            "naver" -> openNaver(context, peak)
            else -> openKakao(context, peak)
        }
    }

    private fun openKakao(context: Context, peak: Peak) {
        val app = "kakaomap://look?p=${peak.lat},${peak.lon}"
        val web = "https://map.kakao.com/link/map/${enc(peak.name)},${peak.lat},${peak.lon}"
        launch(context, app, web)
    }

    private fun openNaver(context: Context, peak: Peak) {
        val app = "nmap://place?lat=${peak.lat}&lng=${peak.lon}" +
                "&name=${enc(peak.name)}&appname=com.example.peakfinder"
        val web = "https://map.naver.com/p/search/${enc(peak.name)}"
        launch(context, app, web)
    }

    private fun launch(context: Context, appUri: String, webUri: String) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(appUri)))
        } catch (_: ActivityNotFoundException) {
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(webUri)))
            } catch (_: Exception) {
                Toast.makeText(context, "지도를 열 수 없습니다", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun enc(s: String): String = try {
        URLEncoder.encode(s, "UTF-8")
    } catch (_: Exception) {
        s
    }
}
