#!/bin/bash
#
# OpenStreetMap 에서 한국의 산봉우리(natural=peak) 노드를 받아
# app/src/main/assets/peaks_kr.csv 를 만든다.
#
#   사용법:  bash tools/fetch_peaks.sh
#
# - 키·로그인 필요 없음 (Overpass API 공개 인스턴스)
# - 결과 형식: name,lat,lon,ele   (앱의 PeakHeightTable 이 읽는 형식)
# - 좌표가 "정상"이라는 점이 중요하다. 장소 검색 API 의 대표 좌표와 달리
#   봉우리 노드는 정상에 찍혀 있어 마커가 영상 속 정상에 맞는다.
# - 데이터 저작권: © OpenStreetMap contributors, ODbL
#
set -u

OUT_DIR="$(cd "$(dirname "$0")/.." && pwd)/app/src/main/assets"
TMP_TSV="$(mktemp -t peaks.XXXXXX)"
BAND_TSV="$(mktemp -t band.XXXXXX)"

ENDPOINTS=(
  "https://overpass.kumi.systems/api/interpreter"
  "https://overpass-api.de/api/interpreter"
  "https://overpass.private.coffee/api/interpreter"
)

# 위도 밴드로 쪼개 요청한다. 한 번에 전국을 요청하면 공개 인스턴스가 타임아웃을 낸다.
BANDS="33.0:34.0 34.0:34.8 34.8:35.4 35.4:36.0 36.0:36.6 36.6:37.2 37.2:37.8 37.8:38.65"

: > "$TMP_TSV"
for band in $BANDS; do
  S=${band%%:*}; N=${band##*:}
  ok=0
  for attempt in 1 2 3; do
    for ep in "${ENDPOINTS[@]}"; do
      echo "== 위도 $S~$N (시도 $attempt) $ep"
      curl -s -m 300 -G "$ep" \
        --data-urlencode "data=[out:csv(name,::lat,::lon,ele;false;\"	\")][timeout:300];node[\"natural\"=\"peak\"][\"name\"]($S,124.5,$N,131.95);out;" \
        -o "$BAND_TSV"
      if head -1 "$BAND_TSV" | grep -q "<?xml"; then
        echo "   서버 혼잡 — 잠시 후 재시도"
        sleep 20
      else
        echo "   받음: $(wc -l < "$BAND_TSV") 행"
        cat "$BAND_TSV" >> "$TMP_TSV"
        ok=1
        break
      fi
    done
    [ $ok -eq 1 ] && break
  done
  [ $ok -eq 0 ] && echo "!! 위도 $S~$N 실패 — 나중에 다시 실행하세요"
  sleep 5
done

mkdir -p "$OUT_DIR"
awk -F'\t' '
BEGIN { print "name,lat,lon,ele" }
{
  name = $1; lat = $2; lon = $3; ele = $4;
  gsub(/[",]/, " ", name);                       # 이름 속 쉼표·따옴표 제거 (CSV 보호)
  gsub(/^[ \t]+|[ \t]+$/, "", name);
  if (name == "") next;
  if (lat + 0 == 0 || lon + 0 == 0) next;
  gsub(/,/, "", ele);                            # 1,915 → 1915
  if (match(ele, /-?[0-9]+(\.[0-9]+)?/)) e = substr(ele, RSTART, RLENGTH); else e = "";
  key = name "@" sprintf("%.4f,%.4f", lat, lon); # 같은 이름·같은 자리 중복 제거
  if (seen[key]++) next;
  printf "%s,%.6f,%.6f,%s\n", name, lat, lon, e;
}
END { print "# (C) OpenStreetMap contributors - ODbL. 이 줄은 앱이 무시합니다." }
' "$TMP_TSV" > "$OUT_DIR/peaks_kr.csv"

rm -f "$TMP_TSV" "$BAND_TSV"
echo
echo "완료: $OUT_DIR/peaks_kr.csv ($(( $(wc -l < "$OUT_DIR/peaks_kr.csv") - 2 )) 개 봉우리)"
