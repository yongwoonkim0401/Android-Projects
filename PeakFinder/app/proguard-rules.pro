# WebView 자바스크립트 브리지는 난독화 시 이름이 유지되어야 한다
-keepclassmembers class com.example.peakfinder.KakaoJsPlaceSearch$Bridge {
    public *;
}
